package com.agenthub.workflow.application.schedule;

import com.agenthub.workflow.domain.enums.HumanTimeoutPolicy;
import com.agenthub.workflow.domain.enums.WorkflowNodeRunStatus;
import com.agenthub.workflow.domain.enums.WorkflowRunStatus;
import com.agenthub.workflow.domain.model.WorkflowHumanTask;
import com.agenthub.workflow.domain.model.WorkflowNode;
import com.agenthub.workflow.domain.model.WorkflowNodeRun;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.repository.WorkflowHumanTaskRepository;
import com.agenthub.workflow.domain.repository.WorkflowNodeRunRepository;
import com.agenthub.workflow.domain.service.WorkflowAgentInvoker;
import com.agenthub.workflow.domain.service.WorkflowAssigneeRule;
import com.agenthub.workflow.domain.service.WorkflowCarriedAnswer;
import com.agenthub.workflow.domain.service.WorkflowNodeConfig;
import com.agenthub.workflow.domain.service.WorkflowNodeInputs;
import com.agenthub.workflow.domain.service.WorkflowStateMachine;
import com.agenthub.workflow.domain.service.WorkflowToolInvoker;
import com.agenthub.workflow.infra.WorkflowProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;

/**
 * Agent、工具、人工节点的计算。所属域：workflow 的 application，与 {@link WorkflowNodeExecutors} 相邻。
 *
 * <p>和控制类节点同一个契约：算出入参、产出、是否停住或失败文案。成功和失败交给引擎的
 * {@code succeed} / {@code handleFailure}。停住（等待用户回复、人工待办）的状态迁移、
 * 发布和写待办在本类按原来的先后做完，引擎不再直接改这两处。
 *
 * <p>单节点超时只返回标记，由引擎在产出落库前收口，不进入成功或等待分支。
 * 循环产出口径和子图推进不在这里。
 */
public class WorkflowActivityNodes {

    private final ObjectMapper json;
    private final WorkflowContextSupport context;
    private final WorkflowAgentInvoker agentInvoker;
    private final WorkflowToolInvoker toolInvoker;
    private final WorkflowRunClockKeeper clockKeeper;
    private final WorkflowNodeRunRepository nodeRuns;
    private final WorkflowHumanTaskRepository humanTasks;
    private final WorkflowCardPublisher publisher;
    private final WorkflowProperties properties;
    private final RunTransition runs;

    /**
     * @param json         组装节点 JSON
     * @param context      图 / 上下文读写
     * @param agentInvoker Agent 出站
     * @param toolInvoker  工具出站
     * @param clockKeeper  单节点超时
     * @param nodeRuns     节点运行行
     * @param humanTasks   人工待办
     * @param publisher    落库后的卡片发布
     * @param properties   人工超时默认值
     * @param runs         run 状态条件迁移，与引擎同一实现
     */
    public WorkflowActivityNodes(ObjectMapper json, WorkflowContextSupport context,
                                 WorkflowAgentInvoker agentInvoker, WorkflowToolInvoker toolInvoker,
                                 WorkflowRunClockKeeper clockKeeper, WorkflowNodeRunRepository nodeRuns,
                                 WorkflowHumanTaskRepository humanTasks, WorkflowCardPublisher publisher,
                                 WorkflowProperties properties, RunTransition runs) {
        this.json = json;
        this.context = context;
        this.agentInvoker = agentInvoker;
        this.toolInvoker = toolInvoker;
        this.clockKeeper = clockKeeper;
        this.nodeRuns = nodeRuns;
        this.humanTasks = humanTasks;
        this.publisher = publisher;
        this.properties = properties;
        this.runs = runs;
    }

    /**
     * Agent 节点：绑定、入参、出站、超时、等待回复或成功产出。
     *
     * @param run         当前 run
     * @param scope       作用域（展示名、边）
     * @param node        节点定义
     * @param row         已写成 RUNNING 的运行行
     * @param ctx         本轮上下文
     * @param operatorId  操作人
     * @param nodeLimitMs 本作用域的单节点上限；0 表示不限
     * @return 成功、失败、超时或已停在等待回复
     */
    ActivitySignal agent(WorkflowRun run, WorkflowScope scope, WorkflowNode node, WorkflowNodeRun row,
                         ObjectNode ctx, long operatorId, long nodeLimitMs) {
        Long agentId = WorkflowNodeConfig.longValue(node.getConfig(), "agentId");
        if (agentId == null) {
            return ActivitySignal.failure("Agent 节点未绑定 Agent");
        }
        JsonNode mapping = WorkflowNodeConfig.objectValue(node.getConfig(), "inputMapping");
        String message = WorkflowNodeInputs.message(ctx, mapping);
        ObjectNode mapped = WorkflowNodeInputs.mapped(ctx, mapping);
        row.setInputJson(mapped.isEmpty()
                ? json.createObjectNode().put("text", message).toString()
                : mapped.toString());
        long userId = run.getTriggeredBy() == null ? operatorId : run.getTriggeredBy();
        /*
         * 询问节点要能带可点选项，因此走带选项的执行口；其它节点保持原调用，
         * 既不装选项工具，也不多一次出站。
         */
        boolean awaitReply = WorkflowNodeConfig.trueValue(node.getConfig(), "awaitReply");
        /*
         * 本次运行的答复是从上一轮沿用来的、而且正是这一步问过的：
         * 用户上一轮已经答过，这里不再出站问第二遍，直接用沿用答复作为这一步的产出，
         * 后面的条件边与入参映射照常读到 {@code input.reply}。
         *
         * <p>两种编码都认：子图里的询问节点在运行行上带范围前缀，画布上的原编码也要能对上。
         */
        if (awaitReply && (WorkflowCarriedAnswer.carriedFor(ctx, scope.outputCode(node))
                || WorkflowCarriedAnswer.carriedFor(ctx, row.getNodeCode()))) {
            return carriedReply(node, row, WorkflowCarriedAnswer.carriedText(ctx));
        }
        WorkflowAgentInvoker.Reply reply = awaitReply
                ? agentInvoker.invokeForReply(agentId, message, userId, run.getId(), node.getCode())
                : new WorkflowAgentInvoker.Reply(
                        agentInvoker.invoke(agentId, message, userId, run.getId(), node.getCode()), "");
        String text = reply == null ? null : reply.text();
        if (text == null || text.isBlank()) {
            return ActivitySignal.failure("Agent「" + scope.displayName(node) + "」没有返回文本");
        }
        /*
         * 出站回来立刻核对耗时，放在产出落库前。超时不再进成功或等待回复。
         */
        if (clockKeeper.nodeTimedOut(row, nodeLimitMs)) {
            return ActivitySignal.timeout();
        }
        ObjectNode raw = json.createObjectNode();
        raw.put("text", text);
        ObjectNode shaped = WorkflowNodeInputs.shapeOutput(raw,
                WorkflowNodeConfig.objectValue(node.getConfig(), "outputMapping"));
        row.setOutputJson(shaped.toString());
        /*
         * awaitReply 只在「本次还没有回复」时停：沿用来的答复已经写进 {@code input.reply}，
         * 这里自然算作已回复，同一个问题不会再问第二遍。
         */
        if (awaitReply && !replyProvided(ctx)) {
            enterReplyWait(run, node, row, shaped, reply.choiceJson(), operatorId);
            return ActivitySignal.paused();
        }
        return ActivitySignal.success();
    }

    /**
     * 工具节点：绑定、入参映射、出站和空结果。MCP 细节仍在 {@link WorkflowToolInvoker}。
     *
     * @param scope       作用域
     * @param node        节点定义
     * @param row         已写成 RUNNING 的运行行
     * @param ctx         本轮上下文
     * @param nodeLimitMs 本作用域的单节点上限；0 表示不限
     * @return 成功、失败或超时
     */
    ActivitySignal tool(WorkflowScope scope, WorkflowNode node, WorkflowNodeRun row,
                        ObjectNode ctx, long nodeLimitMs) {
        Long toolId = WorkflowNodeConfig.longValue(node.getConfig(), "toolId");
        if (toolId == null) {
            return ActivitySignal.failure("工具节点未绑定工具项");
        }
        ObjectNode args = WorkflowNodeInputs.mapped(ctx,
                WorkflowNodeConfig.objectValue(node.getConfig(), "inputMapping"));
        row.setInputJson(args.toString());
        String text = toolInvoker.invoke(toolId, args);
        if (text == null || text.isBlank()) {
            return ActivitySignal.failure("工具「" + scope.displayName(node) + "」没有返回内容");
        }
        if (clockKeeper.nodeTimedOut(row, nodeLimitMs)) {
            return ActivitySignal.timeout();
        }
        ObjectNode raw = json.createObjectNode();
        raw.put("text", text);
        ObjectNode shaped = WorkflowNodeInputs.shapeOutput(raw,
                WorkflowNodeConfig.objectValue(node.getConfig(), "outputMapping"));
        row.setOutputJson(shaped.toString());
        return ActivitySignal.success();
    }

    /**
     * 人工节点：节点改成等待人工、发布、写入待办，再把 run 挂起。
     *
     * <p>顺序是「先落节点、再发布、再写待办、最后迁 run」。调换后卡片和待办会对不上。
     *
     * @param run        当前 run
     * @param scope      作用域（待办上的原始编码）
     * @param node       节点定义
     * @param row        已写成 RUNNING 的运行行
     * @param ctx        本轮上下文，表单只带 input
     * @param operatorId 操作人
     * @return 已停住
     */
    ActivitySignal human(WorkflowRun run, WorkflowScope scope, WorkflowNode node, WorkflowNodeRun row,
                         ObjectNode ctx, long operatorId) {
        WorkflowNodeRunStatus from = WorkflowNodeRunStatus.parse(row.getStatus());
        row.setStatus(WorkflowStateMachine.requireNode(from, WorkflowNodeRunStatus.WAITING_HUMAN).name());
        nodeRuns.update(row);
        publisher.node(node, row);

        HumanTimeoutPolicy policy = HumanTimeoutPolicy.parse(
                WorkflowNodeConfig.textValue(node.getConfig(), "timeoutPolicy"));
        if (policy == null) {
            // 校验器已拦；手改库绕过时按最安全的自动拒绝兜底
            policy = HumanTimeoutPolicy.AUTO_REJECT;
        }
        long timeoutMs = WorkflowNodeConfig.longValue(node.getConfig(), "timeoutMs") == null
                ? properties.getHumanDefaultTimeoutMs()
                : Math.max(WorkflowNodeConfig.longValue(node.getConfig(), "timeoutMs"), 0L);
        LocalDateTime expire = timeoutMs <= 0 ? null : LocalDateTime.now().plusNanos(timeoutMs * 1_000_000L);

        WorkflowHumanTask task = new WorkflowHumanTask();
        task.setTenantId(run.getTenantId());
        task.setRunId(run.getId());
        task.setNodeRunId(row.getId());
        // 独立待办页展示原始编码，不暴露子图作用域前缀
        task.setNodeCode(scope.outputCode(node));
        task.setStatus("OPEN");
        task.setAssigneeRule(WorkflowAssigneeRule.normalize(
                WorkflowNodeConfig.textValue(node.getConfig(), "assigneeRule")));
        task.setTimeoutPolicy(policy.name());
        ObjectNode form = json.createObjectNode();
        form.set("input", ctx.get("input"));
        task.setFormJson(form.toString());
        task.setExpireTime(expire);
        task.setCreatedBy(operatorId);
        humanTasks.insert(task);

        runs.transition(run, WorkflowRunStatus.RUNNING, WorkflowRunStatus.PAUSED_HUMAN,
                null, null, operatorId);
        return ActivitySignal.paused();
    }

    /**
     * 询问节点直接以沿用答复收口：不建等待、不入人工待办、也不出站。
     *
     * <p>产出仍按该节点的 {@code outputMapping} 收口，与出站回来的那一步形状一致，
     * 后续节点的映射不会因为这一步没出站而取不到文本；正文开头写明这是沿用的确认，
     * 卡片上看得出来这一步没有重新问用户。同时把答复记到节点的 {@code reply_text}，
     * 刷新回放与点选续跑读到的是同一句。
     *
     * @param node  节点定义（取 outputMapping）
     * @param row   已写成 RUNNING 的运行行
     * @param reply 上一轮已确认的答复（非空）
     * @return 成功信号
     */
    private ActivitySignal carriedReply(WorkflowNode node, WorkflowNodeRun row, String reply) {
        ObjectNode raw = json.createObjectNode();
        raw.put("text", "沿用上一轮已确认：" + reply);
        row.setOutputJson(WorkflowNodeInputs.shapeOutput(raw,
                WorkflowNodeConfig.objectValue(node.getConfig(), "outputMapping")).toString());
        // 回复的持久真源是 reply_text：回放要把「我答了什么」挂回这一步
        nodeRuns.markReply(row.getRunId(), row.getNodeCode(), reply);
        return ActivitySignal.success();
    }

    /**
     * 是否已经从输入里拿到用户回复。只认 {@code input.reply}。
     *
     * @param ctx 本轮求值上下文
     * @return true 表示本次调度是在用户回复之后继续
     */
    private static boolean replyProvided(ObjectNode ctx) {
        JsonNode input = ctx == null ? null : ctx.get("input");
        JsonNode reply = input == null ? null : input.get("reply");
        return reply != null && reply.isTextual() && !reply.asText().isBlank();
    }

    /**
     * 进入等待用户回复。先落节点产出，再迁 run，确认仍是等待后才发布卡片。
     *
     * <p>卡片若先于 run 挂起出现，用户点选项时库里还是 RUNNING，回复会被当成新问题。
     */
    private void enterReplyWait(WorkflowRun run, WorkflowNode node, WorkflowNodeRun row,
                                ObjectNode produced, String choiceJson, long operatorId) {
        WorkflowNodeRunStatus from = WorkflowNodeRunStatus.parse(row.getStatus());
        row.setStatus(WorkflowStateMachine.requireNode(from, WorkflowNodeRunStatus.WAITING_REPLY).name());
        String question = WorkflowNodeInputs.text(produced == null ? null : produced.get("text"));
        ObjectNode kept = produced == null ? json.createObjectNode() : produced.deepCopy();
        if (!question.isBlank()) {
            kept.put("question", question.trim());
        }
        JsonNode choice = context.parse(choiceJson);
        if (choice != null && choice.isObject()) {
            kept.set("choice", choice);
        }
        row.setOutputJson(kept.toString());
        row.setEndTime(null);
        nodeRuns.update(row);
        runs.transition(run, WorkflowRunStatus.RUNNING, WorkflowRunStatus.WAITING_REPLY,
                "等待用户回复", null, operatorId);
        if (!WorkflowRunStatus.WAITING_REPLY.name().equals(run.getStatus())) {
            return;
        }
        publisher.node(node, row);
    }

    /**
     * run 状态的条件迁移。实现留在引擎，取消优先级只有一份。
     */
    @FunctionalInterface
    public interface RunTransition {

        /**
         * @param run          已落库的 run
         * @param from         期望的当前状态
         * @param to           目标状态
         * @param errorSummary 失败或等待摘要，可空
         * @param outputJson   终态输出，可空
         * @param operatorId   操作人
         */
        void transition(WorkflowRun run, WorkflowRunStatus from, WorkflowRunStatus to,
                        String errorSummary, String outputJson, long operatorId);
    }

    /**
     * 活动节点的计算结果。停住表示等待回复或人工待办已经按原顺序落完。
     *
     * @param kind    成功、失败、超时或停住
     * @param failure 失败文案；其它种类为 null
     */
    public record ActivitySignal(Kind kind, String failure) {

        /**
         * 节点算出的去向。
         */
        public enum Kind {
            /** 入参和产出已写在运行行上，引擎走成功收口 */
            SUCCESS,
            /** 失败文案交给引擎走错误边或结束运行 */
            FAILURE,
            /** 单节点超时，引擎按超时收口，不走错误边 */
            TIMEOUT,
            /** 已停住，引擎不再改这一行 */
            PAUSED
        }

        /**
         * @return 成功
         */
        public static ActivitySignal success() {
            return new ActivitySignal(Kind.SUCCESS, null);
        }

        /**
         * @param failure 失败文案
         * @return 失败
         */
        public static ActivitySignal failure(String failure) {
            return new ActivitySignal(Kind.FAILURE, failure);
        }

        /**
         * @return 单节点超时
         */
        public static ActivitySignal timeout() {
            return new ActivitySignal(Kind.TIMEOUT, null);
        }

        /**
         * @return 已停住
         */
        public static ActivitySignal paused() {
            return new ActivitySignal(Kind.PAUSED, null);
        }
    }
}
