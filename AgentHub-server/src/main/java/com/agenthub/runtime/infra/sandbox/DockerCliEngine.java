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
        try {
            return run(List.of("info", "--format", "{{.ServerVersion}}"), null, timeout).succeeded();
        } catch (RuntimeException ex) {
            // Docker 未安装 / 引擎未启动都走这里：返回 false，由上层决定降级还是拒绝
            log.warn("[Agent][sandbox] docker 探测失败 err={}", brief(ex.getMessage()));
            return false;
        }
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
