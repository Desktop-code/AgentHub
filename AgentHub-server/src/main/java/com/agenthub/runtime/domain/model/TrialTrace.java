package com.agenthub.runtime.domain.model;

import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import lombok.Data;

/**
 * 一轮试跑里的中间步。所属域：runtime。
 * 只有引擎给出的思考或工具结果才会出现。思考正文为空时不要建 REASONING。
 */
@Data
public class TrialTrace {

    /** REASONING 或 TOOL */
    private EventType type;
    /** 工具名。推理可空 */
    private String name;
    /** 工具是否成功。推理忽略 */
    private boolean success;
    /** 工具入参。已脱敏，禁止密钥原文；推理为空 */
    private String arguments;
    /** 推理全文或工具结果。调用方写入前再脱敏 */
    private String content;
    /**
     * 本次工具调用实际落的后端；仅 TOOL 有效，老数据 / 未采集时为 null。
     *
     * <p>它是「这一次调用」的结果，不是会话当前模式；中途降级时，已完成的容器调用仍保留
     * {@link SandboxMode#CONTAINER}，之后的目录调用为 {@link SandboxMode#DIRECTORY}。
     * 前端只在 CONTAINER 时显示【容器】，null 一律不显示，避免旧回放被臆补。
     */
    private SandboxMode sandboxMode;
}
