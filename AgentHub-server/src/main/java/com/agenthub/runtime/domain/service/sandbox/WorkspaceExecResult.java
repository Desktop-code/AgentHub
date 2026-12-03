package com.agenthub.runtime.domain.service.sandbox;

import java.nio.charset.StandardCharsets;

/**
 * 一次沙箱内命令执行的结果。所属域：runtime 的 domain。
 *
 * <p>执行类工具只依赖本记录，不接触 Docker 或进程参数。
 *
 * @param exitCode 进程退出码；被信号终止或代理返回异常时可能为 -1
 * @param stdout   标准输出原始字节（按 UTF-8 展示由调用方决定）
 * @param stderr   标准错误原始字节
 * @param timedOut 是否因超过单次执行时限被终止
 */
public record WorkspaceExecResult(int exitCode, byte[] stdout, byte[] stderr, boolean timedOut) {

    /**
     * @return 便于日志与工具回显的 UTF-8 标准输出
     */
    public String stdoutText() {
        return stdout == null ? "" : new String(stdout, StandardCharsets.UTF_8);
    }

    /**
     * @return 便于日志与工具回显的 UTF-8 标准错误
     */
    public String stderrText() {
        return stderr == null ? "" : new String(stderr, StandardCharsets.UTF_8);
    }
}
