package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.runtime.api.dto.MessageResp;
import com.agenthub.runtime.application.session.SessionTitleGeneratorAppService;
import com.agenthub.runtime.application.session.StaleRunCloser;
import com.agenthub.runtime.application.session.TrialMessageIdempotency;
import com.agenthub.runtime.application.workflowaccess.WorkflowReplyResumer;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EntryChannel;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.RunStatus;
import com.agenthub.runtime.domain.model.TrialIdemGuard;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import com.agenthub.runtime.infra.agentscope.VisionOcrExecutor;
import com.agenthub.runtime.infra.storage.TrialUserFileStorage;
import com.agenthub.runtime.infra.storage.TrialUserImageStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 方案停等：点选和输入框对同一次回复走同一处分派。所属域：runtime。
 *
 * <p>覆盖停止、继续等待、只选定交付方式、按答复继续。自填被判为等待下一条时，与点选一样继续等待。
 * 不起服务，不出站模型。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MaWaitReplyAppServiceTest {

    private static final long SESSION_ID = 81L;
    private static final long USER_ID = 100L;

    @Mock
    private RunSessionRepository sessions;
    @Mock
    private RunEventRepository events;
    @Mock
    private AgentDefRepository agents;
    @Mock
    private TrialAccess access;
    @Mock
    private TrialBindingLoader loader;
    @Mock
    private ReActTrialExecutor react;
    @Mock
    private RouterTrialExecutor router;
    @Mock
    private PlanTrialExecutor planRunner;
    @Mock
    private TrialEventWriter writer;
    @Mock
    private TrialFlight flight;
    @Mock
    private OperatorContext operatorContext;
    @Mock
    private OperLogWriter operLogWriter;
    @Mock
    private TrialObsHooks obs;
    @Mock
    private TrialMemoryCoordinator memory;
    @Mock
    private VisionOcrExecutor vision;
    @Mock
    private SessionTitleGeneratorAppService titleGenerator;
    @Mock
    private MaTrialSpecLoader maSpecs;
    @Mock
    private TrialMessageIdempotency idempotency;
    @Mock
    private ReceptionSchemeResolver reception;
    @Mock
    private WorkflowReplyResumer workflowReplies;
    @Mock
    private MaReplyResumer maReplies;

    private RunSession session;
    private TrialRunAppService service;
    private MaPauseSnapshot state;

    @BeforeEach
    void setUp() {
        service = new TrialRunAppService(sessions, events, agents, access, loader, react, router, planRunner,
                new PlanPendingRegistry(), new ChildPlanApprovalRegistry(), writer, flight, operatorContext,
                operLogWriter, obs, memory, new TrialLiveBuffer(), vision, titleGenerator, maSpecs, idempotency,
                reception, new WorkbenchRouteForceRegistry(), org.mockito.Mockito.mock(StaleRunCloser.class),
                org.mockito.Mockito.mock(TrialUserImageStorage.class),
                org.mockito.Mockito.mock(TrialUserFileStorage.class),
                org.mockito.Mockito.mock(TrialAttachmentReader.class),
                org.mockito.Mockito.mock(EntryPreprocess.class),
                workflowReplies, maReplies);
        session = new RunSession();
        session.setId(SESSION_ID);
        session.setUserId(USER_ID);
        session.setMaDefId(9L);
        session.setEntryChannel(EntryChannel.WORKBENCH.name());
        session.setStatus(RunStatus.RUNNING.name());
        session.setMessageCount(0);
        state = waitingState();
        lenient().when(access.require(SESSION_ID)).thenReturn(session);
        lenient().when(flight.tryStart(SESSION_ID)).thenReturn(true);
        lenient().when(events.nextSeq(SESSION_ID)).thenReturn(5);
        lenient().when(operatorContext.requireUserId()).thenReturn(USER_ID);
        lenient().when(idempotency.begin(anyLong(), any(), any(), any())).thenReturn(TrialIdemGuard.none());
        lenient().when(maSpecs.resolve(any(), any())).thenReturn(schemeSpec());
        lenient().when(maReplies.waitingRun(SESSION_ID)).thenReturn(Optional.of(state));
        lenient().when(workflowReplies.waitingRun(SESSION_ID)).thenReturn(Optional.empty());
        lenient().when(writer.append(anyLong(), anyInt(), any(), nullable(String.class),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3)));
        lenient().when(writer.append(anyLong(), anyInt(), any(), nullable(String.class),
                nullable(String.class), nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3)));
    }

    /** 点选「先停在这里」：走 hold 收口，不续跑。 */
    @Test
    void clickHoldStopsWithoutResume() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.HOLD);
        when(maReplies.stopWaitingAsReply(SESSION_ID, USER_ID, "先停在这里"))
                .thenReturn(Optional.of(resumed("已先停在这里")));

        MessageResp resp = service.choose(SESSION_ID, "hold", null);

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        verify(maReplies).stopWaitingAsReply(SESSION_ID, USER_ID, "先停在这里");
        verify(maReplies, never()).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
        verify(maReplies, never()).awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** 点选承诺下一条：继续等待，不续跑。 */
    @Test
    void clickWaitKeepsWaiting() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.WAIT);
        when(maReplies.awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(resumed("下一条再给")));

        MessageResp resp = service.choose(SESSION_ID, "later", null);

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        verify(maReplies).awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class));
        verify(maReplies, never()).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** 点选只选定交付方式：打标后续跑，不停等。 */
    @Test
    void clickRoundMarksDeliveryAndResumes() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.ROUND);
        when(maReplies.resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(resumed("按本轮交付继续")));

        MessageResp resp = service.choose(SESSION_ID, "channel", null);

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        assertTrue(state.isUseRoundDelivery());
        verify(maReplies).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
        verify(maReplies, never()).awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** 点选普通选项：按答复继续。 */
    @Test
    void clickAnswerResumes() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.ANSWER);
        when(maReplies.resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(resumed("按你选的继续")));

        MessageResp resp = service.choose(SESSION_ID, "html", null);

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        assertFalse(state.isUseRoundDelivery());
        verify(maReplies).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** 输入框明确停止：结束本轮，不续跑。 */
    @Test
    void typedStopEndsTurn() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.STOP);
        when(maReplies.stopWaitingAsUserStop(SESSION_ID, USER_ID, "不做了，停止吧"))
                .thenReturn(Optional.of(resumed("已停止")));

        MessageResp resp = service.send(SESSION_ID, "不做了，停止吧");

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        verify(maReplies).stopWaitingAsUserStop(SESSION_ID, USER_ID, "不做了，停止吧");
        verify(maReplies, never()).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** 输入框原样说出已列的「下一条再给」：与点选同口径，继续等待。 */
    @Test
    void typedListedWaitKeepsWaiting() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.WAIT);
        when(maReplies.awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(resumed("下一条再给")));

        MessageResp resp = service.send(SESSION_ID, "下一条再给");

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        verify(maReplies).awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class));
        verify(maReplies, never()).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** 输入框只选定交付方式：打标后续跑。 */
    @Test
    void typedRoundMarksDeliveryAndResumes() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.ROUND);
        when(maReplies.resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(resumed("按本轮交付继续")));

        MessageResp resp = service.send(SESSION_ID, "选一种交付方式");

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        assertTrue(state.isUseRoundDelivery());
        verify(maReplies).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** 输入框按答复继续。 */
    @Test
    void typedAnswerResumes() {
        when(maReplies.replyIntent(any(), any(), anyString(), anyString()))
                .thenReturn(MaReplyResumer.ReplyIntent.ANSWER);
        when(maReplies.resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(resumed("按答复继续")));

        MessageResp resp = service.send(SESSION_ID, "用 HTML 实现");

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        verify(maReplies).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
        verify(maReplies, never()).awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /**
     * 输入框自填且原文不等于已列选项：replyIntent 判为等待下一条时，留下回执并继续等待，不续跑。
     */
    @Test
    void typedWaitKeepsWaitingWithoutResume() {
        when(maReplies.replyIntent(session, state, "", "附件我回头再贴"))
                .thenReturn(MaReplyResumer.ReplyIntent.WAIT);
        when(maReplies.awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(resumed("等你补充内容后继续")));

        MessageResp resp = service.send(SESSION_ID, "附件我回头再贴");

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        verify(maReplies).replyIntent(session, state, "", "附件我回头再贴");
        verify(maReplies).awaitAnswerContent(any(), any(), anyString(), nullable(TrialProgress.class));
        verify(maReplies, never()).resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class));
    }

    /** @return 业务方案执行来源，试跑页也按计划停等 */
    private static MaRunSpec schemeSpec() {
        AgentRuntimeConfig runtime = AgentRuntimeConfig.parse(
                "{\"maTemplate\":\"ROUTER_THEN_SEQUENCE\"}", "ROUTER");
        return new MaRunSpec(9L, "ma_game_team", "游戏研发团队",
                AgentRuntimeConfig.TEMPLATE_ROUTER_THEN_SEQUENCE, runtime, List.of(), null, 9L, false);
    }

    /** @return 等待中的方案询问 */
    private static MaPauseSnapshot waitingState() {
        MaPauseSnapshot snapshot = new MaPauseSnapshot();
        snapshot.setMaDefId(9L);
        snapshot.setSchemeName("游戏研发团队");
        snapshot.setChoice(AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("html", "HTML/CSS/JavaScript 单页"),
                        new AgentChoice.Option("py", "Python 桌面版"),
                        new AgentChoice.Option("later", "下一条再给"),
                        new AgentChoice.Option("channel", "选一种交付方式"),
                        new AgentChoice.Option("hold", "先停在这里"))));
        return snapshot;
    }

    private static MaReplyResumer.Resumed resumed(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return new MaReplyResumer.Resumed(turn, List.of(event(6, EventType.ASSISTANT, text)));
    }

    private static RunEvent event(int seq, EventType type, String summary) {
        RunEvent event = new RunEvent();
        event.setSeq(seq);
        event.setEventType(type.code());
        event.setSummary(summary);
        return event;
    }
}
