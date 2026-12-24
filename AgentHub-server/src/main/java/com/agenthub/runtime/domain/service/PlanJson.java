package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanJoin;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRoundPlan;
import com.agenthub.runtime.domain.model.PlanStep;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepState;
import com.agenthub.runtime.domain.model.StepView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * 计划与步骤事件正文的序列化/反序列化。所属域：runtime，纯逻辑。
 *
 * <p>为什么单独成类：同一份 JSON 要同时喂三个消费者——
 * SSE 出站帧、agent_run_event.content_text 落库、以及刷新后前端回放。
 * 三者字段必须完全一致，散落各处手拼字符串迟早会漂移，故在此集中一处。
 *
 * <p>形状（字段名即前端契约，改名属协议变更）：
 * <pre>
 * plan: {"planId":"...","state":"PENDING","steps":[{"seq":1,"title":"...","detail":"..."}]}
 * step: {"seq":1,"title":"...","state":"DONE","text":"该步结果"}
 * </pre>
 * 业务方案本轮计划在同一 plan 根上追加 version / members / gates / join / cursor / dependencyDispatch；
 * 单 Agent 计划没有这些字段，旧 JSON 解析后仍只得到三列，行为不变。
 * 状态更新类 plan 事件不带 steps（前端沿用已有步骤），与 {@link PlanView#stateOnly} 一致。
 */
public final class PlanJson {

    private static final ObjectMapper JSON = new ObjectMapper();

    private PlanJson() {
    }

    /**
     * @param plan 计划快照
     * @return JSON 串；序列化失败时返回最小可用结构，不抛异常打断运行
     */
    public static String planPayload(PlanView plan) {
        return planNode(plan).toString();
    }

    /**
     * 计划事件正文的唯一构造出口：落库与 SSE 出站都调用这里，字段不会再各自漂移。
     *
     * @param plan 计划快照
     * @return 可继续编辑的 JSON 树（SSE 出站还会补 summary / line 等展示字段）
     */
    public static ObjectNode planNode(PlanView plan) {
        return planNode(plan, null);
    }

    /**
     * 计划事件正文的共用构造：与 {@link #planPayload(PlanView)} 同字段，只多一次文本映射。
     *
     * <p>为什么带 {@code textMapper}：SSE 出站在共用字段之外还要脱敏，落库则先保留原文
     * 再由写入层统一处理。字段集合由本方法唯一决定，避免「出站少写 dependencyDispatch /
     * dependsOn」这类漂移；文本映射只改字面值，不增删字段。
     *
     * @param plan       计划快照
     * @param textMapper 标题 / 说明 / 子任务的文本映射；null 表示原样
     * @return 计划 JSON 树
     */
    public static ObjectNode planNode(PlanView plan, UnaryOperator<String> textMapper) {
        UnaryOperator<String> text = textMapper == null ? UnaryOperator.identity() : textMapper;
        ObjectNode root = JSON.createObjectNode();
        if (plan == null) {
            root.put("planId", "");
            root.put("state", PlanState.FAILED.name());
            root.set("steps", JSON.createArrayNode());
            return root;
        }
        root.put("planId", plan.planId() == null ? "" : plan.planId());
        root.put("state", plan.state() == null ? PlanState.FAILED.name() : plan.state().name());
        ArrayNode steps = JSON.createArrayNode();
        for (PlanStep step : plan.steps()) {
            ObjectNode one = JSON.createObjectNode();
            one.put("seq", step.seq());
            one.put("title", text.apply(step.title()));
            one.put("detail", text.apply(step.detail()));
            steps.add(one);
        }
        root.set("steps", steps);
        // 方案级本轮计划：字段只在有值时写，旧单 Agent 计划 JSON 形状保持不变
        if (plan.maPlan() != null) {
            writeRoundPlan(root, plan.maPlan(), text);
        }
        // 动态补人展示：重排后的路线与本次补上的成员；没有补人时不写，旧形状不变
        if (!plan.replannedRoute().isEmpty()) {
            ArrayNode route = JSON.createArrayNode();
            for (MaPlanMember member : plan.replannedRoute()) {
                route.add(memberNode(member, text));
            }
            root.set("replannedRoute", route);
        }
        if (!plan.addedKeys().isEmpty()) {
            ArrayNode added = JSON.createArrayNode();
            for (String key : plan.addedKeys()) {
                if (key != null && !key.isBlank()) {
                    added.add(key.trim());
                }
            }
            if (!added.isEmpty()) {
                root.set("addedKeys", added);
            }
        }
        return root;
    }

    /**
     * @param step 单步快照
     * @return JSON 串
     */
    public static String stepPayload(StepView step) {
        return stepNode(step).toString();
    }

    /**
     * 步骤事件正文的唯一构造出口：落库与 SSE 出站共用，保证 dependsOn 等字段一致。
     *
     * @param step 单步快照
     * @return 可继续编辑的 JSON 树（SSE 出站还会补 line）
     */
    public static ObjectNode stepNode(StepView step) {
        return stepNode(step, null);
    }

    /**
     * 步骤事件正文的共用构造：与 {@link #stepPayload(StepView)} 同字段，只多一次文本映射。
     *
     * @param step       单步快照
     * @param textMapper 标题 / 结果文本的映射；null 表示原样
     * @return 步骤 JSON 树
     */
    public static ObjectNode stepNode(StepView step, UnaryOperator<String> textMapper) {
        UnaryOperator<String> text = textMapper == null ? UnaryOperator.identity() : textMapper;
        ObjectNode root = JSON.createObjectNode();
        if (step == null) {
            return root;
        }
        root.put("seq", step.seq());
        root.put("title", text.apply(step.title()));
        root.put("state", step.state() == null ? StepState.FAILED.name() : step.state().name());
        root.put("text", text.apply(step.text()));
        // 方案级坐标：缺省不写，单 Agent 计划的事件形状保持不变
        if (step.planId() != null) {
            root.put("planId", step.planId());
        }
        if (step.memberKey() != null) {
            root.put("memberKey", step.memberKey());
        }
        if (step.round() != null) {
            root.put("round", step.round());
        }
        if (step.dispatchId() != null) {
            root.put("dispatchId", step.dispatchId());
        }
        // 依赖只为本轮计划的并行展示服务；单 Agent 计划不写，旧事件形状不变
        if (step.dependsOn() != null && !step.dependsOn().isEmpty()) {
            ArrayNode deps = JSON.createArrayNode();
            for (String dep : step.dependsOn()) {
                if (dep != null && !dep.isBlank()) {
                    deps.add(dep.trim());
                }
            }
            if (!deps.isEmpty()) {
                root.set("dependsOn", deps);
            }
        }
        return root;
    }

    /**
     * 回读计划事件正文。前端回放走同一份 JSON，这里供后端与单测校验形状一致。
     *
     * @param raw content_text
     * @return 计划视图；解析失败或非计划 JSON 时为空
     */
    public static Optional<PlanView> parsePlan(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = JSON.readTree(raw);
            if (root == null || !root.isObject()) {
                return Optional.empty();
            }
            String planId = root.path("planId").asText("");
            PlanState state = stateOf(root.path("state").asText(""));
            List<PlanStep> steps = new ArrayList<>();
            JsonNode array = root.path("steps");
            if (array.isArray()) {
                for (JsonNode one : array) {
                    steps.add(new PlanStep(one.path("seq").asInt(steps.size() + 1),
                            one.path("title").asText(""), one.path("detail").asText("")));
                }
            }
            MaRoundPlan maPlan = readRoundPlan(root, planId);
            // 动态补人展示字段：旧事件没有这两个键，读回空表，形状与改前一致
            List<MaPlanMember> replannedRoute = readMembers(root.path("replannedRoute"));
            List<String> addedKeys = readStringList(root.path("addedKeys"));
            return Optional.of(new PlanView(planId, state, steps, maPlan, replannedRoute, addedKeys));
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private static PlanState stateOf(String raw) {
        for (PlanState state : PlanState.values()) {
            if (state.name().equals(raw)) {
                return state;
            }
        }
        // 状态缺失按「执行失败」处理：伪装成已完成会让界面显示错误结论
        return PlanState.FAILED;
    }

    /**
     * 把方案级本轮计划写到 plan 根上。字段名与前端 TrialPlanView 一一对应。
     *
     * @param root     plan 根
     * @param maPlan   本轮计划
     * @param text     文本映射（SSE 脱敏）；只改字面值，不增删字段
     */
    private static void writeRoundPlan(ObjectNode root, MaRoundPlan maPlan, UnaryOperator<String> text) {
        root.put("version", maPlan.version());
        ArrayNode members = JSON.createArrayNode();
        for (MaPlanMember member : maPlan.members()) {
            members.add(memberNode(member, text));
        }
        root.set("members", members);
        ArrayNode gates = JSON.createArrayNode();
        for (MaPlanGate gate : maPlan.gates()) {
            ObjectNode one = JSON.createObjectNode();
            one.put("gateKey", gate.gateKey());
            one.put("reworkToKey", gate.reworkToKey());
            one.put("maxRounds", gate.maxRounds());
            one.put("onExhaust", gate.onExhaust());
            gates.add(one);
        }
        root.set("gates", gates);
        ObjectNode join = JSON.createObjectNode();
        join.put("policy", maPlan.join().policy());
        join.put("timeoutPolicy", maPlan.join().timeoutPolicy());
        join.put("partialPolicy", maPlan.join().partialPolicy());
        root.set("join", join);
        // 新计划标记按依赖派工；旧计划 / 旧事件不写，回放仍按当时的单列记录展示
        if (maPlan.dependencyDispatch()) {
            root.put("dependencyDispatch", true);
        }
        MaPlanCursor cursor = maPlan.cursor();
        ObjectNode cursorNode = JSON.createObjectNode();
        cursorNode.put("stepIndex", cursor.stepIndex());
        cursorNode.put("currentKey", cursor.currentKey());
        cursorNode.put("round", cursor.round());
        cursorNode.put("state", cursor.state());
        root.set("cursor", cursorNode);
    }

    /**
     * 从 plan 根解析方案级本轮计划；没有 version / members / cursor 时返回 null。
     *
     * @param root    plan 根
     * @param planId  计划 id
     * @return 本轮计划；旧单 Agent JSON 返回 null
     */
    private static MaRoundPlan readRoundPlan(JsonNode root, String planId) {
        boolean hasRoundShape = root.has("version") || root.has("members") || root.has("cursor");
        if (!hasRoundShape) {
            return null;
        }
        int version = root.path("version").asInt(1);
        List<MaPlanMember> members = readMembers(root.path("members"));
        List<MaPlanGate> gates = new ArrayList<>();
        JsonNode gateArray = root.path("gates");
        if (gateArray.isArray()) {
            for (JsonNode one : gateArray) {
                gates.add(new MaPlanGate(one.path("gateKey").asText(""),
                        one.path("reworkToKey").asText(""), one.path("maxRounds").asInt(1),
                        one.path("onExhaust").asText(MaPlanGate.ON_EXHAUST_ACCEPT_CURRENT)));
            }
        }
        JsonNode joinNode = root.path("join");
        MaPlanJoin join = joinNode.isObject()
                ? new MaPlanJoin(joinNode.path("policy").asText(MaPlanJoin.WAIT_ALL),
                        joinNode.path("timeoutPolicy").asText(MaPlanJoin.TIMEOUT_DEGRADE),
                        joinNode.path("partialPolicy").asText(MaPlanJoin.PARTIAL_SUCCESS))
                : MaPlanJoin.DEFAULT;
        JsonNode cursorNode = root.path("cursor");
        MaPlanCursor cursor = cursorNode.isObject()
                ? new MaPlanCursor(cursorNode.path("stepIndex").asInt(1),
                        cursorNode.path("currentKey").asText(""), cursorNode.path("round").asInt(1),
                        cursorNode.path("state").asText(MaPlanCursor.STATE_EXECUTING))
                : null;
        boolean dependencyDispatch = root.path("dependencyDispatch").asBoolean(false);
        return new MaRoundPlan(planId, version, members, gates, join, cursor, dependencyDispatch);
    }

    /**
     * 把一位计划成员写到 JSON 节点。members / replannedRoute 共用这一份字段口径，
     * 避免路线里的成员少了 task / dependsOn 让前端进度条与名单对不上。
     *
     * @param member 成员
     * @param text   文本映射（SSE 脱敏）；只改字面值，不增删字段
     * @return 成员节点
     */
    private static ObjectNode memberNode(MaPlanMember member, UnaryOperator<String> text) {
        ObjectNode one = JSON.createObjectNode();
        one.put("key", member.key());
        one.put("title", text.apply(member.title()));
        one.put("role", member.role());
        if (member.task() != null && !member.task().isBlank()) {
            one.put("task", text.apply(member.task()));
        }
        // 屏障标记只在新计划出现：前端开场交接据此只点名真正会先上场的那一位
        if (member.barrier()) {
            one.put("barrier", true);
        }
        /*
         * 同一份已锁定计划的每一帧都要带上 dependsOn：有前置就写锁定名单，
         * 本来没有依赖就写空列表。省略字段会被当成「这帧缺依赖」，
         * 续跑 / 停等恢复重放时前端只能靠上一版成员去补。
         */
        ArrayNode deps = JSON.createArrayNode();
        if (member.dependsOn() != null) {
            for (String dep : member.dependsOn()) {
                if (dep != null && !dep.isBlank()) {
                    deps.add(dep.trim());
                }
            }
        }
        one.set("dependsOn", deps);
        return one;
    }

    /**
     * 读成员数组；members 与 replannedRoute 共用同一份解析，缺失时返回空列表。
     *
     * @param node 成员数组节点
     * @return 成员列表；非数组按空处理
     */
    private static List<MaPlanMember> readMembers(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<MaPlanMember> members = new ArrayList<>();
        for (JsonNode one : node) {
            members.add(new MaPlanMember(one.path("key").asText(""),
                    one.path("title").asText(""), one.path("role").asText(MaPlanMember.ROLE_WORK),
                    one.path("task").asText(""), readStringList(one.path("dependsOn")),
                    one.path("barrier").asBoolean(false)));
        }
        return members;
    }

    /**
     * 读字符串数组；缺失 / 非数组时返回空列表，不抛异常打断回放。
     *
     * @param node JSON 节点
     * @return 去空白后的字符串列表
     */
    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText("").isBlank()) {
                values.add(item.asText("").trim());
            }
        }
        return List.copyOf(values);
    }
}
