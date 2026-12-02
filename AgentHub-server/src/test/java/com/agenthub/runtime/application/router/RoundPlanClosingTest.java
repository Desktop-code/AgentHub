package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 本轮计划平台收口的组装口径。所属域：runtime。
 *
 * <p>成功只出一次；取消 / 失败 / 停等 / 先停在这里 / 闸门未通过不出；
 * 产物清单只有指针，不含文件内容。
 */
class RoundPlanClosingTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TrialProgress progress;

    @BeforeEach
    void setUp() {
        progress = mock(TrialProgress.class);
        RoundPlanClosing.beginRequest();
    }

    @AfterEach
    void tearDown() {
        RoundPlanClosing.clearRequest();
    }

    @Test
    void successEmitsOnceWithConclusionsChecksAndFileRefs() throws Exception {
        RoutedIntent design = intent("game_design", "玩法设计", "把规则写清楚");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent gate = intent("game_check", "代码检查", "验收成品是否满足规则");
        List<RoutedIntent> roster = List.of(design, impl, gate);
        ChildOutcome designOut = done(design, "p-design", "规则已写好",
                file("rules.md", 12, "p-design", "玩法设计"));
        ChildOutcome implOut = done(impl, "p-impl", "已写好",
                file("game.html", 40, "p-impl", "游戏实现"),
                file("nested.md", 8, "other-scheme", "别的方案"));
        ChildOutcome gateOut = done(gate, "p-check", "通过：规则满足");
        // 全文只在助手正文里，组装不许把它抄进收口
        implOut.turn().setAssistantText("这是很长的全文不要进汇总");
        List<ChildOutcome> outcomes = List.of(designOut, implOut, gateOut);
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document first = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);
        RoundPlanClosing.Document second = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        assertNull(second);
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertEquals(first, docs.get(0));
        // drain 之后再调仍然不再出：同一轮只认第一次
        assertNull(RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress));
        assertTrue(RoundPlanClosing.drain().isEmpty());

        String text = first.text();
        assertTrue(text.indexOf("玩法设计：规则已写好") < text.indexOf("游戏实现：已写好"));
        assertTrue(text.indexOf("游戏实现：已写好") < text.indexOf("代码检查：通过：规则满足"));
        assertFalse(text.contains("全文不要进汇总"));
        assertFalse(text.contains("方案主"));
        assertTrue(first.participantId().startsWith(RoundPlanClosing.PARTICIPANT_PREFIX));

        JsonNode root = JSON.readTree(first.bodyJson());
        assertTrue(root.path("roundClosing").asBoolean());
        assertEquals(first.planId(), root.path("planId").asText());
        assertEquals(text, root.path("text").asText());
        assertEquals(2, root.path("artifacts").size());
        assertEquals("rules.md", root.path("artifacts").get(0).path("fileName").asText());
        assertEquals("game.html", root.path("artifacts").get(1).path("fileName").asText());
        for (JsonNode node : root.path("artifacts")) {
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            assertEquals(Set.of("fileName", "size", "participantId", "participantName"), Set.copyOf(names));
        }
        assertFalse(first.bodyJson().contains("downloadUrl"));
        assertFalse(first.bodyJson().contains("nested.md"));

        verify(progress, times(1)).assistant(anyString());
        verify(progress, times(1)).beginParticipant(argThat(who -> who != null
                && "游戏研发团队".equals(who.name())
                && ParticipantView.KIND_SCHEME_MAIN.equals(who.kind())
                && who.id().startsWith(RoundPlanClosing.PARTICIPANT_PREFIX)));
    }

    @Test
    void noConclusionStillClosesShortAndAskFileStaysListed() {
        RoutedIntent ask = intent("game_ask", "询问实现语言", "只负责询问用户想用哪种语言");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按确认的语言写代码");
        List<RoutedIntent> roster = List.of(ask, impl);
        ChildOutcome askOut = done(ask, "p-ask", "想用 JavaScript", file("note.md", 4, "p-ask", "询问实现语言"));
        TrialTurn bare = new TrialTurn();
        bare.setAssistantText("实现全文");
        ChildOutcome implOut = ChildOutcome.ok(impl, List.of(), bare)
                .withParticipant(ParticipantView.agent("p-impl", "游戏实现", "game_implement", 0));
        SchemeRoundPlanTracker tracker = doneTracker(roster, List.of(askOut, implOut));

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, List.of(askOut, implOut)), progress);

        assertEquals(RoundPlanClosing.DONE_LINE, doc.text());
        assertFalse(doc.text().contains("想用 JavaScript"));
        assertFalse(doc.text().contains("通过："));
        assertEquals(1, doc.artifacts().size());
        assertEquals("note.md", doc.artifacts().get(0).fileName());
        assertEquals("p-ask", doc.artifacts().get(0).participantId());
    }

    @Test
    void resumeUsesSameAssemblerInRosterOrder() {
        RoutedIntent design = intent("game_design", "玩法设计", "把规则写清楚");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent gate = intent("game_check", "代码检查", "验收成品是否满足规则");
        List<RoutedIntent> roster = List.of(design, impl, gate);
        MaPauseMember earlier = pauseMember(design, "p-design", "规则已写好");
        ChildOutcome implOut = done(impl, "p-impl", "已写好", file("game.html", 9, "p-impl", "游戏实现"));
        ChildOutcome gateOut = done(gate, "p-check", "通过：可以发布");
        SchemeRoundPlanTracker tracker = doneTracker(roster, List.of(
                done(design, "p-design", "规则已写好"), implOut, gateOut));
        Map<String, Candidate> byKey = new LinkedHashMap<>();
        byKey.put("game_design", design.candidate());
        byKey.put("game_implement", impl.candidate());
        byKey.put("game_check", gate.candidate());

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromResume(tracker.plan().members(), byKey, List.of(earlier),
                        List.of(implOut, gateOut)), progress);

        String text = doc.text();
        assertTrue(text.contains("玩法设计：规则已写好"));
        assertTrue(text.contains("游戏实现：已写好"));
        assertTrue(text.contains("代码检查：通过：可以发布"));
        assertEquals(1, doc.artifacts().size());
        assertEquals("game.html", doc.artifacts().get(0).fileName());
    }

    /**
     * 名单里检查之后还有点评：点评不是闸门、没有「通过：／不通过：」，它的结构化结论也要按名单顺序写上。
     */
    @Test
    void reviewerConclusionFollowsItsCheckInRosterOrder() {
        RoutedIntent design = intent("game_design", "玩法设计", "把规则写清楚");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent gate = intent("game_check", "游戏体验检查", "按验收标准检查实现");
        RoutedIntent review = intent("game_review", "游戏点评", "从玩法与体验给出总评");
        List<RoutedIntent> roster = List.of(design, impl, gate, review);
        List<ChildOutcome> outcomes = List.of(
                done(design, "p-design", "规则已写好"),
                done(impl, "p-impl", "已写好可运行页面"),
                done(gate, "p-check", "通过：能玩"),
                done(review, "p-review", "手感顺，AI 棋力偏弱"));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        // 严格按名单逐行：检查句留在自己的位置，点评跟在检查之后，不再单独成段
        assertEquals(List.of(
                        "玩法设计：规则已写好",
                        "游戏实现：已写好可运行页面",
                        "游戏体验检查：通过：能玩",
                        "游戏点评：手感顺，AI 棋力偏弱"),
                List.of(doc.text().split("\n")));
    }

    /**
     * 名单里的询问即使带了结构化结论也不进正文；没有结论的成员同样不占一行。
     */
    @Test
    void askAndEmptyConclusionStayOutOfClosingBody() {
        RoutedIntent ask = intent("game_ask_language", "询问实现语言", "只负责询问用户想用哪种语言");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent review = intent("game_review", "游戏点评", "从玩法与体验给出总评");
        List<RoutedIntent> roster = List.of(ask, impl, review);
        TrialTurn bare = new TrialTurn();
        bare.setAssistantText("点评全文，但没有结论字段");
        List<ChildOutcome> outcomes = List.of(
                done(ask, "p-ask", "想用 JavaScript"),
                done(impl, "p-impl", "已写好可运行页面"),
                ChildOutcome.ok(review, List.of(), bare)
                        .withParticipant(ParticipantView.agent("p-review", "游戏点评", "game_review", 0)));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        assertEquals(List.of("游戏实现：已写好可运行页面"), List.of(doc.text().split("\n")));
    }

    @Test
    void cancelFailPauseAndHoldDoNotEmit() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        ChildOutcome ok = done(impl, "p-impl", "已写好");

        SchemeRoundPlanTracker executing = SchemeRoundPlanTracker.start(1L, 0, "", "exec", roster, progress);
        assertEquals(MaPlanCursor.STATE_EXECUTING, executing.plan().cursor().state());
        assertNull(RoundPlanClosing.emit(executing, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, List.of(ok)), progress));

        SchemeRoundPlanTracker held = SchemeRoundPlanTracker.start(1L, 0, "", "hold", roster, progress);
        held.cancel();
        assertEquals(MaPlanCursor.STATE_CANCELLED, held.plan().cursor().state());
        assertNull(RoundPlanClosing.emit(held, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, List.of(ok)), progress));

        SchemeRoundPlanTracker failed = SchemeRoundPlanTracker.start(1L, 0, "", "fail", roster, progress);
        failed.finish(List.of(ChildOutcome.failed(impl, "写失败了")));
        assertEquals(MaPlanCursor.STATE_FAILED, failed.plan().cursor().state());
        assertNull(RoundPlanClosing.emit(failed, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, List.of(ChildOutcome.failed(impl, "写失败了"))), progress));

        assertTrue(RoundPlanClosing.drain().isEmpty());
        verify(progress, times(0)).assistant(anyString());
    }

    @Test
    void failedGateDoesNotPretendToPass() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent gate = intent("game_check", "代码检查", "验收成品是否满足规则");
        List<RoutedIntent> roster = List.of(impl, gate);
        List<ChildOutcome> outcomes = List.of(
                done(impl, "p-impl", "已写好"),
                done(gate, "p-check", "不通过：缺胜负判定"));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);
        assertEquals(MaPlanCursor.STATE_DONE, tracker.plan().cursor().state());

        assertNull(RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress));
        assertTrue(RoundPlanClosing.drain().isEmpty());
    }

    private static SchemeRoundPlanTracker doneTracker(List<RoutedIntent> roster, List<ChildOutcome> outcomes) {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn", roster, mock(TrialProgress.class));
        tracker.finish(outcomes);
        return tracker;
    }

    private static RoutedIntent intent(String key, String name, String description) {
        AgentRoute route = new AgentRoute();
        route.setRouteKey(key);
        AgentDef agent = new AgentDef();
        agent.setName(name);
        agent.setDescription(description);
        return new RoutedIntent(new Candidate(route, agent), "做一局井字棋", "判定", null);
    }

    private static ChildOutcome done(RoutedIntent intent, String participantId, String conclusion,
                                    GeneratedFile... files) {
        TrialTurn turn = new TrialTurn();
        turn.setMemberConclusion(conclusion);
        if (files.length > 0) {
            turn.setFiles(List.of(files));
        }
        String name = intent.candidate().agent().getName();
        String key = intent.candidate().route().getRouteKey();
        return ChildOutcome.ok(intent, List.of(), turn)
                .withParticipant(ParticipantView.agent(participantId, name, key, 0));
    }

    private static GeneratedFile file(String name, long size, String participantId, String participantName) {
        return new GeneratedFile(name, size, participantId, participantName);
    }

    private static MaPauseMember pauseMember(RoutedIntent intent, String participantId, String conclusion) {
        TrialTurn turn = new TrialTurn();
        turn.setMemberConclusion(conclusion);
        MaPauseMember member = new MaPauseMember();
        member.setRouteKey(intent.candidate().route().getRouteKey());
        member.setParticipantId(participantId);
        member.setParticipantName(intent.candidate().agent().getName());
        member.setTurn(turn);
        return member;
    }
}
