package com.agenthub.runtime.domain.service.sandbox;

/**
 * 会话结束时的沙箱回收钩子。所属域：runtime 的 domain。
 *
 * <p>调用方是现有的会话收口路径（取消、空闲收口、删除）；实现方是容器池。
 * 只删容器，<b>不</b>删工作区文件：回放、下载和下一轮续跑都要继续读同一份目录。
 *
 * <p>实现必须可被重复调用（幂等），失败只记日志，不能把会话收口流程打断。
 */
public interface SessionSandboxLifecycle {

    /**
     * 会话结束时回收该会话的沙箱容器。
     *
     * @param rawSessionId 引擎口径的会话标识或 {@code trial-<主键>}；实现侧负责归一化
     */
    void onSessionClosed(String rawSessionId);
}
