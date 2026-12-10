package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.model.MaDef;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.runtime.application.router.MaWaitStopJudge;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.repository.MaRunWaitRepository;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 嵌套方案停等的事件补写顺序。所属域：runtime 的测试。
 *
 * <p>为什么这条顺序是硬约束：CHOICE 事件本身不带参与者身份，前端靠「它前面最后一条
 * 路由行」认人。补写必须排在成员段<b>之前</b>（成员卡才能认父），而「正在等待」的
 * CHOICE 必须排在成员段<b>之后</b>（否则会挂到入口 / 方案卡上）。
 *
 * <p>同时验证：入口卡按默认接待方案反查回来的 id 补写（{@code gw-ma-3}），
 * 方案卡 id 与直播同一算法（{@code p-0-root-game_team}）。
 */
class MaReplyResumerNestedPauseTest {

    private MaReplyResumer resumer;

    @BeforeEach
    void setUp() {
        TrialEventWriter writer = writerStub();

        ReceptionSchemeResolver reception = mock(ReceptionSchemeResolver.class);
        when(reception.snapshot()).thenReturn(new ReceptionSchemeResolver.Snapshot(entry(), List.of(), true,
                null, null));

        resumer = new MaReplyResumer(mock(MaRunWaitRepository.class), writer, mock(RunEventRepository.class),
                mock(RouterTrialExecutor.class), mock(MaTrialSpecLoader.class), mock(AgentDefRepository.class),
                reception, mock(MaWaitStopJudge.class));
    }

    /**
     * 落库入口桩：按调用参数回填序号 / 类型 / 摘要，断言只看「写了哪些帧、先后如何」。
     *
     * @return 已接好两条重载的写入器
     */
    private static TrialEventWriter writerStub() {
        TrialEventWriter writer = mock(TrialEventWriter.class);
        when(writer.append(anyLong(), anyInt(), any(), anyString(), nullable(String.class),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3)));
        when(writer.append(anyLong(), anyInt(), any(), anyString(),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3)));
        return writer;
    }

    /**
     * 首轮停等：入口 → 方案 → 成员段 → CHOICE，顺序不可颠倒。
     */
    @Test
    void nestedPauseWritesGatewayAndSchemeBeforeMembersThenChoice() {
        List<RunEvent> written = new ArrayList<>();

        resumer.pauseRun(51L, nestedState(), 10, written);

        List<String> summaries = written.stream().map(RunEvent::getSummary).toList();
        int gateway = indexOfType(written, EventType.PARTICIPANT, "智能网关");
        int scheme = indexOfType(written, EventType.PARTICIPANT, "游戏研发团队");
        int member = indexOfType(written, EventType.PARTICIPANT, "游戏语言确认");
        int choice = indexOfType(written, EventType.CHOICE, null);

        assertTrue(gateway >= 0, "必须补写入口卡：" + summaries);
        assertTrue(scheme > gateway, "方案卡必须排在入口之后：" + summaries);
        assertTrue(member > scheme, "成员段必须排在方案卡之后，否则成员卡认不到父：" + summaries);
        assertTrue(choice > member, "等待中的 CHOICE 必须排在成员段之后，否则会挂错卡：" + summaries);
    }

    /**
     * 入口判定推理必须落在入口卡之后、方案卡之前，刷新后入口卡才有思考可展开。
     */
    @Test
    void nestedPauseWritesEntryReasoningBetweenGatewayAndScheme() {
        MaPauseSnapshot state = nestedState();
        state.setEntryReasoning("入口识别：用户要做五子棋，交给游戏研发团队。");
        List<RunEvent> written = new ArrayList<>();

        resumer.pauseRun(51L, state, 10, written);

        int gateway = indexOfType(written, EventType.PARTICIPANT, "智能网关");
        int entryThinking = indexOfType(written, EventType.REASONING,
                "入口识别：用户要做五子棋，交给游戏研发团队。");
        int scheme = indexOfType(written, EventType.PARTICIPANT, "游戏研发团队");

        assertTrue(gateway >= 0, "入口卡必须存在");
        assertTrue(entryThinking > gateway, "入口推理必须排在入口卡之后");
        assertTrue(scheme > entryThinking, "入口推理必须排在方案卡之前，否则会被认成方案主规划思考");
    }

    /**
     * 重复停等（已有已写键）：不再补入口 / 方案卡，避免同一轮出现两张方案卡。
     */
    @Test
    void repeatedPauseDoesNotRewriteCards() {
        MaPauseSnapshot state = nestedState();
        state.setPreWrittenKeys(new java.util.LinkedHashSet<>(List.of("game_ask_language")));
        List<RunEvent> written = new ArrayList<>();

        resumer.pauseRun(51L, state, 20, written);

        assertEquals(-1, indexOfType(written, EventType.PARTICIPANT, "智能网关"));
        assertEquals(-1, indexOfType(written, EventType.PARTICIPANT, "游戏研发团队"));
    }

    /**
     * 重检后的已跑完检查必须按新访次补写身份行和路由行：
     * 它的 routeKey 在上一张停等卡里已经进过 writtenKeys，不能再退化成 turnOnly
     * 追加到旧卡。只有写出「重新检查 · …」这一行，前端才会另起一张结论卡。
     */
    @Test
    void checkRetryDoneMemberWritesNewRowEvenWhenKeyWasPreWritten() {
        MaPauseSnapshot state = nestedState();
        MaPauseMember check = new MaPauseMember();
        check.setRouteKey("game_experience_check");
        check.setParticipantId("p-1-game_team-game_experience_check");
        check.setParticipantName("体验检查");
        check.setParticipantKind("agent");
        check.setParticipantDepth(1);
        check.setRouteLine("重新检查 · 体验检查");
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText("通过：落子声音已接入，交互正常。");
        turn.setMemberConclusion("通过：落子声音已接入，交互正常。");
        check.setTurn(turn);
        state.setDone(List.of(check));
        state.setSeedDoneSize(0);
        state.setPreWrittenKeys(new java.util.LinkedHashSet<>(List.of("game_experience_check")));
        List<RunEvent> written = new ArrayList<>();

        resumer.pauseRun(51L, state, 20, written);

        assertTrue(indexOfType(written, EventType.PARTICIPANT, "体验检查") >= 0,
                "重检的检查卡必须重新写身份行：" + written);
        assertTrue(indexOfType(written, EventType.ROUTE, "重新检查 · 体验检查") >= 0,
                "重检必须写新的机械路由行：" + written);
    }

    /**
     * 调用方已按直播顺序补写整轮过程：停等落库只补等待行、等待态选项与收口。
     *
     * <p>若这里再把成员段写一遍，同一位成员会出现两张卡（刷新后正文也重复）。
     */
    @Test
    void pauseRunSkipsMemberSegmentsWhenTimelineAlreadyWritten() {
        List<RunEvent> written = new ArrayList<>();

        resumer.pauseRun(51L, nestedState(), 30, written, true);

        assertEquals(-1, indexOfType(written, EventType.PARTICIPANT, "智能网关"),
                "入口卡已由过程补写落库，不能写第二遍：" + written);
        assertEquals(-1, indexOfType(written, EventType.PARTICIPANT, "游戏语言确认"),
                "成员段已由过程补写落库，不能写第二遍：" + written);
        assertTrue(indexOfType(written, EventType.CHOICE, null) >= 0,
                "等待态选项仍必须由停等落库写：" + written);
        assertEquals(EventType.ASSISTANT.code(), written.get(written.size() - 1).getEventType(),
                "收尾必须落一条空正文助手事件，回放才知道这一轮写完了");
    }

    /**
     * 先按直播顺序补写整轮过程，再停等落库：两次访次各只出现一次。
     *
     * <p>锁住「补写 + 停等」两步拼起来的真实调用顺序（首跑与续跑两处停等都这么调）。
     * 少补一半，刷新回放只剩停等那一步；多补一半，同一位成员会出现两张卡、正文写两遍。
     */
    @Test
    void timelinePersistThenPauseKeepsEveryVisitExactlyOnce() {
        TrialEventWriter writer = writerStub();
        RunEventRepository events = mock(RunEventRepository.class);
        java.util.concurrent.atomic.AtomicInteger nextSeq = new java.util.concurrent.atomic.AtomicInteger(10);
        when(events.nextSeq(anyLong())).thenAnswer(invocation -> nextSeq.getAndIncrement());
        TrialLiveBuffer live = new TrialLiveBuffer();
        MaReplyResumer liveResumer = new MaReplyResumer(mock(MaRunWaitRepository.class), writer, events,
                mock(RouterTrialExecutor.class), mock(MaTrialSpecLoader.class), mock(AgentDefRepository.class),
                mock(ReceptionSchemeResolver.class), mock(MaWaitStopJudge.class), null, live);

        live.begin(51L, 1, "只要游戏玩法设计写一段井字棋规则");
        TrialLiveBuffer.Recorder recorder = live.recorder(51L);
        ParticipantView design = ParticipantView.agent(
                "p-1-game_team-game_play_design", "游戏玩法设计", "game_play_design", 1);
        ParticipantView check = ParticipantView.agent(
                "p-1-game_team-game_experience_check", "游戏体验检查", "game_experience_check", 1);
        // 首次上场：规则稿
        recorder.beginParticipant(design);
        recorder.route("本轮计划 1/2 · 游戏玩法设计（game_play_design）");
        recorder.assistant("第一版规则稿");
        recorder.endParticipant(design, "done", "");
        // 检查不通过，交回后第二次上场
        recorder.beginParticipant(check);
        recorder.assistant("不通过：缺终局重开路径");
        recorder.endParticipant(check, "done", "");
        recorder.beginParticipant(design);
        recorder.route("未通过检查，交回游戏玩法设计");
        recorder.assistant("补齐缺口后的规则稿");
        recorder.endParticipant(design, "done", "");
        recorder.choice(AgentChoice.of("检查仍未通过，是否交回玩法设计继续修？", List.of(
                new AgentChoice.Option("fix", "交回玩法设计继续修"),
                new AgentChoice.Option("hold", "先停在这里"))).awaiting());

        List<RunEvent> written = new ArrayList<>();
        int seq = new TrialFailureRecorder(live, events, writer).persistBeforePause(51L, written);
        int designRows = countOf(written, EventType.PARTICIPANT, "游戏玩法设计");
        assertTrue(designRows >= 2, "两次访次的身份行都要落库：" + written);

        liveResumer.pauseRun(51L, nestedState(), seq, written, true);

        assertEquals(designRows, countOf(written, EventType.PARTICIPANT, "游戏玩法设计"),
                "停等落库不能再补一遍成员身份行，否则同一张卡出现两遍");
        assertEquals(1, countOf(written, EventType.ASSISTANT, "第一版规则稿"), "首次上场的正文只写一次");
        assertEquals(1, countOf(written, EventType.ASSISTANT, "补齐缺口后的规则稿"), "交回后再上场的正文只写一次");
        assertEquals(1, written.stream().filter(row -> EventType.CHOICE.code().equals(row.getEventType())).count(),
                "等待态选项只由停等落库写一张（补写阶段已跳过直播副本）");
        assertEquals(EventType.ASSISTANT.code(), written.get(written.size() - 1).getEventType(),
                "末尾必须是空正文收口，回放才知道这一轮写完了");
    }

    /** @return 指定类型与摘要（子串）在已写事件里的条数 */
    private static int countOf(List<RunEvent> rows, EventType type, String summary) {
        return (int) rows.stream()
                .filter(row -> type.code().equals(row.getEventType()))
                .filter(row -> row.getSummary() != null && row.getSummary().contains(summary))
                .count();
    }

    /** 默认接待方案：id=3 名称即入口卡展示名。 */
    private static MaDef entry() {
        MaDef def = new MaDef();
        def.setId(3L);
        def.setName("智能网关");
        return def;
    }

    /** 一层嵌套的停等快照：一位已完成，一位正在询问。 */
    private static MaPauseSnapshot nestedState() {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setMaDefId(9L);
        state.setSchemeName("游戏研发团队");
        state.setTemplate("ROUTER_THEN_SEQUENCE");
        state.setDepth(1);
        state.setParentKey("game_team");
        state.setUserText("帮我做个2048小游戏");
        state.setModelUser("帮我做个2048小游戏");
        state.setChoice(AgentChoice.of("用哪种语言实现？", List.of(
                new AgentChoice.Option("java", "Java"),
                new AgentChoice.Option("ts", "TypeScript"))));
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_ask_language");
        paused.setParticipantId("p-1-game_team-game_ask_language");
        paused.setParticipantName("游戏语言确认");
        paused.setParticipantKind("agent");
        paused.setParticipantDepth(1);
        paused.setRouteLine("路由到 游戏语言确认（game_ask_language）");
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText("请问用哪种语言实现？");
        paused.setTurn(turn);
        state.setPausedMember(paused);
        return state;
    }

    /** 构造一条落库事件；类型、序号与摘要都取自调用参数。 */
    private static RunEvent event(int seq, EventType type, String summary) {
        RunEvent event = new RunEvent();
        event.setSeq(seq);
        event.setEventType(type.code());
        event.setSummary(summary);
        return event;
    }

    /**
     * 找第 index 条指定类型的事件；summary 非空时还要求摘要一致。
     *
     * @return 下标；没有时 -1
     */
    private static int indexOfType(List<RunEvent> events, EventType type, String summary) {
        for (int i = 0; i < events.size(); i++) {
            RunEvent one = events.get(i);
            if (!type.code().equals(one.getEventType())) {
                continue;
            }
            if (summary == null || summary.equals(one.getSummary())) {
                return i;
            }
        }
        return -1;
    }
}
