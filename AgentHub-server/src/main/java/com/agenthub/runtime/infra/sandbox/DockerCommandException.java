package com.agenthub.runtime.infra.sandbox;

/**
 * Docker 命令执行失败。所属域：runtime 的 infra。
 *
 * <p>只由容器后端/容器池内部捕获并转成 {@link SandboxUnavailableException}
 * 或可读的业务失败；业务工具不应看到本异常。
 */
public class DockerCommandException extends RuntimeException {

    public DockerCommandException(String message) {
        super(message);
    }

    public DockerCommandException(String message, Throwable cause) {
        super(message, cause);
    }
}
