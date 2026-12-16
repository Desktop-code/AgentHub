package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRoute;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    /**
     * 检查结论再长也整句写入：不从英文 token 中间截断，也不丢后文。
     *
     * <p>「通过：」之后约 160 字正好落在 aria-label 中间，是展示层曾切出 aria-la 的位置；
     * 组装器只写原文，长度由展示整句承载。
     */
    @Test
    void longGateConclusionIsWrittenWholeWithoutWordCut() throws Exception {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent gate = intent("game_check", "游戏体验检查", "按验收标准检查实现");
        List<RoutedIntent> roster = List.of(impl, gate);
        // 144 字前缀之后是 aria-label：旧展示上限正好切在 token 中间
        String reason = "规则".repeat(72)
                + "补足可操作 aria-label；其余落子、判胜/平局、换手、复位、锁定逻辑核对可正常游玩。";
        String conclusion = "通过：" + reason;
        List<ChildOutcome> outcomes = List.of(
                done(impl, "p-impl", "已写好"),
                done(gate, "p-check", conclusion));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        // 正文逐行写入完整结论，尾句仍在
        assertEquals(List.of("游戏实现：已写好", "游戏体验检查：" + conclusion),
                List.of(doc.text().split("\n")));
        // 结构化 JSON 也不截：前端分组直接读 conclusion
        JsonNode lane = JSON.readTree(doc.bodyJson()).path("lanes").get(0);
        assertEquals(conclusion, lane.path("members").get(1).path("conclusion").asText());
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

    /**
     * 真两路：正文与结构都按线路依赖顺序分组，线路 1 / 线路 2 不再穿插。
     */
    @Test
    void realTwoLanesGroupConclusionsAndStructureByLane() throws Exception {
        RoutedIntent design = intent("game_design", "玩法设计", "把规则写清楚");
        RoutedIntent draft = intent("copy_draft", "文稿起草", "写活动宣传文案");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent review = intent("copy_review", "文案审核", "检查文案是否可发布");
        RoutedIntent check = intent("game_check", "游戏体验检查", "按验收标准检查实现");
        List<RoutedIntent> roster = List.of(design, draft, impl, review, check);
        List<MaPlanMember> members = List.of(
                member("game_design", "玩法设计", MaPlanMember.ROLE_WORK),
                member("copy_draft", "文稿起草", MaPlanMember.ROLE_WORK),
                member("game_implement", "游戏实现", MaPlanMember.ROLE_WORK, "game_design"),
                member("copy_review", "文案审核", MaPlanMember.ROLE_GATE, "copy_draft"),
                member("game_check", "游戏体验检查", MaPlanMember.ROLE_GATE, "game_implement"));
        List<ChildOutcome> outcomes = List.of(
                done(design, "p-design", "规则已写好", file("rules.md", 12, "p-design", "玩法设计")),
                done(draft, "p-draft", "文案初稿完成", file("copy.md", 20, "p-draft", "文稿起草")),
                done(impl, "p-impl", "已写好可玩页面", file("game.html", 40, "p-impl", "游戏实现")),
                done(review, "p-review", "通过：文案可发布"),
                done(check, "p-check", "通过：能玩"));
        SchemeRoundPlanTracker tracker = plannedTracker(roster, members, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "活动研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        // 正文按线路铺，不再按名单穿插
        assertEquals(List.of(
                "玩法设计：规则已写好",
                "游戏实现：已写好可玩页面",
                "游戏体验检查：通过：能玩",
                "文稿起草：文案初稿完成",
                "文案审核：通过：文案可发布"), List.of(doc.text().split("\n")));
        // 产物顺序跟随新的成员顺序，仍是同一批文件的引用
        assertEquals(List.of("rules.md", "game.html", "copy.md"),
                doc.artifacts().stream().map(RoundPlanClosing.FileRef::fileName).toList());

        JsonNode root = JSON.readTree(doc.bodyJson());
        JsonNode lanes = root.path("lanes");
        assertEquals(2, lanes.size());
        assertEquals("线路 1", lanes.get(0).path("label").asText());
        assertEquals("线路 2", lanes.get(1).path("label").asText());
        assertEquals(List.of("玩法设计", "游戏实现", "游戏体验检查"), laneNames(lanes.get(0)));
        assertEquals(List.of("文稿起草", "文案审核"), laneNames(lanes.get(1)));
        assertEquals("通过：能玩", lanes.get(0).path("members").get(2).path("conclusion").asText());
    }

    /**
     * 一条先后链：仍是名单顺序平铺，不写线路名。
     */
    @Test
    void singleChainStaysFlatWithoutLaneLabels() throws Exception {
        RoutedIntent design = intent("game_design", "玩法设计", "把规则写清楚");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent check = intent("game_check", "代码检查", "验收成品是否满足规则");
        List<RoutedIntent> roster = List.of(design, impl, check);
        List<MaPlanMember> members = List.of(
                member("game_design", "玩法设计", MaPlanMember.ROLE_WORK),
                member("game_implement", "游戏实现", MaPlanMember.ROLE_WORK, "game_design"),
                member("game_check", "代码检查", MaPlanMember.ROLE_GATE, "game_implement"));
        List<ChildOutcome> outcomes = List.of(
                done(design, "p-design", "规则已写好"),
                done(impl, "p-impl", "已写好"),
                done(check, "p-check", "通过：规则满足"));
        SchemeRoundPlanTracker tracker = plannedTracker(roster, members, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        assertEquals(List.of("玩法设计：规则已写好", "游戏实现：已写好", "代码检查：通过：规则满足"),
                List.of(doc.text().split("\n")));
        JsonNode lanes = JSON.readTree(doc.bodyJson()).path("lanes");
        assertEquals(1, lanes.size());
        assertFalse(lanes.get(0).has("label"));
        assertEquals(List.of("玩法设计", "游戏实现", "代码检查"), laneNames(lanes.get(0)));
    }

    /**
     * 保守扇出「A 单干 + B→C」不足两路门槛：仍是平铺，不拆成两路。
     */
    @Test
    void conservativeFanOutStaysFlat() throws Exception {
        RoutedIntent solo = intent("side_note", "资料整理", "顺手整理一份说明");
        RoutedIntent draft = intent("copy_draft", "文稿起草", "写活动宣传文案");
        RoutedIntent review = intent("copy_review", "文案审核", "检查文案");
        List<RoutedIntent> roster = List.of(solo, draft, review);
        List<MaPlanMember> members = List.of(
                member("side_note", "资料整理", MaPlanMember.ROLE_WORK),
                member("copy_draft", "文稿起草", MaPlanMember.ROLE_WORK),
                member("copy_review", "文案审核", MaPlanMember.ROLE_GATE, "copy_draft"));
        List<ChildOutcome> outcomes = List.of(
                done(solo, "p-note", "说明已整理"),
                done(draft, "p-draft", "文案初稿完成"),
                done(review, "p-review", "通过：可发布"));
        SchemeRoundPlanTracker tracker = plannedTracker(roster, members, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "活动研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        assertEquals(List.of("资料整理：说明已整理", "文稿起草：文案初稿完成", "文案审核：通过：可发布"),
                List.of(doc.text().split("\n")));
        JsonNode lanes = JSON.readTree(doc.bodyJson()).path("lanes");
        assertEquals(1, lanes.size());
        assertFalse(lanes.get(0).has("label"));
    }

    /**
     * 真两路里询问与没有结论的成员仍不出现；全都没有结论时保留短收口，不留空线路标题。
     */
    @Test
    void askAndEmptyConclusionStayOutOfLanedClosing() throws Exception {
        RoutedIntent design = intent("game_design", "玩法设计", "把规则写清楚");
        RoutedIntent ask = intent("copy_ask", "询问投放渠道", "只负责询问用户渠道");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent review = intent("copy_review", "文案审核", "检查文案");
        List<RoutedIntent> roster = List.of(design, ask, impl, review);
        List<MaPlanMember> members = List.of(
                member("game_design", "玩法设计", MaPlanMember.ROLE_WORK),
                member("copy_ask", "询问投放渠道", MaPlanMember.ROLE_WORK),
                member("game_implement", "游戏实现", MaPlanMember.ROLE_WORK, "game_design"),
                member("copy_review", "文案审核", MaPlanMember.ROLE_GATE, "copy_ask"));
        TrialTurn bare = new TrialTurn();
        bare.setAssistantText("实现全文但没有结论字段");
        List<ChildOutcome> outcomes = List.of(
                done(design, "p-design", "规则已写好"),
                done(ask, "p-ask", "想投朋友圈"),
                ChildOutcome.ok(impl, List.of(), bare)
                        .withParticipant(ParticipantView.agent("p-impl", "游戏实现", "game_implement", 0)),
                done(review, "p-review", "通过：可发布"));
        SchemeRoundPlanTracker tracker = plannedTracker(roster, members, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "活动研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        assertEquals(List.of("玩法设计：规则已写好", "文案审核：通过：可发布"), List.of(doc.text().split("\n")));
        assertFalse(doc.bodyJson().contains("询问投放渠道"));
        assertFalse(doc.bodyJson().contains("实现全文但没有结论字段"));
        JsonNode lanes = JSON.readTree(doc.bodyJson()).path("lanes");
        // 两条线路都还有结论：标题保留；询问与没有结论的成员不占行
        assertEquals(2, lanes.size());
        assertEquals("线路 1", lanes.get(0).path("label").asText());
        assertEquals("线路 2", lanes.get(1).path("label").asText());
        assertEquals(List.of("玩法设计"), laneNames(lanes.get(0)));
        assertEquals(List.of("文案审核"), laneNames(lanes.get(1)));
    }

    /**
     * 全部成员都没有结论：仍用短收口，结构里没有空线路。
     */
    @Test
    void noConclusionAtAllKeepsShortClosingWithoutEmptyLanes() throws Exception {
        RoutedIntent design = intent("game_design", "玩法设计", "把规则写清楚");
        RoutedIntent draft = intent("copy_draft", "文稿起草", "写活动宣传文案");
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        RoutedIntent polish = intent("copy_polish", "文案润色", "把文案改顺");
        List<RoutedIntent> roster = List.of(design, draft, impl, polish);
        List<MaPlanMember> members = List.of(
                member("game_design", "玩法设计", MaPlanMember.ROLE_WORK),
                member("copy_draft", "文稿起草", MaPlanMember.ROLE_WORK),
                member("game_implement", "游戏实现", MaPlanMember.ROLE_WORK, "game_design"),
                member("copy_polish", "文案润色", MaPlanMember.ROLE_WORK, "copy_draft"));
        List<ChildOutcome> outcomes = List.of(
                ChildOutcome.ok(design, List.of(), bareTurn("规则全文"))
                        .withParticipant(ParticipantView.agent("p-design", "玩法设计", "game_design", 0)),
                ChildOutcome.ok(draft, List.of(), bareTurn("文案全文"))
                        .withParticipant(ParticipantView.agent("p-draft", "文稿起草", "copy_draft", 0)),
                ChildOutcome.ok(impl, List.of(), bareTurn("实现全文"))
                        .withParticipant(ParticipantView.agent("p-impl", "游戏实现", "game_implement", 0)),
                ChildOutcome.ok(polish, List.of(), bareTurn("润色全文"))
                        .withParticipant(ParticipantView.agent("p-polish", "文案润色", "copy_polish", 0)));
        SchemeRoundPlanTracker tracker = plannedTracker(roster, members, outcomes);

        RoundPlanClosing.Document doc = RoundPlanClosing.emit(tracker, "活动研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);

        assertEquals(RoundPlanClosing.DONE_LINE, doc.text());
        assertEquals(0, JSON.readTree(doc.bodyJson()).path("lanes").size());
    }

    /** @return 只有正文、没有结构化结论的回合 */
    private static TrialTurn bareTurn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }

    private static SchemeRoundPlanTracker doneTracker(List<RoutedIntent> roster, List<ChildOutcome> outcomes) {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.start(7L, 0, "", "turn", roster, mock(TrialProgress.class));
        tracker.finish(outcomes);
        return tracker;
    }

    /**
     * 按依赖派工的新计划：与现网 `startPlanned` 同一条入口，计划带 dependencyDispatch 标记。
     *
     * @param roster  名单顺序的意图（与 members 一一对应）
     * @param members 计划成员（含 dependsOn）
     * @param outcomes 本轮结果
     * @return 已收成 DONE 的跟踪器
     */
    private static SchemeRoundPlanTracker plannedTracker(List<RoutedIntent> roster, List<MaPlanMember> members,
                                                         List<ChildOutcome> outcomes) {
        SchemeRoundPlanTracker tracker = SchemeRoundPlanTracker.startPlanned(7L, 0, "", "turn", members,
                List.of(), mock(TrialProgress.class));
        tracker.finish(outcomes);
        return tracker;
    }

    /** @return 计划成员；没有 task / 屏障，只带依赖 */
    private static MaPlanMember member(String key, String title, String role, String... dependsOn) {
        return new MaPlanMember(key, title, role, "", List.of(dependsOn), false);
    }

    /** @return 该线路里写出来的成员名（按 JSON 顺序） */
    private static List<String> laneNames(JsonNode lane) {
        List<String> names = new ArrayList<>();
        for (JsonNode node : lane.path("members")) {
            names.add(node.path("name").asText());
        }
        return names;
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

    /**
     * 开关打开时平台收口先不推。综述成功后，直播的第一张收口就是带思考和正文的那一份。
     *
     * <p>中间不能先推平台拼接再撤回：页面会先闪一下按成员拼出来的正文。
     * 落库槽位也只留这一份，刷新 / 回放读到的与直播是同一条。
     */
    @Test
    void heldSummaryIsTheFirstLiveClosing() throws Exception {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        List<ChildOutcome> outcomes = List.of(done(impl, "p-impl", "已写好"));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document first = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress, false);
        verify(progress, never()).assistant(anyString());
        verify(progress, never()).beginParticipant(any());

        boolean attached = RoundPlanClosing.attachModelSummary(first.planId(), "本轮已交付实现。",
                "先核对成员结论，再写综述。", progress);

        assertTrue(attached);
        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(progress);
        order.verify(progress).beginParticipant(argThat(who -> who != null
                && who.id().startsWith(RoundPlanClosing.PARTICIPANT_PREFIX)));
        order.verify(progress).assistant(pushed.capture());
        verify(progress, times(1)).assistant(anyString());
        verify(progress, never()).assistantRetracted(anyString());

        JsonNode root = JSON.readTree(pushed.getValue());
        assertEquals("本轮已交付实现。", root.path("modelSummary").asText());
        assertEquals("先核对成员结论，再写综述。", root.path("modelThinking").asText());
        assertEquals(first.planId(), root.path("planId").asText());
        // 平台拼接仍留在 JSON 里，只是这一帧已经带上综述，前端不再画它
        assertTrue(root.path("text").asText().contains("游戏实现：已写好"));
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertEquals(pushed.getValue(), docs.get(0).bodyJson());
    }

    /**
     * 综述那次调用没有思考时：JSON 不写 {@code modelThinking}，前端因此不会画空折叠。
     */
    @Test
    void modelSummaryWithoutThinkingOmitsThinkingField() throws Exception {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        List<ChildOutcome> outcomes = List.of(done(impl, "p-impl", "已写好"));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document first = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress, false);
        assertTrue(RoundPlanClosing.attachModelSummary(first.planId(), "本轮已交付实现。", "  ", progress));

        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        verify(progress, times(1)).assistant(pushed.capture());
        verify(progress, never()).assistantRetracted(anyString());
        JsonNode root = JSON.readTree(pushed.getValue());
        assertEquals("本轮已交付实现。", root.path("modelSummary").asText());
        assertFalse(root.has("modelThinking"), "没有思考就不写字段，前端不会留空折叠");
    }

    /**
     * 综述为空时不改任何东西：调用方保持平台拼接，直播不多推一帧。
     */
    @Test
    void blankSummaryLeavesClosingUntouched() {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        List<ChildOutcome> outcomes = List.of(done(impl, "p-impl", "已写好"));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document first = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress);
        assertFalse(RoundPlanClosing.attachModelSummary(first.planId(), "   ", "思考", progress));

        verify(progress, times(1)).assistant(anyString());
        assertEquals(first.bodyJson(), RoundPlanClosing.drain().get(0).bodyJson());
    }

    /**
     * 综述没挂上时，再把压着的平台拼接推出去。这一帧就是最终卡，落库也只有这一份。
     */
    @Test
    void heldClosingPublishesPlatformBodyWhenSummaryDoesNotAttach() throws Exception {
        RoutedIntent impl = intent("game_implement", "游戏实现", "按规则写代码");
        List<RoutedIntent> roster = List.of(impl);
        List<ChildOutcome> outcomes = List.of(done(impl, "p-impl", "已写好"));
        SchemeRoundPlanTracker tracker = doneTracker(roster, outcomes);

        RoundPlanClosing.Document first = RoundPlanClosing.emit(tracker, "游戏研发团队",
                RoundPlanClosing.fromIntents(roster, outcomes), progress, false);
        assertFalse(RoundPlanClosing.attachModelSummary(first.planId(), "   ", "思考", progress));
        verify(progress, never()).assistant(anyString());

        RoundPlanClosing.publishHeld(first.planId(), progress);

        ArgumentCaptor<String> pushed = ArgumentCaptor.forClass(String.class);
        verify(progress, times(1)).assistant(pushed.capture());
        verify(progress, never()).assistantRetracted(anyString());
        assertFalse(pushed.getValue().contains("modelSummary"));
        assertTrue(pushed.getValue().contains("游戏实现：已写好"));
        List<RoundPlanClosing.Document> docs = RoundPlanClosing.drain();
        assertEquals(1, docs.size());
        assertEquals(pushed.getValue(), docs.get(0).bodyJson());
        // 已经推过的不再补第二帧
        RoundPlanClosing.publishHeld(first.planId(), progress);
        verify(progress, times(1)).assistant(anyString());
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
