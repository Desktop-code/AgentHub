package com.agenthub.eval.domain.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 单 case 试跑产物摘要。所属域：eval 的 domain。
 * <p>过程字段（工具成败、入参摘要、路由、检索、调用次数、缓存命中、提示词分段、结束原因）
 * 从这次运行对应的调用追踪读取；追踪里没有的字段留空，不编造默认值。
 * <p>敏感字段：禁止携带 apiKey / Token；工具入参只留追踪侧已打码的摘要。
 */
@Data
public class EvalArtifact {

    /** 现网试跑会话 id（字符串化，便于与 eval_result.session_id 对齐） */
    private String sessionId;
    /** 观测 traceId；缺省可空（埋点失败不因此把成功打成 ERROR） */
    private String traceId;
    /** 门面返回的本轮状态：SUCCESS / FAILED / CANCELLED 等 */
    private String status;
    /** 终答预览（已截断） */
    private String finalAnswer;
    /** 工具调用摘要，可空列表 */
    private List<ToolCallSummary> toolCalls = new ArrayList<>();
    /** 用量摘要，可空 */
    private UsageSummary usage;
    /** 是否命中缓存；追踪里没有该字段时为 null，禁止默认写成否 */
    private Boolean cacheHit;
    /** 墙钟耗时（毫秒） */
    private Integer latencyMs;
    /** 结束原因；追踪里没有时留空，禁止编造 */
    private String finishReason;
    /** 基础设施/业务失败摘要；成功时为空 */
    private String errorSummary;
    /**
     * 提示词分段字符数（如 user_total / recent / short）；追踪里没有时为 null。
     * RuleScorer 的 prompt_chars_max 读此字段；缺省且断言存在 → 该条 fail。
     */
    private java.util.Map<String, Integer> promptBreakdown;
    /** 多轮产物；单轮为空列表 */
    private List<TurnSummary> turns = new ArrayList<>();
    /** 本次追踪上的 LLM 调用次数；追踪缺失时为 null */
    private Integer llmCallCount;
    /** 本次追踪上的工具调用次数；追踪缺失时为 null */
    private Integer toolCallCount;
    /** 路由决定（追踪里有才写入） */
    private List<String> routeDecisions = new ArrayList<>();
    /** 子 Agent 主键（追踪里有才写入） */
    private List<Long> childAgentIds = new ArrayList<>();
    /** 检索命中摘要（追踪里有才写入） */
    private List<RetrieveHitSummary> retrieveHits = new ArrayList<>();
    /**
     * 本次会话工作区留下的产物文件。来自会话文件清单的当前有效行；
     * 清单读不到时保持空列表，禁止编造文件名。
     */
    private List<FileSummary> files = new ArrayList<>();
    /** 本次追踪上的步骤摘要（含失败步），供过程检查使用 */
    private List<StepSummary> steps = new ArrayList<>();
    /** 方案上场成员（追踪 AGENT 步），单 Agent 时通常只有自己 */
    private List<MemberSummary> members = new ArrayList<>();
    /** 方案成员之间的交接：后一位上场且与前一位不是同一人 */
    private List<HandoffSummary> handoffs = new ArrayList<>();
    /** 本次工作流运行主键；Agent / 方案评测为空 */
    private Long workflowRunId;
    /** 工作流是否到达 SUCCESS / FAILED / CANCELLED 终态；非工作流评测为空 */
    private Boolean reachedTerminal;
    /** 工作流停在人工节点且用例没有声明处理方式 */
    private Boolean pausedHuman;
    /** 本次工作流经过的节点；非工作流评测为空列表 */
    private List<NodeSummary> nodes = new ArrayList<>();

    /**
     * 多轮中的一轮摘要。所属域：eval。
     */
    @Data
    public static class TurnSummary {
        /** 从 1 起的轮次 */
        private Integer index;
        /** 本轮用户输入 */
        private String message;
        /** 本轮终答 */
        private String finalAnswer;
        /** 本轮状态 */
        private String status;
        /** 本轮判定：PASS|FAIL|ERROR|PENDING_ASSERT */
        private String verdict;
        /** 本轮规则摘要 */
        private String ruleSummary;
        /** 本轮会话 */
        private String sessionId;
        /** 本轮链路 */
        private String traceId;
    }

    /**
     * 工具调用一行摘要。所属域：eval。
     */
    @Data
    public static class ToolCallSummary {
        /** 工具名，取追踪 TOOL 步的 toolName / name */
        private String name;
        /** 是否成功，取追踪 toolSuccess（缺省再看步骤状态）；未知时为 null */
        private Boolean success;
        /** 入参脱敏摘要，取追踪 inputText 再按 obs 打码规则处理 */
        private String argsDigest;
    }

    /**
     * 一次检索命中摘要。所属域：eval。
     */
    @Data
    public static class RetrieveHitSummary {
        /** 检索问句（追踪已打码） */
        private String query;
        /** 命中条数 */
        private Integer hitCount;
        /** 知识库 id */
        private Long kbId;
        /** topK */
        private Integer topK;
    }

    /**
     * Token 用量摘要。所属域：eval。
     */
    @Data
    public static class UsageSummary {
        private Integer prompt;
        private Integer completion;
        private Integer total;
    }

    /**
     * 工作区留下的一份产物文件。所属域：eval。
     */
    @Data
    public static class FileSummary {
        /** 展示名：逻辑路径的末段 */
        private String name;
        /** 相对会话根的逻辑路径 */
        private String path;
        /** 扩展名（不含点，小写）；没有扩展名时留空 */
        private String type;
    }

    /**
     * 调用追踪上的一步。所属域：eval。
     */
    @Data
    public static class StepSummary {
        /** 步骤类型：TOOL / AGENT / LLM 等 */
        private String type;
        /** 步骤名或工具名 */
        private String name;
        /** 步骤终态：OK / ERROR / CANCELLED 等 */
        private String status;
        /** 是否成功；未知时为 null，禁止把未知写成成功 */
        private Boolean success;
    }

    /**
     * 方案上场的一位成员。所属域：eval。
     */
    @Data
    public static class MemberSummary {
        /** 成员展示名，取 AGENT 步的 name */
        private String name;
        /** 子 Agent 主键 */
        private Long agentId;
        /** 追踪 attrs 里的 ma.role，可空 */
        private String role;
        /** 是否检查 / 闸门 / 评审成员 */
        private Boolean check;
    }

    /**
     * 一次成员交接。所属域：eval。
     */
    @Data
    public static class HandoffSummary {
        /** 交出的成员名 */
        private String from;
        /** 接手的成员名 */
        private String to;
    }

    /**
     * 工作流本次运行经过的一个节点。所属域：eval。
     */
    @Data
    public static class NodeSummary {
        /** 画布节点 id */
        private String nodeId;
        /** 节点编码 */
        private String nodeCode;
        /** 节点类型：START / AGENT / HUMAN / END 等 */
        private String nodeType;
        /** 节点运行态 */
        private String status;
    }
}
