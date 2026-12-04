package com.agenthub.runtime.infra.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * 单测用的假 Docker 引擎。所属域：runtime 的 infra 测试。
 *
 * <p>模拟「真实容器里那份执行代理」：记录创建/删除的容器与启动参数，把
 * {@code exec} 收到的 JSON 请求按工作区映射落到宿主临时目录。这样默认
 * {@code mvn test} 不需要本机装 Docker，也能覆盖容器后端、懒启动、复用与回收。
 *
 * <p>不做真实进程隔离，只验证平台侧的协议与生命周期，不冒充安全边界。
 */
class FakeDockerEngine implements DockerEngine {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 探测结果，可随时翻转以模拟「运行中 Docker 掉了」 */
    volatile boolean probeAvailable = true;
    /** 探测失败时是否为可重试的短暂失败；默认按明确失败（未安装）处理 */
    volatile boolean probeFailureRetryable;
    /** 依次返回的探测结果；为空时回落到 {@link #probeAvailable}，用于模拟恢复过程 */
    private final Queue<Boolean> probeScript = new ConcurrentLinkedQueue<>();
    /** 探测调用次数（含启动探测与懒启动重试） */
    private final AtomicInteger probeCalls = new AtomicInteger();
    /** 本地是否已有镜像 */
    volatile boolean imagePresent = true;
    /** 下一次 startContainer 是否抛错 */
    volatile boolean startFails;
    /** 下一次 exec 是否抛错（模拟 docker 引擎中途不可用） */
    volatile boolean execFails;
    /** exec 内执行命令时的固定标准输出 */
    volatile String execStdout = "ok";
    /** exec 内执行命令时的固定标准错误 */
    volatile String execStderr = "";
    /** exec 内执行命令时的退出码 */
    volatile int execExitCode = 0;
    /** 执行命令是否超时 */
    volatile boolean execTimedOut;
    /**
     * 模拟「容器内命令对挂载工作区的副作用」（例如命令写了文件）。
     * <p>入参是挂载到容器的宿主会话目录；为空表示命令没有副作用。
     */
    volatile java.util.function.Consumer<Path> execSideEffect;
    /** 是否允许 startContainer 慢一点，用于放大并发窗口 */
    volatile long startDelayMillis;
    /**
     * ping 的标准输出。默认与容器内真实代理一致：Python {@code json.dumps} 的分隔符带空格。
     * 单测必须用这份格式，否则紧凑 JSON 会把「就绪判定误判」的缺陷掩盖掉。
     */
    volatile String pingStdout = "{\"ok\": true, \"workspace\": \"/workspace\"}";

    /** 容器名 → 挂载的宿主工作区 */
    private final Map<String, Path> mounts = new ConcurrentHashMap<>();
    /** 容器名 → 会话键 */
    private final Map<String, String> sessions = new ConcurrentHashMap<>();
    /** 当前 running 的容器 */
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    /** 每次 startContainer 的完整参数，按调用顺序 */
    private final List<List<String>> startArgs = new CopyOnWriteArrayList<>();
    /** 被删除的容器名（含不存在时的兜底删除） */
    private final List<String> removed = new CopyOnWriteArrayList<>();
    /** 收到的代理请求，按调用顺序 */
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    /** 引擎层抛错次数（模拟 docker 不可用） */
    private final AtomicInteger execErrorCount = new AtomicInteger();
    /** 启动容器次数 */
    private final AtomicInteger starts = new AtomicInteger();
    /** 对账时返回的遗留容器 */
    volatile List<String> legacyContainerIds = List.of();

    @Override
    public boolean probe(Duration timeout) {
        return probeAvailable;
    }

    /**
     * 按脚本或 {@link #probeAvailable} 返回探测结果；失败时按 {@link #probeFailureRetryable}
     * 区分短暂 / 明确，便于覆盖重试与不重试两条路径。
     *
     * <p>仍然调用 {@link #probe(Duration)} 取默认结果，保证匿名子类覆盖 probe 的断言仍然生效。
     */
    @Override
    public ProbeResult probeDetailed(Duration timeout) {
        probeCalls.incrementAndGet();
        Boolean scripted = probeScript.poll();
        boolean available = scripted != null ? scripted : probe(timeout);
        if (scripted != null) {
            probeAvailable = scripted;
        }
        if (available) {
            return ProbeResult.ready();
        }
        return probeFailureRetryable
                ? ProbeResult.transientFailure("模拟短暂不可用")
                : ProbeResult.explicitFailure("模拟 Docker 未安装");
    }

    /**
     * @param values 依次返回的探测结果；用完后回落到 {@link #probeAvailable}
     */
    void scriptProbes(Boolean... values) {
        probeScript.addAll(List.of(values));
    }

    /**
     * @return 探测调用次数
     */
    int probeCount() {
        return probeCalls.get();
    }

    @Override
    public boolean imageExists(String image, Duration timeout) {
        return imagePresent;
    }

    @Override
    public void pullImage(String image, Duration timeout) {
        imagePresent = true;
    }

    @Override
    public String startContainer(List<String> runArgs, Duration timeout) {
        if (startDelayMillis > 0) {
            try {
                Thread.sleep(startDelayMillis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        if (startFails) {
            throw new DockerCommandException("模拟创建容器失败");
        }
        int index = starts.incrementAndGet();
        String name = null;
        String session = null;
        Path host = null;
        int workdirIndex = indexOf(runArgs, "--workdir");
        String containerWorkdir = workdirIndex >= 0 ? runArgs.get(workdirIndex + 1) : "/workspace";
        for (int i = 0; i < runArgs.size(); i++) {
            String arg = runArgs.get(i);
            if ("--name".equals(arg) && i + 1 < runArgs.size()) {
                name = runArgs.get(i + 1);
            }
            if ("--label".equals(arg) && i + 1 < runArgs.size()) {
                String label = runArgs.get(i + 1);
                if (label.startsWith(SandboxContainers.LABEL_SESSION + "=")) {
                    session = label.substring((SandboxContainers.LABEL_SESSION + "=").length());
                }
            }
            if ("-v".equals(arg) && i + 1 < runArgs.size()) {
                host = parseMountHost(runArgs.get(i + 1), containerWorkdir);
            }
        }
        if (name == null || host == null) {
            throw new DockerCommandException("模拟启动参数缺少 --name 或 -v");
        }
        startArgs.add(List.copyOf(runArgs));
        mounts.put(name, host);
        if (session != null) {
            sessions.put(name, session);
        }
        running.add(name);
        return "fake-id-" + index;
    }

    @Override
    public boolean isRunning(String name, Duration timeout) {
        return running.contains(name);
    }

    @Override
    public void remove(String name, Duration timeout) {
        removed.add(name);
        running.remove(name);
        mounts.remove(name);
        sessions.remove(name);
    }

    @Override
    public List<String> listSandboxContainerIds(Duration timeout) {
        return legacyContainerIds;
    }

    @Override
    public ProcessResult exec(String container, String payload, Duration timeout) {
        if (execFails) {
            execErrorCount.incrementAndGet();
            throw new DockerCommandException("模拟 docker 引擎不可用");
        }
        try {
            JsonNode request = JSON.readTree(payload);
            requests.add(request);
            String op = request.path("op").asText("");
            if ("ping".equals(op)) {
                return new ProcessResult(0, pingStdout, "", false);
            }
            Path host = mounts.get(container);
            if (host == null) {
                return ok(JSON.createObjectNode().put("ok", false).put("error", "容器不存在"));
            }
            return dispatch(op, request, host);
        } catch (IOException ex) {
            throw new DockerCommandException("模拟代理请求解析失败", ex);
        }
    }

    private ProcessResult dispatch(String op, JsonNode request, Path host) throws IOException {
        switch (op) {
            case "write":
                return ok(writeFile(request, host));
            case "read":
                return ok(readFile(request, host));
            case "exists": {
                Path target = resolve(host, request.path("path").asText(""));
                return ok(JSON.createObjectNode().put("ok", true).put("exists", Files.exists(target)));
            }
            case "list":
                return ok(listFiles(request, host));
            case "exec": {
                // 模拟容器内命令对挂载工作区的写盘；命令本身仍由平台侧断言（本引擎不跑真进程）
                java.util.function.Consumer<Path> sideEffect = execSideEffect;
                if (sideEffect != null) {
                    sideEffect.accept(host);
                }
                ObjectNode response = JSON.createObjectNode().put("ok", true);
                response.put("exitCode", execExitCode);
                response.put("stdout", Base64.getEncoder().encodeToString(
                        execStdout.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                response.put("stderr", Base64.getEncoder().encodeToString(
                        execStderr.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                response.put("timedOut", execTimedOut);
                return ok(response);
            }
            default:
                return ok(JSON.createObjectNode().put("ok", false).put("error", "未知操作 " + op));
        }
    }

    private ObjectNode writeFile(JsonNode request, Path host) throws IOException {
        Path target = resolve(host, request.path("path").asText(""));
        Files.createDirectories(target.getParent());
        byte[] content = Base64.getDecoder().decode(request.path("data").asText(""));
        boolean append = "APPEND".equalsIgnoreCase(request.path("mode").asText(""));
        long existing = Files.isRegularFile(target) ? Files.size(target) : 0L;
        long maxBytes = request.path("maxBytes").asLong(0);
        if (maxBytes > 0 && (append ? existing : 0L) + content.length > maxBytes) {
            return JSON.createObjectNode().put("ok", false).put("error", "超过单文件上限");
        }
        if (append) {
            Files.write(target, content, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } else {
            Files.write(target, content);
        }
        ObjectNode response = JSON.createObjectNode().put("ok", true);
        response.put("relativePath", request.path("path").asText(""));
        response.put("writtenBytes", content.length);
        response.put("totalSize", Files.size(target));
        return response;
    }

    private ObjectNode readFile(JsonNode request, Path host) throws IOException {
        Path target = resolve(host, request.path("path").asText(""));
        if (!Files.isRegularFile(target)) {
            return JSON.createObjectNode().put("ok", false).put("error", "文件不存在");
        }
        ObjectNode response = JSON.createObjectNode().put("ok", true);
        response.put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(target)));
        return response;
    }

    private ObjectNode listFiles(JsonNode request, Path host) throws IOException {
        int maxEntries = Math.max(1, request.path("maxEntries").asInt(200));
        ArrayNode entries = JSON.createArrayNode();
        try (Stream<Path> walk = Files.walk(host, Math.max(1, request.path("maxDepth").asInt(3)))) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path file : files) {
                if (entries.size() >= maxEntries) {
                    break;
                }
                entries.add(JSON.createObjectNode()
                        .put("path", host.relativize(file).toString().replace('\\', '/'))
                        .put("size", Files.size(file))
                        .put("modifiedAt", Files.getLastModifiedTime(file).toMillis()));
            }
        }
        return JSON.createObjectNode().put("ok", true).set("entries", entries);
    }

    private static Path resolve(Path host, String relative) {
        String normalized = relative == null ? "" : relative.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        Path target = host.resolve(normalized).normalize();
        if (!target.startsWith(host)) {
            throw new IllegalArgumentException("路径越界：" + relative);
        }
        return target;
    }

    private static ProcessResult ok(JsonNode node) throws IOException {
        return new ProcessResult(0, JSON.writeValueAsString(node), "", false);
    }

    /**
     * 从 `-v <host>:<container>:rw` 里取出宿主路径；Windows 盘符里的冒号不能当分隔符。
     */
    private static Path parseMountHost(String volume, String containerWorkdir) {
        String tail = ":" + containerWorkdir + ":rw";
        int index = volume.lastIndexOf(tail);
        if (index <= 0) {
            index = volume.lastIndexOf(":" + containerWorkdir);
        }
        if (index <= 0) {
            throw new DockerCommandException("模拟挂载参数无法解析：" + volume);
        }
        return Path.of(volume.substring(0, index)).toAbsolutePath().normalize();
    }

    private static int indexOf(List<String> args, String key) {
        return args.indexOf(key);
    }

    /**
     * @return 已启动的容器数量
     */
    int startCount() {
        return starts.get();
    }

    /**
     * @return 每次启动的完整参数
     */
    List<List<String>> startArgs() {
        return new ArrayList<>(startArgs);
    }

    /**
     * @return 被删除的容器名（按调用顺序）
     */
    List<String> removedNames() {
        return new ArrayList<>(removed);
    }

    /**
     * @return 收到的代理请求
     */
    List<JsonNode> requests() {
        return new ArrayList<>(requests);
    }

    /**
     * @return 引擎层异常次数（用于判断降级后是否还在打 Docker）
     */
    int execErrorCount() {
        return execErrorCount.get();
    }

    /**
     * @param sessionKey 会话键
     * @return 该会话当前登记的容器名；没有时 null
     */
    String containerOf(String sessionKey) {
        for (Map.Entry<String, String> entry : sessions.entrySet()) {
            if (entry.getValue().equals(sessionKey) && running.contains(entry.getKey())) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * 模拟容器崩溃：仍在登记表里，但不再是 running。
     *
     * @param name 容器名
     */
    void crash(String name) {
        running.remove(name);
    }

    /**
     * 启动参数里是否出现某个片段（测试断言不允许挂 docker.sock 等）。
     *
     * @param fragment 片段
     * @return true 表示出现过
     */
    boolean anyStartArgContains(String fragment) {
        String lower = fragment.toLowerCase(Locale.ROOT);
        for (List<String> args : startArgs) {
            for (String arg : args) {
                if (arg.toLowerCase(Locale.ROOT).contains(lower)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * @return 启动参数里的某个选项值；没有时 null
     */
    String startArgValue(String option) {
        for (List<String> args : startArgs) {
            int index = args.indexOf(option);
            if (index >= 0 && index + 1 < args.size()) {
                return args.get(index + 1);
            }
        }
        return null;
    }

    /**
     * 清空记录，便于单个用例内分段断言。
     */
    void reset() {
        startArgs.clear();
        removed.clear();
        requests.clear();
        legacyContainerIds = List.of();
    }

    /**
     * 便于断言运行中的容器数量。
     *
     * @return 当前 running 的容器名
     */
    Set<String> runningContainers() {
        return Set.copyOf(running);
    }

    /**
     * 会话键 → 容器名映射，仅测试使用。
     *
     * @return 快照
     */
    Map<String, String> sessionToContainer() {
        return new LinkedHashMap<>(sessions);
    }
}
