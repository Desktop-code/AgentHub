package com.agenthub.runtime.domain.service.sandbox;

/**
 * 一次沙箱写入的结果。所属域：runtime 的 domain。
 *
 * @param relativePath 相对会话工作区根的路径（统一 / 分隔，不含 /workspace/ 前缀）
 * @param writtenBytes 本次写入的字节数
 * @param totalSize    写入后文件的完整字节数（追加写时大于本次写入量）
 */
public record WorkspaceWriteResult(String relativePath, long writtenBytes, long totalSize) {
}
