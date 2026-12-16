package com.agenthub.workflow.domain.repository;

import com.agenthub.workflow.domain.model.WorkflowRun;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 运行实例仓储。所属域：workflow 的 domain。
 * <p>状态写入必须走 {@link #updateStatus}（不带状态判断）或
 * {@link #updateStatusIfMatches}（乐观迁移）；禁止提供「整行 update」把状态当普通字段改。
 */
public interface WorkflowRunRepository {

    /**
     * @param run 新实例（需带 graphJson / releaseId / status）
     * @return 新主键
     */
    Long insert(WorkflowRun run);

    /**
     * @param id 主键
     * @return 实例；不存在为空
     */
    Optional<WorkflowRun> findById(Long id);

    /**
     * 条件迁移：仅当库里当前状态等于 expectFrom 时写入新状态。
     *
     * @param id          主键
     * @param expectFrom  期望的当前状态（防并发双写）
     * @param to          目标状态（调用方已过状态机）
     * @param errorSummary 失败 / 取消摘要；可空
     * @param outputJson  终态输出；可空（为空表示不改）
     * @param endTime     终态时间；可空（为空表示不改）
     * @param operatorId  操作人
     * @return true 表示实际写入了一行
     */
    boolean updateStatusIfMatches(Long id, String expectFrom, String to, String errorSummary,
                                  String outputJson, LocalDateTime endTime, Long operatorId);

    /**
     * 强制写状态（供引擎内部的正常迁移；调用方仍须先过状态机）。
     *
     * @param id           主键
     * @param to           目标状态
     * @param errorSummary 摘要；null 表示清空
     * @param outputJson   输出；null 表示不改
     * @param endTime      终态时间；null 表示不改
     * @param operatorId   操作人
     */
    void updateStatus(Long id, String to, String errorSummary, String outputJson,
                      LocalDateTime endTime, Long operatorId);

    /**
     * 写入本次运行的时限快照与计时状态。
     *
     * <p>只写四列（run_limit_ms / node_limit_ms / run_deadline / waiting_since），
     * 不碰 status / graph_json，避免与调度线程的状态迁移互相覆盖。
     *
     * <p>传 null 的列会写成 NULL（用于「恢复调度时清空等待时刻」）。
     *
     * @param id            主键
     * @param runLimitMs    整段上限毫秒
     * @param nodeLimitMs   单节点上限毫秒；null 表示未配置
     * @param runDeadline   整段截止
     * @param waitingSince  进入等待的时刻；null 表示不在等待
     * @param operatorId    操作人
     */
    void updateRunLimits(Long id, Long runLimitMs, Long nodeLimitMs, LocalDateTime runDeadline,
                         LocalDateTime waitingSince, Long operatorId);

    /**
     * 某个工作流最近的 run，按 id 倒序。
     *
     * @param workflowId 定义 id
     * @param limit      条数上限
     * @return 列表
     */
    List<WorkflowRun> listByWorkflowId(Long workflowId, int limit);

    /**
     * 某工作流最近若干次 run 的 id，按 id 倒序。供 obs 按定义过滤 trace 用（只回 id，不加载整行）。
     *
     * @param workflowId 定义 id
     * @param limit      条数上限；实现方钳制在 [1, 500]
     * @return id 列表；无数据为空列表
     */
    List<Long> recentIdsByWorkflowId(Long workflowId, int limit);

    /**
     * 绑定 obs 根 trace。只写 trace_id 一列，不参与状态机，也不触发状态迁移。
     *
     * @param id      run 主键
     * @param traceId 业务 traceId
     */
    void attachTraceId(Long id, String traceId);

    /**
     * 应用触发的幂等查询：同 app 下同一 clientRequestId 只应有一个 run。
     *
     * @param appId           应用 id
     * @param clientRequestId 调用方幂等键
     * @return 已存在的 run；无则为空
     */
    Optional<WorkflowRun> findByAppAndClientRequestId(Long appId, String clientRequestId);

    /**
     * 工作台防重查询：同一会话 + 同一工作流是否还有未结束的 run（RUNNING / PAUSED_HUMAN）。
     *
     * <p>为什么按库查而不是只靠内存：工作台一轮是同步等待，人工卡点会把 run 停在
     * PAUSED_HUMAN 跨请求存活，只有库里的状态能跨请求判重。
     *
     * @param workflowId        工作流定义 id
     * @param workbenchSessionId 工作台会话 id
     * @return 最近一条未结束 run；没有为空
     */
    Optional<WorkflowRun> findActiveByWorkbenchSession(Long workflowId, Long workbenchSessionId);

    /**
     * 工作台同一会话 + 同一工作流里最近一条已收口的 run（SUCCESS / FAILED / CANCELLED）。
     *
     * <p>用途：用户上一轮跑完之后再提一次「接着已有结果继续做」的请求时，
     * 需要按这一条判断这次请求和上一轮的产物是否相关，而不是把会话里所有旧结果都带上。
     *
     * @param workflowId         工作流定义 id
     * @param workbenchSessionId 工作台会话 id
     * @return 最近一条终态 run；没有为空
     */
    Optional<WorkflowRun> findLatestFinishedByWorkbenchSession(Long workflowId, Long workbenchSessionId);

    /**
     * 同一工作台会话里是否有停在人工审批的运行（不分工作流）。
     *
     * <p>用途：人工审批等待期间发来的普通问题不是审批结果，也不该被当成新一轮问题执行；
     * 对话入口据此先给一句「这句还没有处理」的说明。只看库里的状态，不做任何结算。
     *
     * @param workbenchSessionId 工作台会话 id
     * @return 停在人工审批的运行；没有为空
     */
    Optional<WorkflowRun> findPausedHumanByWorkbenchSession(Long workbenchSessionId);

    /**
     * 工作台续跑查询：同一会话里是否有停在「等待用户回复」的 run。
     *
     * <p>用户下一句送回本 run 时按它定位；一个会话同时只会有一条等待中的运行
     * （同一会话一轮只派发一份工作流），因此取 id 最大的一条即可。
     *
     * @param workbenchSessionId 工作台会话 id
     * @return 等待回复的 run；没有为空
     */
    Optional<WorkflowRun> findWaitingReplyByWorkbenchSession(Long workbenchSessionId);

    /**
     * 把用户回复写进 run 的输入快照。
     *
     * <p>只写 input_json 一列：条件边与后续节点的入参映射都读 {@code $.input.reply}，
     * 因此回复必须落库，不能只留在内存里。状态迁移仍走 {@link #updateStatusIfMatches}。
     *
     * @param id        主键
     * @param inputJson 新的输入 JSON
     * @param operatorId 操作人
     */
    void updateInput(Long id, String inputJson, Long operatorId);

    /**
     * 工作台停止一轮时，找出该会话下全部未结束的 run（CREATED / RUNNING / PAUSED_HUMAN）。
     *
     * <p>为什么按会话而不是按工作流：一轮可能并行扇出多条工作流，用户点「停止」
     * 的语义是停掉整轮，不是只停某一条；先找出全部再逐个走既有取消用例。
     *
     * @param workbenchSessionId 工作台会话 id
     * @return 未结束的 run，按 id 倒序；没有返回空列表
     */
    List<WorkflowRun> listActiveByWorkbenchSession(Long workbenchSessionId);
}
