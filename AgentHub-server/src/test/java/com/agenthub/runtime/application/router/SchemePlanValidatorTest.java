package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.MaPlanMember;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案主计划校验的窄测。所属域：runtime（方案主规划）。
 *
 * <p>合法计划按依赖返回，非法计划给出可回传模型的原因。
 * 方案已配置的检查若被漏掉或排在交付之前，第一次计划由平台补上 / 挪到交付之后，不再为此整份重写。
 * 不发明候选之外的人，不删模型已经排出的步骤。
 */
class SchemePlanValidatorTest {

    private final SchemePlanValidator validator = new SchemePlanValidator();

    /**
     * 合法 DAG：询问 → 实现（依赖询问）→ 检查（依赖实现），检查为显式闸门。
     */
    @Test
    void acceptsDagAndReturnsGateReworkTarget() {
        List<Candidate> candidates = List.of(
                candidate("ask", 10, "询问实现语言", "只负责询问"),
                candidate("impl", 20, "游戏实现", "写完整可运行程序"),
                gated("check", 30, "质量守门人", "验收交付"));

        SchemePlanValidator.PlanResult result = validator.validate("""
                {"members":[
                  {"key":"ask","task":"先确认实现语言"},
                  {"key":"impl","task":"按选定语言实现游戏","dependsOn":["ask"]},
                  {"key":"check","task":"验收可玩性","dependsOn":["impl"]}
                ]}
                """, candidates, 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals(List.of("ask", "impl", "check"),
                result.members().stream().map(MaPlanMember::key).toList());
        assertEquals(List.of("ask"), result.members().get(1).dependsOn());
        assertEquals(MaPlanMember.ROLE_GATE, result.members().get(2).role());
        assertEquals(Map.of("check", "impl"), result.gateReworkTargets());
    }

    /**
     * 两条互不依赖的线：文案审核只等文稿起草，不能因为数组里游戏实现排在它前面，
     * 就把回修对象错认成游戏实现。
     */
    @Test
    void gateReworkTargetFollowsDependencyNotArrayNeighbor() {
        List<Candidate> candidates = List.of(
                candidate("draft", 10, "文稿起草", "写活动宣传文案"),
                candidate("impl", 20, "游戏实现", "写完整可运行程序"),
                gated("check", 30, "质量守门人", "验收游戏交付"),
                gated("copy_review", 40, "文案审核", "审核宣传文案"));

        SchemePlanValidator.PlanResult result = validator.validate("""
                {"members":[
                  {"key":"draft","task":"写宣传文案"},
                  {"key":"impl","task":"实现游戏"},
                  {"key":"check","task":"验收游戏","dependsOn":["impl"]},
                  {"key":"copy_review","task":"审核文案","dependsOn":["draft"]}
                ]}
                """, candidates, 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals(Map.of("check", "impl", "copy_review", "draft"), result.gateReworkTargets(),
                "闸门打回对象必须是它依赖的交付者，不能是数组里排在前面的另一路");
    }

    /**
     * 候选之外的 key 必须被拒绝，不能把平台外的人拉进计划。
     */
    @Test
    void rejectsMemberOutsideCandidates() {
        SchemePlanValidator.PlanResult result = validator.validate(
                "{\"members\":[{\"key\":\"ghost\",\"task\":\"平台外任务\"}]}",
                List.of(candidate("impl", 10, "游戏实现", "写代码")), 5);

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("不在本轮启用候选内")), result.errors().toString());
        assertTrue(result.members().isEmpty());
    }

    /**
     * 依赖只能指向更早出现的成员；指向后面或自己都按成环拒绝。
     */
    @Test
    void rejectsForwardOrSelfDependency() {
        List<Candidate> candidates = List.of(
                candidate("a", 10, "甲", "做甲"),
                candidate("b", 20, "乙", "做乙"));

        SchemePlanValidator.PlanResult forward = validator.validate("""
                {"members":[
                  {"key":"a","task":"做甲","dependsOn":["b"]},
                  {"key":"b","task":"做乙"}
                ]}
                """, candidates, 5);
        SchemePlanValidator.PlanResult self = validator.validate("""
                {"members":[{"key":"a","task":"做甲","dependsOn":["a"]}]}
                """, candidates, 5);

        assertFalse(forward.ok());
        assertTrue(forward.errors().stream().anyMatch(e -> e.contains("更早出现")), forward.errors().toString());
        assertFalse(self.ok());
        assertTrue(self.errors().stream().anyMatch(e -> e.contains("不能指向自己") || e.contains("更早出现")),
                self.errors().toString());
    }

    /**
     * 依赖指向计划外成员时明确失败，不能静默丢掉这条依赖。
     */
    @Test
    void rejectsDependencyOutsidePlan() {
        SchemePlanValidator.PlanResult result = validator.validate(
                "{\"members\":[{\"key\":\"a\",\"task\":\"做甲\",\"dependsOn\":[\"b\"]}]}",
                List.of(candidate("a", 10, "甲", "做甲"), candidate("b", 20, "乙", "做乙")), 5);

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("不在计划内")), result.errors().toString());
    }

    /**
     * 超过平台人数上限直接失败，让模型自己减人；代码不得静默丢弃中间成员。
     */
    @Test
    void rejectsPlanOverPlatformCap() {
        List<Candidate> candidates = List.of(
                candidate("a", 10, "甲", "做甲"),
                candidate("b", 20, "乙", "做乙"),
                candidate("c", 30, "丙", "做丙"));

        SchemePlanValidator.PlanResult result = validator.validate("""
                {"members":[
                  {"key":"a","task":"做甲"},
                  {"key":"b","task":"做乙"},
                  {"key":"c","task":"做丙"}
                ]}
                """, candidates, 2);

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("超过平台上限")), result.errors().toString());
        assertTrue(result.members().isEmpty(), "失败时不得返回裁剪后的名单");
    }

    /**
     * 方案已配置的检查被漏掉时，第一次计划就补在交付之后，不再整份作废。
     * 用户这一轮只排出一位交付成员时，检查仍必须上场。
     */
    @Test
    void insertsMissingExplicitGateAfterDeliverable() {
        SchemePlanValidator.PlanResult result = validator.validate(
                "{\"members\":[{\"key\":\"impl\",\"task\":\"实现\"}]}",
                List.of(candidate("impl", 10, "游戏实现", "写代码"),
                        gated("check", 20, "质量守门人", "验收交付")), 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals(List.of("impl", "check"),
                result.members().stream().map(MaPlanMember::key).toList());
        assertEquals(List.of("impl"), result.members().get(1).dependsOn());
        assertEquals(MaPlanMember.ROLE_GATE, result.members().get(1).role());
        assertEquals(Map.of("check", "impl"), result.gateReworkTargets());
    }

    /**
     * 没有配置检查的方案，计划保持模型给出的名单，不凭空加人。
     */
    @Test
    void leavesPlanUnchangedWhenNoGateConfigured() {
        SchemePlanValidator.PlanResult result = validator.validate(
                "{\"members\":[{\"key\":\"impl\",\"task\":\"实现\"}]}",
                List.of(candidate("impl", 10, "游戏实现", "写代码")), 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals(List.of("impl"), result.members().stream().map(MaPlanMember::key).toList());
        assertTrue(result.gateReworkTargets().isEmpty());
    }

    /**
     * 闸门排在交付者之前时，第一次计划把它挪到交付之后，不再为此整份重写。
     */
    @Test
    void movesGateAfterDeliverableWhenListedFirst() {
        SchemePlanValidator.PlanResult result = validator.validate("""
                {"members":[
                  {"key":"check","task":"验收"},
                  {"key":"impl","task":"实现"}
                ]}
                """, List.of(gated("check", 10, "质量守门人", "验收交付"),
                candidate("impl", 20, "游戏实现", "写代码")), 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals(List.of("impl", "check"),
                result.members().stream().map(MaPlanMember::key).toList());
        assertEquals(Map.of("check", "impl"), result.gateReworkTargets());
    }

    /**
     * 计划里只有询问、没有可交回的交付者时，不能凭空插入检查。
     */
    @Test
    void doesNotInsertGateWithoutDeliverable() {
        SchemePlanValidator.PlanResult result = validator.validate(
                "{\"members\":[{\"key\":\"ask\",\"task\":\"先确认语言\"}]}",
                List.of(candidate("ask", 10, "询问实现语言", "只负责询问"),
                        gated("check", 20, "质量守门人", "验收交付")), 5);

        assertFalse(result.ok());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("没有可交回的交付者")),
                result.errors().toString());
    }

    /**
     * 空计划、重复成员、缺少 task 与非法 JSON 都要给出可回传模型的原因。
     */
    @Test
    void rejectsEmptyDuplicateAndMalformedPlan() {
        List<Candidate> candidates = List.of(candidate("a", 10, "甲", "做甲"));

        assertFalse(validator.validate("{\"members\":[]}", candidates, 5).ok());
        assertFalse(validator.validate("{\"members\":[{\"key\":\"a\"}]}", candidates, 5).ok());
        assertFalse(validator.validate("not-json", candidates, 5).ok());

        SchemePlanValidator.PlanResult duplicate = validator.validate("""
                {"members":[
                  {"key":"a","task":"做甲"},
                  {"key":"a","task":"再做一次"}
                ]}
                """, candidates, 5);
        assertFalse(duplicate.ok());
        assertTrue(duplicate.errors().stream().anyMatch(e -> e.contains("重复")), duplicate.errors().toString());
    }

    /**
     * 模型偶尔套 Markdown 代码围栏，平台应剥掉围栏后正常解析。
     */
    @Test
    void stripsMarkdownFence() {
        SchemePlanValidator.PlanResult result = validator.validate("""
                ```json
                {"members":[{"key":"a","task":"做甲"}]}
                ```
                """, List.of(candidate("a", 10, "甲", "做甲")), 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals("a", result.members().get(0).key());
    }

    /**
     * 超长 task 截断到计划卡可承载的长度，不让一段正文撑爆计划上下文。
     */
    @Test
    void truncatesOverlongTask() {
        String longTask = "做".repeat(SchemePlanValidator.MAX_TASK_CHARS + 50);
        SchemePlanValidator.PlanResult result = validator.validate(
                "{\"members\":[{\"key\":\"a\",\"task\":\"" + longTask + "\"}]}",
                List.of(candidate("a", 10, "甲", "做甲")), 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals(SchemePlanValidator.MAX_TASK_CHARS, result.members().get(0).task().length());
    }

    /**
     * 模型把依赖写成不同大小写时归一到候选原始 key，执行期才能匹配已完成集合。
     */
    @Test
    void normalizesDependencyCaseToCandidateKey() {
        SchemePlanValidator.PlanResult result = validator.validate("""
                {"members":[
                  {"key":"Game_Impl","task":"实现游戏"},
                  {"key":"check","task":"验收","dependsOn":["game_impl"]}
                ]}
                """, List.of(candidate("Game_Impl", 10, "游戏实现", "写代码"),
                gated("check", 20, "质量守门人", "验收")), 5);

        assertTrue(result.ok(), String.valueOf(result.errors()));
        assertEquals(List.of("Game_Impl"), result.members().get(1).dependsOn());
    }

    /**
     * 造普通方案候选。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @return 候选
     */
    private static Candidate candidate(String routeKey, int sortOrder, String name, String description) {
        return build(routeKey, sortOrder, name, description, null);
    }

    /**
     * 造显式闸门候选。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @return 候选（gate=true）
     */
    private static Candidate gated(String routeKey, int sortOrder, String name, String description) {
        return build(routeKey, sortOrder, name, description, Boolean.TRUE);
    }

    /**
     * 组装候选。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @param gate        显式闸门标记
     * @return 候选
     */
    private static Candidate build(String routeKey, int sortOrder, String name, String description, Boolean gate) {
        AgentRoute route = new AgentRoute();
        route.setId((long) sortOrder);
        route.setRouteKey(routeKey);
        route.setSortOrder(sortOrder);
        AgentDef agent = new AgentDef();
        agent.setId((long) sortOrder + 100);
        agent.setName(name);
        agent.setDescription(description);
        return new Candidate(route, agent, null, null, gate);
    }
}
