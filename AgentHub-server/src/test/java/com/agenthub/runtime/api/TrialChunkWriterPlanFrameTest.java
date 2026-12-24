package com.agenthub.runtime.api;

import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.model.MaPlanJoin;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRoundPlan;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanStep;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepState;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.service.PlanJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSE 计划 / 步骤帧与落库 JSON 的字段一致性。所属域：runtime（出站层）。
 *
 * <p>排查结论：直播帧曾只写成员 key/title/role 与 cursor，漏掉根上的
 * {@code dependencyDispatch}、成员的 {@code task / dependsOn / barrier} 与 STEP 的
 * {@code dependsOn}，前端把缺省当 false / 空，只能退回单线并拼错交接。
 * 本测试不看「帧能写出来」，而是断言前端投影真正读取的字段都在，且与
 * {@link PlanJson} 落库出口同源。
 */
class TrialChunkWriterPlanFrameTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PLAN_ID = "ma-8-0-root-830";

    @Test
    void planFrameCarriesDependencyDispatchMembersAndBarrier() throws Exception {
        PlanView view = roundPlanView();
        JsonNode data = firstFrame(write(view), "plan");

        // 根标记必须显式为 true：缺省会被前端当成旧计划，直接退回单线
        assertTrue(data.path("dependencyDispatch").asBoolean(false), "plan 帧必须写出 dependencyDispatch=true");
        JsonNode members = data.path("members");
        assertEquals(4, members.size());

        // 两个 DAG 根：文稿起草（屏障）与玩法设计
        JsonNode draft = memberOf(members, "draft");
        assertTrue(draft.path("barrier").asBoolean(false), "屏障标记要随帧出站");
        assertEquals("写活动宣传文案", draft.path("task").asText());
        assertTrue(draft.path("dependsOn").isArray(), "无依赖成员也要写出 dependsOn");
        assertEquals(0, draft.path("dependsOn").size(), "无依赖成员保持空列表，不能补成别的依赖");

        // 后续成员必须带直接前置，否则开场会把所有人当根节点、线路拆不出来
        JsonNode design = memberOf(members, "game_design");
        assertEquals("设计井字棋玩法", design.path("task").asText());
        JsonNode implement = memberOf(members, "game_implement");
        assertEquals(1, implement.path("dependsOn").size());
        assertEquals("game_design", implement.path("dependsOn").get(0).asText());
        JsonNode check = memberOf(members, "game_check");
        assertEquals("game_implement", check.path("dependsOn").get(0).asText());

        // 与落库出口同一个字段集合：PlanJson 写出的根 / 成员字段，SSE 一个都不能少
        assertSameFields(PlanJson.planNode(view), data);
        // summary 是 SSE 额外展示字段，必须在；不能为了加它反而删共用字段
        assertTrue(data.has("summary"), "SSE 仍需保留 summary");
    }

    @Test
    void stepFrameCarriesDependsOnAndKeepsLine() throws Exception {
        StepView step = new StepView(4, "游戏实现", StepState.RUNNING, "",
                PLAN_ID, "game_implement", 1, PLAN_ID + "#4@1", List.of("game_design"));
        JsonNode data = firstFrame(write(step), "step");

        assertEquals(1, data.path("dependsOn").size(), "STEP 帧也要带直接前置");
        assertEquals("game_design", data.path("dependsOn").get(0).asText());
        assertEquals("game_implement", data.path("memberKey").asText());
        assertEquals(PLAN_ID + "#4@1", data.path("dispatchId").asText());
        // SSE 额外字段不能因为共用出口被冲掉
        assertTrue(data.path("line").asText().contains("游戏实现"), "line 仍要出站");

        assertSameFields(PlanJson.stepNode(step), data);
    }

    /**
     * 构造一份真两路计划：两个 DAG 根，后面各带一位；实现后有闸门检查。
     *
     * @return 计划视图
     */
    private static PlanView roundPlanView() {
        MaRoundPlan plan = new MaRoundPlan(PLAN_ID, 1,
                List.of(new MaPlanMember("draft", "文稿起草", MaPlanMember.ROLE_WORK,
                                "写活动宣传文案", List.of(), true),
                        new MaPlanMember("game_design", "玩法设计", MaPlanMember.ROLE_WORK,
                                "设计井字棋玩法", List.of()),
                        new MaPlanMember("game_implement", "游戏实现", MaPlanMember.ROLE_WORK,
                                "实现井字棋", List.of("game_design")),
                        new MaPlanMember("game_check", "游戏体验检查", MaPlanMember.ROLE_GATE,
                                "检查体验", List.of("game_implement"))),
                List.of(new MaPlanGate("game_check", "game_implement", 2,
                        MaPlanGate.ON_EXHAUST_ACCEPT_CURRENT)),
                MaPlanJoin.DEFAULT,
                new MaPlanCursor(2, "game_design", 1, MaPlanCursor.STATE_EXECUTING), true);
        return new PlanView(PLAN_ID, PlanState.EXECUTING,
                List.of(new PlanStep(1, "文稿起草", "角色：执行 · 写活动宣传文案"),
                        new PlanStep(2, "玩法设计", "角色：执行 · 设计井字棋玩法")), plan);
    }

    /**
     * @param members 成员数组
     * @param key     成员 key
     * @return 命中成员；不存在时返回空对象，让断言直接失败而不是 NPE
     */
    private static JsonNode memberOf(JsonNode members, String key) {
        for (JsonNode member : members) {
            if (key.equals(member.path("key").asText())) {
                return member;
            }
        }
        return JSON.createObjectNode();
    }

    /**
     * 递归校验 shared 里的每个字段都在 actual 中存在（值不比较，只守字段契约）。
     *
     * @param shared 共用出口写出的 JSON 树
     * @param actual SSE 帧解析结果
     */
    private static void assertSameFields(JsonNode shared, JsonNode actual) {
        for (Iterator<String> names = shared.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            assertTrue(actual.has(name), "SSE 帧缺少 PlanJson 字段：" + name);
            JsonNode left = shared.get(name);
            JsonNode right = actual.get(name);
            if (left.isArray()) {
                for (int i = 0; i < left.size(); i++) {
                    assertSameFields(left.get(i), right.get(i));
                }
            } else if (left.isObject()) {
                assertSameFields(left, right);
            }
        }
    }

    /** 写出计划帧的 SSE 全文。 */
    private static String write(PlanView plan) {
        return writeFrame(writer -> writer.plan(plan));
    }

    /** 写出步骤帧的 SSE 全文。 */
    private static String write(StepView step) {
        return writeFrame(writer -> writer.step(step));
    }

    /**
     * @param emit 往 writer 里推一帧
     * @return SSE 全文
     */
    private static String writeFrame(java.util.function.Consumer<TrialChunkWriter> emit) {
        StringWriter out = new StringWriter();
        PrintWriter writer = new PrintWriter(out);
        TrialChunkWriter chunkWriter = new TrialChunkWriter(fakeResponse(writer), JSON);
        emit.accept(chunkWriter);
        writer.flush();
        return out.toString();
    }

    /**
     * 只实现 SSE 真正会调的两个方法，避免引整套 Servlet 容器。
     *
     * @param writer 承接正文的 PrintWriter
     * @return 假响应
     */
    private static HttpServletResponse fakeResponse(PrintWriter writer) {
        return (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWriter" -> writer;
                    case "isCommitted" -> false;
                    case "toString" -> "fake-sse-response";
                    default -> null;
                });
    }

    /**
     * 抽出指定事件名的首帧 data。
     *
     * @param sse   假响应里的全文
     * @param event 事件名
     * @return 解析后的 JSON；没有该帧时失败
     */
    private static JsonNode firstFrame(String sse, String event) throws Exception {
        List<JsonNode> frames = new ArrayList<>();
        for (String block : sse.split("\n\n")) {
            String frameEvent = "";
            String data = "";
            for (String line : block.split("\n")) {
                if (line.startsWith("event: ")) {
                    frameEvent = line.substring("event: ".length()).trim();
                } else if (line.startsWith("data: ")) {
                    data = line.substring("data: ".length());
                }
            }
            if (event.equals(frameEvent) && !data.isEmpty()) {
                frames.add(JSON.readTree(data));
            }
        }
        assertFalse(frames.isEmpty(), "没有写出 " + event + " 帧");
        return frames.get(0);
    }
}
