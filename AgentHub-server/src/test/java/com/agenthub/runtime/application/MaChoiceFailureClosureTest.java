package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.runtime.api.dto.MessageResp;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.RunStatus;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 方案点选续跑的失败收口与观测。所属域：runtime。
 *
 * <p>锁定 trial-761 的两个缺口：
 * <ol>
 *   <li>续跑失败时不能按成功收尾：必须走现有 fail(...) 写 ERROR 事件、累加轮次、留错误摘要，
 *       不能留一个 message_count 不变的 RUNNING 空壳；</li>
 *   <li>续跑必须开自己的 trace：没有 obs.begin 时 RouteSpan 全部丢弃，调用追踪里整段消失。</li>
 * </ol>
 * 这里只测编排与落库口径，成员过程由 {@link MaReplyResumer} 在入口统一写，不连库、不出站模型。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MaChoiceFailureClosureTest {

    private static final long SESSION_ID = 61L;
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
    private MaReplyResumer maReplies;

    private RunSession session;
    private TrialRunAppService service;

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
                org.mockito.Mockito.mock(WorkflowReplyResumer.class), maReplies);
        session = new RunSession();
        session.setId(SESSION_ID);
        session.setUserId(USER_ID);
        session.setStatus(RunStatus.RUNNING.name());
        session.setMessageCount(0);
        lenient().when(access.require(SESSION_ID)).thenReturn(session);
        lenient().when(flight.tryStart(SESSION_ID)).thenReturn(true);
        lenient().when(events.nextSeq(SESSION_ID)).thenReturn(5);
        lenient().when(operatorContext.requireUserId()).thenReturn(USER_ID);
        // 落库入口按调用参数回填类型与摘要，断言只关心「写了哪条收口」
        lenient().when(writer.append(anyLong(), anyInt(), any(), nullable(String.class),
                nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3)));
        lenient().when(writer.append(anyLong(), anyInt(), any(), nullable(String.class),
                nullable(String.class), nullable(Integer.class), nullable(Integer.class)))
                .thenAnswer(invocation -> event(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3)));
    }

    /**
     * 续跑失败：已产生的成员事件随本轮一起留下，另写 ERROR 收口并记账。
     */
    @Test
    void maChoiceFailureWritesErrorClosureAndKeepsProducedEvents() {
        String reason = "检查不通过后，交付者修复未完成：撞限：max_rounds（超过 8 轮）";
        when(maReplies.waitingRun(SESSION_ID)).thenReturn(Optional.of(waitingState()));
        when(maReplies.resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(new MaReplyResumer.Resumed(turn(reason),
                        List.of(event(6, EventType.PARTICIPANT, "游戏实现"),
                                event(7, EventType.ASSISTANT, "已写出可运行的页面")),
                        reason)));

        MessageResp resp = service.choose(SESSION_ID, "html", null);

        assertEquals(RunStatus.FAILED.name(), resp.getStatus(), "续跑失败必须收成 FAILED，不能按成功收尾");
        assertNotNull(resp.getErrorSummary(), "失败必须留错误摘要");
        assertTrue(resp.getErrorSummary().contains("修复未完成"),
                "错误摘要要能看出卡在哪：" + resp.getErrorSummary());
        assertEquals(Integer.valueOf(1), session.getMessageCount(),
                "失败轮也要记账，否则会话一直是 message_count 不变的 RUNNING 空壳");
        assertTrue(resp.getEvents().stream().anyMatch(item -> "已写出可运行的页面".equals(item.getSummary())),
                "已产生的成员回合必须随本轮留下：" + resp.getEvents().stream().map(item -> item.getSummary()).toList());
        // 收口用现有 ERROR 事件，不新造一套
        verify(writer).append(eq(SESSION_ID), anyInt(), eq(EventType.ERROR), contains("修复未完成"),
                isNull(), isNull());
        verify(obs).begin(session, "HTML/CSS/JavaScript 单页");
        verify(obs).finishError(isNull(), contains("修复未完成"));
    }

    /**
     * 续跑成功：trace 必须 OK 收口，状态与轮次按成功轮走。
     */
    @Test
    void maChoiceSuccessFinishesTraceOk() {
        when(maReplies.waitingRun(SESSION_ID)).thenReturn(Optional.of(waitingState()));
        when(maReplies.resumeWaiting(any(), any(), anyString(), nullable(TrialProgress.class)))
                .thenReturn(Optional.of(new MaReplyResumer.Resumed(turn("按你选的单页写出了可玩版本"),
                        List.of(event(6, EventType.ASSISTANT, "按你选的单页写出了可玩版本")))));

        MessageResp resp = service.choose(SESSION_ID, "html", null);

        assertEquals(RunStatus.SUCCESS.name(), resp.getStatus());
        verify(obs).begin(session, "HTML/CSS/JavaScript 单页");
        verify(obs).finishOk(isNull());
    }

    /** 等待中的方案询问：只要一位可点选项，续跑本身被 mock，不碰快照内部。 */
    private static MaPauseSnapshot waitingState() {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setMaDefId(9L);
        state.setSchemeName("游戏研发团队");
        state.setChoice(AgentChoice.of("用哪种语言实现？",
                List.of(new AgentChoice.Option("html", "HTML/CSS/JavaScript 单页"),
                        new AgentChoice.Option("py", "Python 桌面版"))));
        return state;
    }

    private static TrialTurn turn(String text) {
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(text);
        return turn;
    }

    /** 构造一条落库事件；类型、序号与摘要都取自调用参数。 */
    private static RunEvent event(int seq, EventType type, String summary) {
        RunEvent event = new RunEvent();
        event.setSeq(seq);
        event.setEventType(type.code());
        event.setSummary(summary);
        return event;
    }
}
