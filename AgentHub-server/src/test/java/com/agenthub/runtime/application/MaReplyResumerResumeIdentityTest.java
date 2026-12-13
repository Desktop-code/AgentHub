package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.runtime.application.router.ChildOutcome;
import com.agenthub.runtime.application.router.MaRoundOutcomeJournal;
import com.agenthub.runtime.application.router.MaWaitStopJudge;
import com.agenthub.runtime.application.router.RoutedIntent;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.MaDynamicAddPending;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.repository.MaRunWaitRepository;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 方案续跑剩余成员的身份来源。所属域：runtime 的测试。
 *
 * <p>回归「游戏实现及后续成员跑出方案内框」：续跑时 {@code MaNestedContext} 只包住
 * {@code resumeSerial}，退出后才组装时间线分段。若此时再按 intent 重算身份，
 * 深度会退化为 0、父键丢成 root，落库成 {@code p-0-root-*}。
 * 这里锁定：剩余成员的分段只认 {@link ChildOutcome#participant()} 那一份执行时身份。
 */
class MaReplyResumerResumeIdentityTest {

    private MaReplyResumer resumer;
    private RouterTrialExecutor router;
    private MaTrialSpecLoader specs;
    private RunSession session;

    @BeforeEach
    void setUp() {
        TrialEventWriter writer = mock(TrialEventWriter.class);
        // 落库入口按调用参数回填类型与序号：断言只关心写了哪些帧、身份是什么
        when(writer.append(anyLong(), anyInt(), any(), anyString(), nullable(String.class),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3), invocation.getArgument(4)));
        when(writer.append(anyLong(), anyInt(), any(), anyString(),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3), invocation.getArgument(4)));

        MaRunWaitRepository waits = mock(MaRunWaitRepository.class);
        when(waits.markDone(anyLong())).thenReturn(true);
        RunEventRepository events = mock(RunEventRepository.class);
        when(events.nextSeq(anyLong())).thenReturn(1);
        router = mock(RouterTrialExecutor.class);
        specs = mock(MaTrialSpecLoader.class);
        when(specs.requireForWorkbench(anyLong())).thenReturn(null);
        AgentDefRepository agents = mock(AgentDefRepository.class);
        ReceptionSchemeResolver reception = mock(ReceptionSchemeResolver.class);

        resumer = new MaReplyResumer(waits, writer, events, router, specs, agents, reception,
                mock(MaWaitStopJudge.class));

        session = new RunSession();
        session.setId(51L);
        session.setUserId(7L);
    }

    /** 旁路是线程内的，用完必须清，否则会串到同线程的下一个用例。 */
    @AfterEach
    void tearDown() {
        MaRoundOutcomeJournal.clear();
    }

    /**
     * 回执写下之前就失败：仍先补一条「已答复」CHOICE，刷新后不能停在点不动的等待卡。
     *
     * <p>等待行已被 markDone 占掉；如果连回执都不写，库里最后一条仍是 waiting 的旧卡。
     * 失败轮由调用方写 ERROR 收口，这里只锁入口先补回执、并把失败原因带回。
     */
    @Test
    void failureBeforeReplyWritesRepliedReceiptAndClosesAsFailure() {
        when(specs.requireForWorkbench(anyLong()))
                .thenThrow(new IllegalStateException("方案已停用或删除"));

        MaReplyResumer.Resumed resumed = resumer.resumeWaiting(session, askWaitingState(),
                        "HTML/CSS/JavaScript 单页", null)
                .orElseThrow();

        assertTrue(resumed.failed(), "失败发生在回执前，仍要按失败轮收口");
        RunEvent first = resumed.events().get(0);
        assertEquals(EventType.CHOICE.code(), first.getEventType(), "先补已答复回执");
        assertTrue(first.getContentText().contains("HTML/CSS/JavaScript 单页"),
                "回执必须带用户这次真实选择：" + first.getContentText());
        assertFalse(first.getContentText().contains("\"waiting\":true"),
                "补写的回执不能仍是等待态");
    }

    /**
     * 补人确认卡上点「不补」，而到顶卡还没被用户答过：把到顶卡原样交回。
     *
     * <p>补人提议可能直接顶替到顶卡，用户还没拿到最后一次选择机会；这时不能替用户
     * 结束本轮，仍要让其在到顶卡上作一次选择。
     */
    @Test
    void declineDynamicAddRestoresCapCardWhenCapNeverAnswered() {
        MaPauseSnapshot state = capWaitingState(false);

        MaReplyResumer.Resumed resumed = resumer.resumeWaiting(session, state, "不补", null)
                .orElseThrow();

        assertFalse(resumed.failed(), "到顶卡还没答过，不能直接结束本轮");
        assertTrue(state.getChoice() != null && state.getChoice().find("recheck").isPresent(),
                "应把到顶卡原样挂回：" + (state.getChoice() == null ? "null" : state.getChoice().options()));
    }

    /**
     * 补人确认卡上点「不补」，且到顶卡已经用过：按当前结论结束，不再挂回第二张到顶卡。
     */
    @Test
    void declineDynamicAddConcludesWhenCapAlreadyConsumed() {
        MaPauseSnapshot state = capWaitingState(true);

        MaReplyResumer.Resumed resumed = resumer.resumeWaiting(session, state, "不补", null)
                .orElseThrow();

        assertTrue(resumed.failed(), "到顶卡已用过且不补人，应按当前结论结束");
        assertTrue(resumed.failure().contains("按当前结论结束"), resumed.failure());
        assertTrue(state.getChoice() == null, "不能再留一张可点的到顶卡");
        assertTrue(state.getMaDynamicAddPending() == null, "挂起的补人提议必须作废");
    }

    /**
     * 造一个「补人确认卡等待回复」的快照；到顶卡作为原选择挂在提议里。
     *
     * @param capConsumed true 表示用户已经答过到顶卡
     * @return 等待快照
     */
    private static MaPauseSnapshot capWaitingState(boolean capConsumed) {
        AgentChoice cap = AgentChoice.of("已交回 2 次（上限 2 次）仍未通过，是否让检查再判一次？", List.of(
                new AgentChoice.Option("recheck", "让检查再判一次"),
                new AgentChoice.Option("adjust", "我补充要求后再判")));
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_experience_check");
        paused.setStepKind("NORMAL");
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setMaDefId(9L);
        state.setSchemeName("游戏研发团队");
        state.setPausedMember(paused);
        state.setPlanGates(List.of(new com.agenthub.runtime.domain.model.MaPlanGate(
                "game_experience_check", "game_implement", 2,
                com.agenthub.runtime.domain.model.MaPlanGate.ON_EXHAUST_STOP)));
        state.setChoice(AgentChoice.of("现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。", List.of(
                new AgentChoice.Option("confirm_add", "补上并继续"),
                new AgentChoice.Option("decline_add", "不补"))));
        state.setMaDynamicAddPending(new MaDynamicAddPending("GATE_REWORK_EXHAUSTED", 2,
                List.of(), List.of(), List.of("document_writer"), cap));
        if (capConsumed) {
            java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
            counts.put(com.agenthub.runtime.application.router.SchemeRoundPlanTracker.CAP_RECHECK_PREFIX
                    + "game_experience_check", 1);
            state.setGateReworks(counts);
        }
        return state;
    }

    /**
     * 续跑一次跑到底：剩余成员落库身份必须是 {@code p-1-<方案键>-<叶子>}，
     * 且不能因为嵌套上下文已退出而退化成 {@code p-0-root-*}。
     */
    @Test
    void resumeKeepsExecutionTimeIdentityForRemainingMembers() {
        ParticipantView implement = ParticipantView.agent(
                "p-1-game_team-game_implement", "游戏实现", "game_implement", 1);
        ChildOutcome first = ChildOutcome.ok(
                        intent("game_play_design", "路由后串行 1/4 · 游戏玩法设计（game_play_design）"),
                        List.of(), turn("玩法设计完成"))
                .withParticipant(ParticipantView.agent(
                        "p-1-game_team-game_play_design", "游戏玩法设计", "game_play_design", 1));
        ChildOutcome remaining = ChildOutcome.ok(
                        intent("game_implement", "路由后串行 2/4 · 游戏实现（game_implement）"),
                        List.of(), turn("实现完成"))
                .withParticipant(implement);
        when(router.resumeSerial(nullable(AgentDef.class), nullable(MaRunSpec.class), any(), anyString(),
                anyLong(), anyLong(), nullable(TrialProgress.class)))
                .thenReturn(List.of(first, remaining));

        List<RunEvent> written = resumer.resumeWaiting(session, nestedState(), "HTML/CSS/JavaScript 单页", null)
                .orElseThrow()
                .events();

        RunEvent member = written.stream()
                .filter((item) -> EventType.PARTICIPANT.code().equals(item.getEventType()))
                .filter((item) -> "游戏实现".equals(item.getSummary()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("剩余成员必须补写一条带身份的开始行：" + summaries(written)));
        String payload = member.getContentText() == null ? "" : member.getContentText();
        assertTrue(payload.contains("\"id\":\"p-1-game_team-game_implement\""),
                "续跑剩余成员必须沿用执行时身份，实际=" + payload);
        assertEquals(-1, payload.indexOf("p-0-root-"), "不得再落到根层身份：" + payload);
    }

    /**
     * 询问者被答复后交给计划下一位：本轮 outcome 里没有询问者，
     * 新上场的实现者必须自成一段写进时间线（身份行 + 路由 + 正文），
     * 不能再把正文追加到询问者的卡上——否则对话页停在「您的选择」后就没有后文。
     */
    @Test
    void resumeAfterAskWritesImplementerAsNewSegment() {
        ParticipantView implement = ParticipantView.agent(
                "p-1-game_team-game_implement", "游戏实现", "game_implement", 1);
        ChildOutcome outcome = ChildOutcome.ok(
                        intent("game_implement", "路由后串行 2/2 · 游戏实现（game_implement）"),
                        List.of(), turn("按你选的单页写出了可玩版本"))
                .withParticipant(implement);
        when(router.resumeSerial(nullable(AgentDef.class), nullable(MaRunSpec.class), any(), anyString(),
                anyLong(), anyLong(), nullable(TrialProgress.class)))
                .thenReturn(List.of(outcome));

        List<RunEvent> written = resumer.resumeWaiting(session, askWaitingState(), "HTML/CSS/JavaScript 单页", null)
                .orElseThrow()
                .events();

        // 答复先落库：刷新时先看到「您的选择」，且回执必须带上所选内容
        RunEvent replied = written.stream()
                .filter(item -> EventType.CHOICE.code().equals(item.getEventType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("答复必须落库：" + summaries(written)));
        String repliedPayload = replied.getContentText() == null ? "" : replied.getContentText();
        assertTrue(repliedPayload.contains("\"reply\":\"HTML/CSS/JavaScript 单页\""),
                "已答复回执必须带上所选内容，实际=" + repliedPayload);
        assertFalse(repliedPayload.contains("\"waiting\":true"),
                "已答复后不得再标等待，否则刷新会重新画回选项卡：" + repliedPayload);
        // 实现者自成一段：身份行 + 正文都在，且身份是执行时那一份
        RunEvent member = written.stream()
                .filter((item) -> EventType.PARTICIPANT.code().equals(item.getEventType()))
                .filter((item) -> "游戏实现".equals(item.getSummary()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("实现者必须补写自己的开始行：" + summaries(written)));
        String payload = member.getContentText() == null ? "" : member.getContentText();
        assertTrue(payload.contains("\"id\":\"p-1-game_team-game_implement\""), payload);
        assertTrue(written.stream().anyMatch(item -> EventType.ASSISTANT.code().equals(item.getEventType())
                        && "按你选的单页写出了可玩版本".equals(item.getSummary())),
                "实现者正文必须落库，否则选完没有后文：" + summaries(written));
        // 询问者不再重跑：它的开始行不会被再写一遍
        assertTrue(written.stream()
                        .filter((item) -> EventType.PARTICIPANT.code().equals(item.getEventType()))
                        .noneMatch(item -> "询问实现语言".equals(item.getSummary())),
                "询问者不得重新开场：" + summaries(written));
    }

    /**
     * 生成文件的一轮：收口帧必须是空正文，不能把整轮正文再写一遍。
     *
     * <p>成员分段的落库顺序是「正文 → 文件」（{@link com.agenthub.runtime.application.TrialTimelineWriter}），
     * 生成了文件时末尾正是文件行；此时若收口帧再带一次同文，回放会把同一位参与者的相邻正文
     * 合并，刷新后答案变成两遍——中栏与对话页都会重复。
     */
    @Test
    void resumeCloseMarkerCarriesNoTextAfterFile() {
        ParticipantView implement = ParticipantView.agent(
                "p-1-game_team-game_implement", "游戏实现", "game_implement", 1);
        TrialTurn turn = turn("按你选的单页写出了可玩版本");
        turn.setFiles(List.of(new GeneratedFile("tic-tac-toe.html", 8600,
                "p-1-game_team-game_implement", "游戏实现")));
        ChildOutcome outcome = ChildOutcome.ok(
                        intent("game_implement", "路由后串行 2/2 · 游戏实现（game_implement）"),
                        List.of(), turn)
                .withParticipant(implement);
        when(router.resumeSerial(nullable(AgentDef.class), nullable(MaRunSpec.class), any(), anyString(),
                anyLong(), anyLong(), nullable(TrialProgress.class)))
                .thenReturn(List.of(outcome));

        List<RunEvent> written = resumer.resumeWaiting(session, askWaitingState(), "HTML/CSS/JavaScript 单页", null)
                .orElseThrow()
                .events();

        // 正文只在成员分段里出现一次
        assertEquals(1, written.stream()
                        .filter((item) -> EventType.ASSISTANT.code().equals(item.getEventType()))
                        .filter((item) -> "按你选的单页写出了可玩版本".equals(item.getSummary()))
                        .count(),
                "整轮正文不得重复落库：" + summaries(written));
        // 末尾仍是助手事件（回放据此收口），但它是空正文的收口帧
        RunEvent last = written.get(written.size() - 1);
        assertEquals(EventType.ASSISTANT.code(), last.getEventType(), "末尾必须是助手收口帧：" + summaries(written));
        String tail = last.getSummary() == null ? "" : last.getSummary();
        assertTrue(tail.isBlank(), "收口帧不得重复正文，实际=" + tail);
    }

    /**
     * 续跑中途抛错：已答复的选择保持不动，本轮按失败返回给调用方收口。
     *
     * <p>回归 trial-761：续跑异常时若直接抛出，调用方拿不到已写事件，
     * 库里只剩询问卡，刷新后后半段整段消失。
     */
    @Test
    void resumeFailureReportsFailureAndKeepsAnsweredChoice() {
        when(router.resumeSerial(nullable(AgentDef.class), nullable(MaRunSpec.class), any(), anyString(),
                anyLong(), anyLong(), nullable(TrialProgress.class)))
                .thenThrow(new TrialFailure("检查不通过后，交付者修复未完成：撞限：max_rounds（超过 8 轮）"));

        MaReplyResumer.Resumed resumed = resumer.resumeWaiting(session, askWaitingState(),
                "HTML/CSS/JavaScript 单页", null).orElseThrow();

        assertTrue(resumed.failed(), "续跑失败必须显式报失败，不能按成功收尾");
        assertTrue(resumed.failure().contains("修复未完成"), "失败说明要能看出卡在哪：" + resumed.failure());
        RunEvent replied = resumed.events().stream()
                .filter(item -> EventType.CHOICE.code().equals(item.getEventType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("已答复的选择事件不能被撤回：" + summaries(resumed.events())));
        String payload = replied.getContentText() == null ? "" : replied.getContentText();
        assertTrue(payload.contains("\"reply\":\"HTML/CSS/JavaScript 单页\""),
                "答复回执必须原样保留，刷新后才能仍看到已选语言：" + payload);
    }

    /**
     * 补课失败提前终止：已跑完的成员照样落库，本轮按失败返回，不补空正文收口帧。
     */
    @Test
    void stoppedSequenceStillWritesOutcomesAndReportsFailure() {
        ChildOutcome design = ChildOutcome.ok(
                        intent("game_play_design", "路由后串行 1/4 · 游戏玩法设计（game_play_design）"),
                        List.of(), turn("玩法设计完成"))
                .withParticipant(ParticipantView.agent("p-1-game_team-game_play_design",
                        "游戏玩法设计", "game_play_design", 1));
        ChildOutcome rework = ChildOutcome.failed(
                        intent("game_implement", "交回游戏实现补课（game_implement）"),
                        "撞限：max_rounds（超过 8 轮）")
                .withParticipant(ParticipantView.agent("p-1-game_team-game_implement",
                        "游戏实现", "game_implement", 1));
        when(router.resumeSerial(nullable(AgentDef.class), nullable(MaRunSpec.class), any(), anyString(),
                anyLong(), anyLong(), nullable(TrialProgress.class)))
                .thenReturn(List.of(design, rework));
        // 续跑入口会开这条旁路；这里手动按「补课撞限」收口
        MaRoundOutcomeJournal.begin(0);
        MaRoundOutcomeJournal.stop("检查不通过后，交付者修复未完成：撞限：max_rounds（超过 8 轮）");

        MaReplyResumer.Resumed resumed = resumer.resumeWaiting(session, askWaitingState(),
                "HTML/CSS/JavaScript 单页", null).orElseThrow();

        assertTrue(resumed.failed(), "提前终止必须报失败");
        assertTrue(resumed.events().stream().anyMatch(item ->
                        EventType.PARTICIPANT.code().equals(item.getEventType())
                                && "游戏玩法设计".equals(item.getSummary())),
                "补课之前跑完的成员必须落库：" + summaries(resumed.events()));
        assertTrue(resumed.events().stream().anyMatch(item ->
                        EventType.SYSTEM.code().equals(item.getEventType())
                                && item.getSummary() != null && item.getSummary().contains("子 Agent 失败")),
                "补课失败要落成可见失败段：" + summaries(resumed.events()));
        RunEvent last = resumed.events().get(resumed.events().size() - 1);
        boolean blankAssistant = EventType.ASSISTANT.code().equals(last.getEventType())
                && (last.getSummary() == null || last.getSummary().isBlank());
        assertFalse(blankAssistant, "失败轮不补空正文收口帧，收口交给 ERROR：" + last.getEventType());
    }

    /**
     * 续跑的判定短句与判定思考必须随成员段落库，位置在交卷成员之后、下一位身份行之前。
     *
     * <p>手测现象：直播里「存在严重偏离，交回游戏玩法设计」下面有判定思考，
     * 从历史打开 / 回放这一轮时短句与思考都不见了。根因是续跑把成员结果还原成分段时
     * 漏带 {@code mainNote}：直播由 {@code emitMainNote} 推过，落库只剩成员正文。
     * 锁：续跑事件里必须有方案主身份行 + 短句 + 判定思考，且排在下一位开始之前。
     */
    @Test
    void resumeWritesMainNoteWithJudgmentThinking() {
        MaMainNote note = new MaMainNote("p-1-game_team-main-game_play_design-1", "游戏研发团队",
                "无严重偏离，交给游戏实现", "设计稿针对五子棋，验收项齐全，可以交实现。");
        ChildOutcome design = ChildOutcome.ok(
                        intent("game_play_design", "路由后串行 2/4 · 游戏玩法设计（game_play_design）"),
                        List.of(), turn("玩法设计完成"))
                .withParticipant(ParticipantView.agent("p-1-game_team-game_play_design",
                        "游戏玩法设计", "game_play_design", 1))
                .withMainNote(note);
        ChildOutcome implement = ChildOutcome.ok(
                        intent("game_implement", "路由后串行 3/4 · 游戏实现（game_implement）"),
                        List.of(), turn("实现完成"))
                .withParticipant(ParticipantView.agent("p-1-game_team-game_implement",
                        "游戏实现", "game_implement", 1));
        when(router.resumeSerial(nullable(AgentDef.class), nullable(MaRunSpec.class), any(), anyString(),
                anyLong(), anyLong(), nullable(TrialProgress.class)))
                .thenReturn(List.of(design, implement));

        List<RunEvent> written = resumer.resumeWaiting(session, askWaitingState(), "HTML/CSS/JavaScript 单页", null)
                .orElseThrow()
                .events();

        int noteAt = indexOf(written, EventType.ROUTE, note.line());
        assertTrue(noteAt >= 0, "续跑必须把判定短句落库：" + summaries(written));
        int implementAt = indexOfParticipant(written, "游戏实现");
        assertTrue(implementAt > noteAt, "短句必须排在下一位开始之前：" + summaries(written));
        assertTrue(written.stream().anyMatch(item -> EventType.REASONING.code().equals(item.getEventType())
                        && note.reasoning().equals(item.getSummary())),
                "判定思考必须跟着短句落库，否则回放只剩短句：" + summaries(written));
        int speakerAt = noteAt - 1;
        String speaker = written.get(speakerAt).getContentText() == null ? "" : written.get(speakerAt).getContentText();
        assertEquals(EventType.PARTICIPANT.code(), written.get(speakerAt).getEventType(),
                "短句前面必须是一条身份行：" + summaries(written));
        assertTrue(speaker.contains("\"kind\":\"scheme-main\"") && speaker.contains(note.participantId()),
                "短句必须署名方案主，思考才挂得上：" + speaker);
    }

    /**
     * 停等时补写已跑完成员：判定短句与判定思考同样要进事件。
     *
     * <p>停等发生在请求线程里，此时整轮还没落库，已完成成员靠这份快照补写。
     * 快照里漏存 {@code mainNote} 时，这一步之后停等的轮次在刷新 / 回放里同样丢短句与思考。
     */
    @Test
    void pauseWritesMainNoteForDoneMembers() {
        MaMainNote note = new MaMainNote("p-1-game_team-main-game_play_design-1", "游戏研发团队",
                "存在严重偏离，交回游戏玩法设计", "交付物与他人负责的模块重复，需要交回重做。");
        MaPauseSnapshot state = askWaitingState();
        // 根层停等：不补入口卡（本用例只关心已完成成员的判定短句是否补写）
        state.setDepth(0);
        MaPauseMember done = new MaPauseMember();
        done.setRouteKey("game_play_design");
        done.setParticipantId("p-1-game_team-game_play_design");
        done.setParticipantName("游戏玩法设计");
        done.setParticipantKind("agent");
        done.setParticipantDepth(1);
        done.setRouteLine("路由后串行 2/4 · 游戏玩法设计（game_play_design）");
        done.setTurn(turn("玩法设计完成"));
        done.setAnswer("玩法设计完成");
        done.setMainNote(note);
        state.getDone().add(done);

        List<RunEvent> written = new java.util.ArrayList<>();
        resumer.pauseRun(session.getId(), state, 1, written);

        int noteAt = indexOf(written, EventType.ROUTE, note.line());
        assertTrue(noteAt >= 0, "停等补写必须带上判定短句：" + summaries(written));
        assertTrue(written.stream().anyMatch(item -> EventType.REASONING.code().equals(item.getEventType())
                        && note.reasoning().equals(item.getSummary())),
                "停等补写必须带上判定思考：" + summaries(written));
    }

    /**
     * 事件里某条路由行的下标。
     *
     * @param events 已写事件
     * @param type   事件类型
     * @param text   摘要原文
     * @return 下标；没有时 -1
     */
    private static int indexOf(List<RunEvent> events, EventType type, String text) {
        for (int i = 0; i < events.size(); i++) {
            RunEvent event = events.get(i);
            if (type.code().equals(event.getEventType()) && text.equals(event.getSummary())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 某位参与者的开始行下标。
     *
     * @param events 已写事件
     * @param name   参与者展示名
     * @return 下标；没有时 -1
     */
    private static int indexOfParticipant(List<RunEvent> events, String name) {
        for (int i = 0; i < events.size(); i++) {
            RunEvent event = events.get(i);
            if (EventType.PARTICIPANT.code().equals(event.getEventType()) && name.equals(event.getSummary())) {
                return i;
            }
        }
        return -1;
    }

    /** 停在「只负责询问」的成员上，计划里还有实现者：答复后应交接。 */
    private static MaPauseSnapshot askWaitingState() {
        MaPauseSnapshot state = nestedState();
        AgentChoice choice = AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("html", "HTML/CSS/JavaScript 单页"),
                        new AgentChoice.Option("py", "Python 桌面版")));
        state.setChoice(choice);
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_ask_language");
        paused.setParticipantId("p-1-game_team-game_ask_language");
        paused.setParticipantName("询问实现语言");
        paused.setParticipantKind("agent");
        paused.setParticipantDepth(1);
        state.setPausedMember(paused);
        MaPauseMember remaining = new MaPauseMember();
        remaining.setRouteKey("game_implement");
        remaining.setParticipantName("游戏实现");
        state.getRemaining().add(remaining);
        return state;
    }

    /** 一层嵌套的停等快照：被停住的是第一位成员，剩余成员由 resumeSerial 返回。 */
    private static MaPauseSnapshot nestedState() {        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setMaDefId(9L);
        state.setSchemeName("游戏研发团队");
        state.setTemplate("ROUTER_THEN_SEQUENCE");
        state.setDepth(1);
        state.setParentKey("game_team");
        state.setUserText("帮我做个2048小游戏");
        state.setModelUser("帮我做个2048小游戏");
        return state;
    }

    /** 只用于取 routeLine 的意图；recovery 不应再从它重算身份。 */
    private static RoutedIntent intent(String routeKey, String routeLine) {
        return new RoutedIntent(null, routeKey, "固定串行", routeLine);
    }

    private static TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }

    /** 构造一条落库事件；类型、序号、摘要与正文都取自调用参数。 */
    private static RunEvent event(int seq, EventType type, String summary, String content) {
        RunEvent event = new RunEvent();
        event.setSeq(seq);
        event.setEventType(type.code());
        event.setSummary(summary);
        event.setContentText(content);
        return event;
    }

    private static List<String> summaries(List<RunEvent> events) {
        return events.stream().map(RunEvent::getSummary).toList();
    }
}
