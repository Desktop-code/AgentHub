package com.agenthub.runtime.infra.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 基于本机 {@code docker} CLI 的客户端实现。所属域：runtime 的 infra。
 *
 * <p>为什么用 CLI 而不是再引一个 Docker SDK：本刀只需要探测、拉镜像、起停容器和
 * {@code docker exec} 四件事，CLI 与 Docker Desktop / Linux 引擎的行为一致，
 * 也不会把客户端依赖扩散到业务代码。所有调用都集中在容器池里。
 *
 * <p>线程安全：无状态，可并发调用；每次调用独立进程。
 */
@Component
public class DockerCliEngine implements DockerEngine {

    private static final Logger log = LoggerFactory.getLogger(DockerCliEngine.class);

    /** 日志里命令输出最多保留的字符数，避免异常输出刷屏 */
    private static final int MAX_LOG_CHARS = 300;
    /** 容器内执行代理客户端脚本的固定路径 */
    private static final String AGENT_CLIENT = "/opt/agenthub/agentctl.py";

    @Override
    public boolean probe(Duration timeout) {
        return probeDetailed(timeout).available();
    }

    /**
     * 探测 Docker 引擎并区分「短暂失败」与「明确失败」。
     *
     * <p>短暂失败只包括超时和连接暂不可用（连接拒绝、管道 / 套接字尚未出现）；
     * 未安装、权限不足等明确失败直接返回不可重试，避免每次都空等重试预算。
     *
     * @param timeout 单次探测超时
     * @return 带分类的探测结果
     */
    @Override
    public ProbeResult probeDetailed(Duration timeout) {
        try {
            ProcessResult result = run(List.of("info", "--format", "{{.ServerVersion}}"), null, timeout);
            if (result.succeeded()) {
                return ProbeResult.ready();
            }
            // Docker Desktop 正在启动时通常是管道 / 连接类错误，值得在本次懒启动里短暂重试
            ProbeResult classified = classifyProbeFailure(result);
            log.warn("[Agent][sandbox] docker 探测失败 retryable={} err={}",
                    classified.retryable(), brief(classified.detail()));
            return classified;
        } catch (RuntimeException ex) {
            // 无法启动 docker 进程（未安装等）：明确失败，不重试
            log.warn("[Agent][sandbox] docker 探测失败 retryable=false err={}", brief(ex.getMessage()));
            return ProbeResult.explicitFailure(ex.getMessage());
        }
    }

    /**
     * 按 docker CLI 的输出判断失败类型。包级可见，便于单测直接覆盖本机错误文案。
     *
     * @param result 一次失败的探测结果
     * @return 超时 / 连接暂不可用为短暂失败，其余为明确失败
     */
    static ProbeResult classifyProbeFailure(ProcessResult result) {
        if (result.timedOut()) {
            return ProbeResult.transientFailure("docker 探测超时");
        }
        String text = ((result.stderr() == null ? "" : result.stderr())
                + " " + (result.stdout() == null ? "" : result.stdout()))
                .toLowerCase(Locale.ROOT);
        // 权限不足是明确失败：重试也不会获得权限，直接按原规则降级或拒绝
        if (text.contains("permission denied") || text.contains("access is denied")
                || text.contains("operation not permitted")) {
            return ProbeResult.explicitFailure(brief(text));
        }
        // 连接拒绝、守护进程未启动、Windows 管道或 Unix 套接字尚不存在：引擎可能正在启动
        boolean connectTemporarilyUnavailable = text.contains("cannot connect")
                || text.contains("error during connect")
                || text.contains("connection refused")
                || text.contains("daemon is not running")
                || text.contains("is the docker daemon running")
                || text.contains("temporarily unavailable")
                || text.contains("deadline exceeded")
                || text.contains("timeout")
                || (text.contains("pipe") && (text.contains("not found")
                        || text.contains("cannot find") || text.contains("not exist")))
                || (text.contains("docker.sock") && (text.contains("no such file")
                        || text.contains("not found")));
        return connectTemporarilyUnavailable
                ? ProbeResult.transientFailure(brief(text))
                : ProbeResult.explicitFailure(brief(text));
    }

    @Override
    public boolean imageExists(String image, Duration timeout) {
        return run(List.of("image", "inspect", image), null, timeout).succeeded();
    }

    @Override
    public void pullImage(String image, Duration timeout) {
        ProcessResult result = run(List.of("pull", image), null, timeout);
        if (!result.succeeded()) {
            throw new DockerCommandException("拉取沙箱镜像失败 image=" + image + " err=" + brief(result.stderr()));
        }
    }

    @Override
    public String startContainer(List<String> runArgs, Duration timeout) {
        ProcessResult result = run(runArgs, null, timeout);
        if (!result.succeeded()) {
            throw new DockerCommandException("创建沙箱容器失败 err=" + brief(result.stderr()));
        }
        // docker run -d 正常只输出容器 ID；有的环境会在前面带提示，取最后一行更稳
        String[] lines = result.stdout().trim().split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].isBlank()) {
                return lines[i].trim();
            }
        }
        throw new DockerCommandException("创建沙箱容器失败：docker run 没有返回容器 ID");
    }

    @Override
    public boolean isRunning(String name, Duration timeout) {
        ProcessResult result = run(List.of("inspect", "-f", "{{.State.Running}}", name), null, timeout);
        return result.succeeded() && "true".equalsIgnoreCase(result.stdout().trim());
    }

    @Override
    public void remove(String name, Duration timeout) {
        ProcessResult result = run(List.of("rm", "-f", name), null, timeout);
        if (!result.succeeded()) {
            // 容器可能已经不在了：只记一句，回收流程不能因为一次删除失败而中断
            log.debug("[Agent][sandbox] 删除容器未成功 name={} err={}", name, brief(result.stderr()));
        }
    }

    @Override
    public List<String> listSandboxContainerIds(Duration timeout) {
        ProcessResult result = run(List.of("ps", "-aq", "--filter", "label=agenthub.sandbox=true"), null, timeout);
        if (!result.succeeded()) {
            log.warn("[Agent][sandbox] 列出沙箱容器失败 err={}", brief(result.stderr()));
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (String line : result.stdout().split("\\R")) {
            if (!line.isBlank()) {
                ids.add(line.trim());
            }
        }
        return ids;
    }

    @Override
    public ProcessResult exec(String container, String payload, Duration timeout) {
        // 通过 docker exec 把请求交给容器内常驻代理；不把任何端口暴露到宿主机
        return run(List.of("exec", "-i", container, "python", "-B", AGENT_CLIENT), payload, timeout);
    }

    /**
     * 执行一次 docker 命令。
     *
     * @param args    以子命令开头的参数（如 run / exec / inspect）
     * @param stdin   需要写入标准输入的内容，可为空
     * @param timeout 超时
     * @return 进程结果
     */
    private ProcessResult run(List<String> args, String stdin, Duration timeout) {
        List<String> command = new ArrayList<>(args.size() + 1);
        command.add("docker");
        command.addAll(args);
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(false).start();
        } catch (IOException ex) {
            throw new DockerCommandException("无法启动 docker 命令：" + brief(ex.getMessage()), ex);
        }
        StreamCollector out = new StreamCollector(process.getInputStream());
        StreamCollector err = new StreamCollector(process.getErrorStream());
        Thread outThread = daemon(out, "sandbox-docker-out");
        Thread errThread = daemon(err, "sandbox-docker-err");
        outThread.start();
        errThread.start();
        try {
            // 有 stdin 时写完后必须关闭，否则 docker exec 会一直等输入
            try (OutputStream os = process.getOutputStream()) {
                if (stdin != null && !stdin.isEmpty()) {
                    os.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            }
            long millis = timeout == null ? 30_000L : Math.max(1000L, timeout.toMillis());
            boolean finished = process.waitFor(millis, TimeUnit.MILLISECONDS);
            boolean timedOut = false;
            if (!finished) {
                timedOut = true;
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            joinQuietly(outThread);
            joinQuietly(errThread);
            int exit = timedOut ? -1 : exitCodeQuietly(process);
            return new ProcessResult(exit, out.text(), err.text(), timedOut);
        } catch (IOException ex) {
            process.destroyForcibly();
            throw new DockerCommandException("写入 docker 进程失败：" + brief(ex.getMessage()), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new DockerCommandException("docker 命令被中断", ex);
        }
    }

    private static Thread daemon(Runnable body, String name) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(2000L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        // 线程仍未结束时不让调用方无限等：text() 取已经读到的部分
    }

    private static int exitCodeQuietly(Process process) {
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException ex) {
            return -1;
        }
    }

    private static String brief(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\r', ' ').replace('\n', ' ').trim();
        return flat.length() <= MAX_LOG_CHARS ? flat : flat.substring(0, MAX_LOG_CHARS) + "…";
    }

    /**
     * 后台读取一个进程流，避免 stdout/stderr 任一方向写满管道导致死锁。
     */
    private static final class StreamCollector implements Runnable {

        private final InputStream stream;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        private StreamCollector(InputStream stream) {
            this.stream = stream;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[8192];
            try (InputStream in = stream) {
                int read;
                while ((read = in.read(chunk)) >= 0) {
                    synchronized (buffer) {
                        buffer.write(chunk, 0, read);
                    }
                }
            } catch (IOException ignored) {
                // 进程被强杀时读流会抛错，已读到的部分仍然有效
            }
        }

        private String text() {
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
        }
    }
}
