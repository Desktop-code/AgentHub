package com.agenthub.runtime.infra.sandbox;

/**
 * 沙箱容器/执行代理不可用。所属域：runtime 的 infra。
 *
 * <p>与「命令退出码非 0」区分：本异常表示隔离环境本身没起来或已损坏，
 * 自动模式据此降级为目录隔离，强制容器模式据此让工具调用失败。
 */
public class SandboxUnavailableException extends RuntimeException {

    public SandboxUnavailableException(String message) {
        super(message);
    }

    public SandboxUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
