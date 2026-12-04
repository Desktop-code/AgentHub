package com.agenthub.runtime.model.acl.impl;

import com.agenthub.runtime.model.acl.UnifiedStreamEvent;
import com.agenthub.runtime.model.acl.UnifiedUsage;

import java.util.List;

/**
 * 厂商流式解码器契约（仅 impl 包内部使用）。所属域：runtime（模型出站 ACL 的实现细节）。
 * 三家 Adapter 各自实现本接口做「chunk → Unified 事件」的状态机，但<b>收尾逻辑完全相同</b>，
 * 由 {@link StreamAssembler} 统一负责，避免每个 Adapter 各写一份 done 兜底而逐渐漂移。
 * 调用方：{@link StreamAssembler#complete}，只在该流的单条 Reactor 订阅链上顺序调用。
 * 线程约束：实现均非线程安全，一个流实例必须新建一个解码器，禁止跨流复用。
 */
interface VendorStreamDecoder {

    /**
     * 解析一帧 data 载荷并产出 0..N 个事件。
     * 一帧可能同时带思考、正文与工具调用分片，所以返回列表而非单值。
     *
     * @param payload 一帧 data 文本（不含 data: 前缀）
     * @return 顺序化的事件列表；解析失败应返回空列表而不是抛异常，避免一帧脏数据打断整条流
     */
    List<UnifiedStreamEvent> onPayload(String payload);

    /**
     * 收尾时把还没发过 completed 的工具调用补发出去。
     *
     * @return completed 事件列表；没有待补的调用时返回空列表
     */
    List<UnifiedStreamEvent> drainCompleted();

    /**
     * @return 当前已知用量，可能为 null（上游未返回 usage）
     */
    UnifiedUsage usage();

    /**
     * 上游是否已经给出「这一轮正文结束」的明确信号。
     *
     * <p>用于区分两种空闲超时：
     * <ul>
     *   <li>已收到 finish_reason / message_stop，只是连接迟迟不走 [DONE] 或 EOF——活已经干完，
     *       按正常收尾，不把完整终答改判成「模型流式响应超时」；</li>
     *   <li>没有任何结束信号就静默——真的没写完，仍按超时失败收尾。</li>
     * </ul>
     * 结束原因本身是 ERROR 的不算完成，错误不能被空闲超时吞掉。
     *
     * @return true 表示结束帧已到且不是错误结束
     */
    default boolean completed() {
        return false;
    }

    /**
     * 最后一帧的短类型摘要，仅供排查日志使用。
     *
     * <p>必须返回枚举式的短文本（如 {@code content} / {@code thinking} / {@code tool_call} /
     * {@code finish:stop}），禁止返回正文、原始 JSON、请求头或 Key；还没收到可识别帧时返回 {@code none}。
     * 默认返回 {@code none}，实现按厂商帧结构覆写。
     *
     * @return 最后一帧短类型
     */
    default String lastFrameSummary() {
        return "none";
    }

    /**
     * 组装正常的 done 事件。实现需保证 finishReason 非 null。
     *
     * @return done 事件
     */
    UnifiedStreamEvent doneEvent();
}
