package com.agenthub.runtime.application;

import com.agenthub.agent.application.ReceptionSchemeResolver;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.runtime.application.session.SessionTitleGeneratorAppService;
import com.agenthub.runtime.application.session.StaleRunCloser;
import com.agenthub.runtime.application.session.TrialMessageIdempotency;
import com.agenthub.runtime.application.workflowaccess.WorkflowReplyResumer;
import com.agenthub.runtime.api.dto.MessageResp;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.EntryChannel;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.TrialIdemGuard;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import com.agenthub.runtime.infra.agentscope.VisionOcrExecutor;
import com.agenthub.runtime.infra.storage.TrialUserFileStorage;
import com.agenthub.runtime.infra.storage.TrialUserImageStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 人工审批等待期间的新提问，以及它和「等待用户回复」的先后。所属域：runtime 的 application 测试。
 *
 * <p>钉住三件事（全部 mock，不连库、不出站、不打模型）：
 * <ol>
 *   <li>工作流停在人工审批时，输入框再发来的普通问题只回一句「这句还没有处理」，
 *       不判路由、不跑任何节点，因此不会出现「旧运行显示完成、这句话其实没做」；</li>
 *   <li>这句新问题仍然落一条 USER 事件与一条助手正文，对话里有痕迹，不是被吞掉；</li>
 *   <li>同会话另有一条停在「等待用户回复」的运行时不在这里拦：那句本身就是对询问的答复。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TrialRunHumanPendingGateTest {

    private static final long SESSION_ID = 66L;
    private static final long USER_ID = 100L;
    private static final String PENDING_TEXT = "工作流「小游戏研发」上一轮仍停在人工处理节点，正在等待人工处理";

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
                workflowReplies, maReplies);

        RunSession session = new RunSession();
        session.setId(SESSION_ID);
        session.setUserId(USER_ID);
        // 人工审批闸门只在工作台对话生效，与「等待用户回复」续跑同一适用范围
        session.setEntryChannel(EntryChannel.WORKBENCH.name());
        session.setStatus("RUNNING");
        session.setMessageCount(3);
        when(access.require(SESSION_ID)).thenReturn(session);
        when(operatorContext.requireUserId()).thenReturn(USER_ID);
        when(flight.tryStart(SESSION_ID)).thenReturn(true);
        when(idempotency.begin(anyLong(), any(), any(), any())).thenReturn(TrialIdemGuard.none());
        when(events.nextSeq(SESSION_ID)).thenReturn(9);
        when(writer.append(anyLong(), anyInt(), any(EventType.class), any(), any(), any()))
                .thenAnswer(TrialRunHumanPendingGateTest::toEvent);
        when(writer.append(anyLong(), anyInt(), any(EventType.class), any(), any(), any(), any()))
                .thenAnswer(TrialRunHumanPendingGateTest::toEvent);
    }

    /**
     * 人工审批等待期间的普通问题：只回一句说明，既不判路由也不跑节点。
     */
    @Test
    @DisplayName("人工审批等待中的新提问：只回「还没处理」，不判路由、不跑节点")
    void humanPendingQuestionIsAnsweredWithoutRunning() {
        when(workflowReplies.hasWaitingReply(SESSION_ID)).thenReturn(false);
        when(workflowReplies.humanPendingNotice(SESSION_ID)).thenReturn(Optional.of(PENDING_TEXT));

        MessageResp resp = service.send(SESSION_ID, "加点音效");

        // 1) 用户看得到「这句还没有处理」，不是空回答、也不是「旧运行已完成」
        assertTrue(resp.getAssistantPreview() != null && resp.getAssistantPreview().contains("正在等待人工处理"),
                String.valueOf(resp.getAssistantPreview()));
        // 2) 这一轮确实落了事件：用户那句与助手正文都在，不是被吞掉
        verify(writer).append(eq(SESSION_ID), anyInt(), eq(EventType.USER), eq("加点音效"), any(), any());
        verify(writer).append(eq(SESSION_ID), anyInt(), eq(EventType.ASSISTANT),
                org.mockito.ArgumentMatchers.contains("正在等待人工处理"), any(), any());
        // 3) 没有判路由、没有跑任何模型：这句话一步都没被执行
        verify(router, never()).execute(any(), any(), anyString(), anyString(), anyLong(), anyLong(), any(), any());
        verify(react, never()).execute(any(), anyString(), anyLong(), anyLong(), any());
        // 4) 也没有把它当成审批动作去续跑或改写那条运行
        verify(workflowReplies, never()).resumeWaiting(anyLong(), any(), anyString(), anyLong(), any());
        verify(workflowReplies, never()).resumeWithLabel(anyLong(), any(), anyString(), anyLong(), any());
    }

    /**
     * 同会话另有「等待用户回复」的运行：这句是答复，不能被人工审批挡下来。
     */
    @Test
    @DisplayName("等待用户回复优先：这句按答复处理，不被人工审批拦下")
    void waitingReplyTakesPrecedence() {
        when(workflowReplies.hasWaitingReply(SESSION_ID)).thenReturn(true);
        when(workflowReplies.humanPendingNotice(SESSION_ID)).thenReturn(Optional.of(PENDING_TEXT));

        service.send(SESSION_ID, "Python");

        // 让位给续跑路径：没有直接回「还没处理」那一句，也没有写 USER 事件
        verify(writer, never()).append(eq(SESSION_ID), anyInt(), eq(EventType.USER), any(), any(), any());
        verify(workflowReplies, never()).humanPendingNotice(SESSION_ID);
    }

    /** 只有「用户那句」与「助手正文」两个字段断言得上的最小事件。 */
    private static RunEvent toEvent(org.mockito.invocation.InvocationOnMock invocation) {
        RunEvent event = new RunEvent();
        event.setSessionId(invocation.getArgument(0, Long.class));
        event.setSeq(invocation.getArgument(1, Integer.class));
        event.setEventType(invocation.getArgument(2, EventType.class).code());
        // 显式按 Object 取值：String.valueOf 对泛型返回值会推断成 char[] 重载，导致类型转换异常
        event.setSummary(String.valueOf((Object) invocation.getArgument(3)));
        return event;
    }
}
