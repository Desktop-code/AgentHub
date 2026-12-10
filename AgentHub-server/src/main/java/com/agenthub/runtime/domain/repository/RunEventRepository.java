package com.agenthub.runtime.domain.repository;

import com.agenthub.runtime.domain.model.RunEvent;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 试跑事件仓储。所属域：runtime。序号在同一会话内递增，调用方在单飞锁内写入。
 */
public interface RunEventRepository {

    /**
     * @param sessionId 会话主键
     * @return 未分页的全部事件，seq 升序
     */
    List<RunEvent> listBySessionId(Long sessionId);

    /**
     * 只取「已答复询问 / 成员结论」判定要用的轻量行：类型、序号、摘要，不读正文。
     *
     * <p>方案主规划需要本会话已落库的结构化事实，但不能把整段助手正文、工具日志
     * 或思考过程重新灌进上下文；因此这里只回摘要列，体积由上层再截断。
     *
     * @param sessionId 会话主键
     * @return 按序号升序的轻量事件；contentText 恒为空
     */
    List<RunEvent> listSummariesBySessionId(Long sessionId);

    /**
     * 只取判定「这一轮写没写完」要用的字段：类型、序号，以及计划事件的正文。
     * 助手正文不读出来，避免左栏分页和启动扫描把整段回答拉进内存。
     *
     * @param sessionIds 会话主键，可空
     * @return 这些会话的轻量事件，按会话和序号升序
     */
    List<RunEvent> listClosureMarks(Collection<Long> sessionIds);

    /**
     * @param sessionId 会话主键
     * @return 下一条 seq，空会话从 1 开始
     */
    int nextSeq(Long sessionId);

    /**
     * @param event 新事件，seq 已填
     * @return 新主键
     */
    Long insert(RunEvent event);

    /**
     * 按主键取一条事件。
     *
     * <p>点选收口要用前端回传的事件主键确认「被点的是哪一张卡」，不能只按
     * optionId 命中当前等待。找不到说明是旧前端 / 已被清理，调用方按失效处理。
     *
     * @param id 事件主键
     * @return 事件；不存在时为空
     */
    default Optional<RunEvent> findById(Long id) {
        // 旧实现（测试替身 / 其它存储）没有这条查询时按「找不到」处理
        return Optional.empty();
    }

    /**
     * 取本会话最近一条仍在等待用户的 CHOICE 事件。
     *
     * <p>等待行只存快照，不存事件主键；这里按落库顺序取最新 waiting，
     * 用来校验用户点的是不是当前那一张。只读正文里的标记，不反序列化整份快照。
     *
     * @param sessionId 会话主键
     * @return 最新等待中的 CHOICE；没有时为空
     */
    default Optional<RunEvent> findLatestWaitingChoice(Long sessionId) {
        // 旧实现没有这条查询时按「没有等待中的选项」处理，点选仍走原有 optionId 校验
        return Optional.empty();
    }

    /**
     * 清空当前会话的步骤。不删会话行。
     *
     * @param sessionId 会话主键
     */
    void deleteBySessionId(Long sessionId);
}
