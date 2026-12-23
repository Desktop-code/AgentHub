package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.domain.model.MaRunSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 方案主计划提示装配的窄测。所属域：runtime（方案主规划）。
 *
 * <p>锁定三件事：候选以「可调用工具目录」进入系统提示、协调 Skill 必须注入、
 * 历史与结构化事实进入用户输入且不再重复用户原问。
 */
class SchemePlanPromptFactoryTest {

    private final SystemPromptAssembler assembler = mock(SystemPromptAssembler.class);
    private final SchemePlanPromptFactory factory = new SchemePlanPromptFactory(assembler);

    /**
     * 系统提示要带平台前缀、协调 Skill、候选 key / 展示名 / 角色 / 简介与 JSON 契约。
     */
    @Test
    void systemPromptCarriesCandidatesSkillAndContract() {
        when(assembler.assembleRouter(anyString(), any(), any()))
                .thenReturn(new SystemPromptAssembler.Assembled("平台前缀", null));
        List<Candidate> candidates = List.of(
                candidate("game_ask_language", 10, "询问实现语言", "先问清实现语言", null),
                candidate("game_implement", 20, "游戏实现", "写完整可运行程序", null),
                candidate("game_check", 30, "质量守门人", "验收可玩性", Boolean.TRUE));

        String prompt = factory.systemPrompt(spec(), null, candidates, "协调规划 Skill 正文", 5);

        assertTrue(prompt.contains("平台前缀"), prompt);
        assertTrue(prompt.contains("协调规划 Skill 正文"), prompt);
        assertTrue(prompt.contains("game_ask_language"), prompt);
        assertTrue(prompt.contains("game_implement"), prompt);
        assertTrue(prompt.contains("game_check"), prompt);
        assertTrue(prompt.contains("闸门"), prompt);
        assertTrue(prompt.contains("dependsOn"), prompt);
        // 锁定新口径：数组只是名单排列，执行按依赖；旧说法会把模型带回「一条队」
        assertTrue(prompt.contains("计划数组顺序只是名单排列，不决定执行顺序"), prompt);
        assertTrue(prompt.contains("互不依赖的成员会同时并行开跑"), prompt);
        assertFalse(prompt.contains("计划数组顺序就是执行顺序"), prompt);
        assertTrue(prompt.contains("本轮最多 5 位成员"), prompt);
        assertTrue(prompt.contains("不得发明候选之外的人"), prompt);
    }

    /**
     * 用户输入要带本轮问题、会话上下文与已答复询问等结构化事实。
     */
    @Test
    void userPayloadCarriesQuestionHistoryAndFacts() {
        String payload = factory.userPayload("加点音响和落子特效", "上一轮已实现井字棋",
                List.of("已答复询问：实现语言？ → HTML/CSS/JavaScript 单页"));

        assertTrue(payload.contains("加点音响和落子特效"), payload);
        assertTrue(payload.contains("上一轮已实现井字棋"), payload);
        assertTrue(payload.contains("HTML/CSS/JavaScript 单页"), payload);
        assertTrue(payload.contains("结构化事实"), payload);
    }

    /**
     * 会话上下文就是本轮原问时不再重复拼一遍，避免把同一段文字放大成两份。
     */
    @Test
    void userPayloadDoesNotDuplicateSameText() {
        String payload = factory.userPayload("做个井字棋", "做个井字棋", List.of());

        int first = payload.indexOf("做个井字棋");
        int second = payload.indexOf("做个井字棋", first + 1);
        assertTrue(first >= 0);
        assertTrue(second < 0, payload);
        assertTrue(payload.contains("暂无已落库的询问答复"), payload);
    }

    /**
     * 超长会话上下文要截断，不把整段历史无上限塞进规划。
     */
    @Test
    void clipsOverlongHistory() {
        String history = "历史".repeat(SchemePlanPromptFactory.MAX_HISTORY_CHARS);

        String payload = factory.userPayload("继续", history, List.of());

        assertTrue(payload.contains("…"), payload);
        assertFalse(payload.contains(history), "超长历史不得原样出现");
        assertTrue(payload.length() < history.length() + 200, payload);
    }

    /**
     * 带段标记的前文只留最近一轮，并且不超过既有 6000 字上限。
     */
    @Test
    void plannerKeepsLastRoundAndStaysUnderCap() {
        String history = """
                【会话摘要】
                成员结论：登录页已完成

                【最近对话】
                用户：最早先定需求
                助手：需求已记下
                用户：先做登录页
                助手：登录页做好了
                用户：上一轮问技术栈
                助手：用 Vue

                【当前用户】
                继续加上音效""";

        String payload = factory.userPayload("继续加上音效", history,
                List.of("已答复询问：实现语言？ → HTML"));

        assertTrue(payload.contains("上一轮问技术栈"), payload);
        assertTrue(payload.contains("用 Vue"), payload);
        assertTrue(payload.contains("HTML"), payload);
        assertFalse(payload.contains("先做登录页"), payload);
        assertFalse(payload.contains("最早先定需求"), payload);
        int historyAt = payload.indexOf("同一会话已有上下文");
        int factsAt = payload.indexOf("【结构化事实】");
        String historyBody = payload.substring(historyAt, factsAt);
        assertTrue(historyBody.length() <= SchemePlanPromptFactory.MAX_HISTORY_CHARS + 40, historyBody);
        assertTrue(historyBody.length() < history.length() + 40, "规划前文应短于改前整段");
    }

    /**
     * @return 业务方案执行来源
     */
    private static MaRunSpec spec() {
        return new MaRunSpec(1L, "ma_game", "游戏研发", "做小游戏", "ROUTER_THEN_SEQUENCE",
                null, List.of(), null, 44L, false);
    }

    /**
     * 造候选。
     *
     * @param routeKey    路由键
     * @param sortOrder   排序
     * @param name        展示名
     * @param description 职责简介
     * @param gate        显式闸门标记
     * @return 候选
     */
    private static Candidate candidate(String routeKey, int sortOrder, String name, String description,
                                       Boolean gate) {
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
