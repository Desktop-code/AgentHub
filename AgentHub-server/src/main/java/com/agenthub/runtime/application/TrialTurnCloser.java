package com.agenthub.runtime.application;

import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.runtime.api.dto.MessageResp;
import com.agenthub.runtime.application.session.SessionTitleGeneratorAppService;
import com.agenthub.runtime.application.session.TrialSessionQueryService;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.model.RunSession;
import com.agenthub.runtime.domain.model.RunStatus;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.repository.RunSessionRepository;
import com.agenthub.runtime.domain.service.TrialTexts;
import com.agenthub.runtime.domain.service.TrialTurnOutcome;
import com.agenthub.runtime.domain.service.WorkbenchChoiceJson;

import java.util.List;

/**
 * 一轮消息的终态收口。所属域：runtime。
 *
 * <p>负责这一轮的轮次、左栏预览、错误摘要和响应组装。取消结案与空闲收口在
 * {@link com.agenthub.runtime.application.session.TrialSessionCloser}，过程事件补写、
 * 批准槽和时间线摊平都不在这里。
 *
 * <p>成功顺序固定：落轮次、操作日志、标题触发、组装预览、响应，再标成功与 {@code planPending}。
 * 失败顺序固定：ERROR 事件、错误摘要、落轮次、操作日志、响应，再标失败与错误摘要。
 * {@code advance=false} 是同一轮的续跑，不得把轮次再加一遍。
 */
public class TrialTurnCloser {

    private final RunSessionRepository sessions;
    private final RunEventRepository events;
    private final TrialEventWriter writer;
    private final OperatorContext operatorContext;
    private final OperLogWriter operLogWriter;
    private final SessionTitleGeneratorAppService titleGenerator;

    /**
     * @param sessions        会话终态
     * @param events          失败时取下一条事件序号
     * @param writer          写入 ERROR 事件
     * @param operatorContext 当前用户，落库时记操作者
     * @param operLogWriter   只记会话动作，不记正文
     * @param titleGenerator  成功收口后判断要不要交标题任务
     */
    public TrialTurnCloser(RunSessionRepository sessions, RunEventRepository events, TrialEventWriter writer,
                           OperatorContext operatorContext, OperLogWriter operLogWriter,
                           SessionTitleGeneratorAppService titleGenerator) {
        this.sessions = sessions;
        this.events = events;
        this.writer = writer;
        this.operatorContext = operatorContext;
        this.operLogWriter = operLogWriter;
        this.titleGenerator = titleGenerator;
    }

    /**
     * 成功收口，并按新的一轮累加轮次。
     *
     * @param session  当前会话
     * @param turn     本轮结果
     * @param written  本轮已写事件
     * @param userText 用户原文
     * @return 本轮响应；库里的会话仍保持 RUNNING
     */
    public MessageResp succeed(RunSession session, TrialTurn turn, List<RunEvent> written, String userText) {
        return succeed(session, turn, written, userText, true);
    }

    /**
     * 成功收口。库里的会话继续 RUNNING，响应 status 只表示这一轮成功，供气泡使用。
     *
     * @param session  当前会话
     * @param turn     本轮结果
     * @param written  本轮已写事件
     * @param userText 用户原文
     * @param advance  false 表示同一轮的续跑（批准计划），不重复累加轮次
     * @return 本轮响应
     */
    public MessageResp succeed(RunSession session, TrialTurn turn, List<RunEvent> written, String userText,
                               boolean advance) {
        recordTurn(session, userText, "", advance);
        operLogWriter.write("runtime", "run", "agent_run_session", String.valueOf(session.getId()),
                "试跑会话 " + session.getId() + " 本轮完成");
        // 首轮问答都已落库，交给标题服务决定要不要异步起标题。
        // 禁止在这里用首问截断先写 session_title：一旦有值，异步生成会因「已有标题」永久跳过。
        SessionTitleGeneratorAppService.maybeGenerateTitle(titleGenerator, session, userText, turn);
        // 待批准：本轮没有助手正文，预览给一句可读说明，不把空串写进左栏。
        // 可点选项的机器块不能进左栏预览：列表里出现一段 ```agenthub-choice 只会让人以为是乱码
        String preview = turn.isAssistantSuppressed()
                ? TrialTexts.preview("已生成计划，等待批准后执行")
                : TrialTexts.preview(WorkbenchChoiceJson.strip(turn.getAssistantText()));
        MessageResp resp = response(session, preview, written);
        resp.setStatus(RunStatus.SUCCESS.name());
        resp.setPlanPending(turn.isAssistantSuppressed());
        return resp;
    }

    /**
     * 失败收口，并按新的一轮累加轮次。
     *
     * @param session  当前会话
     * @param written  本轮已写事件
     * @param reason   失败原因
     * @param userText 用户原文
     * @return 本轮响应；status 为 FAILED，会话本身不收成终态
     */
    public MessageResp fail(RunSession session, List<RunEvent> written, String reason, String userText) {
        return fail(session, written, reason, userText, true);
    }

    /**
     * 失败收口。先占一条 ERROR 序号，再推进轮次，避免失败事件和轮次对不上。
     *
     * @param session  当前会话
     * @param written  本轮已写事件
     * @param reason   失败原因
     * @param userText 用户原文
     * @param advance  false 表示同一轮的续跑（批准计划），不重复累加轮次
     * @return 本轮响应
     */
    public MessageResp fail(RunSession session, List<RunEvent> written, String reason, String userText,
                            boolean advance) {
        int seq = events.nextSeq(session.getId());
        written.add(writer.append(session.getId(), seq, EventType.ERROR, reason, null, null));
        String summary = TrialTexts.summary(reason);
        recordTurn(session, userText, summary, advance);
        operLogWriter.write("runtime", "run", "agent_run_session", String.valueOf(session.getId()),
                "试跑会话 " + session.getId() + " 本轮失败");
        MessageResp resp = response(session, "", written);
        resp.setStatus(RunStatus.FAILED.name());
        resp.setErrorSummary(summary);
        return resp;
    }

    /**
     * 推进轮次和预览，清掉或写上本轮错误。不把会话收成终态。
     *
     * @param session      当前会话
     * @param userText     用户原文；用来补空的左栏预览，不写会话主标题
     * @param errorSummary 本轮错误摘要；成功时为空串
     * @param advance      true 表示这是新的一轮（用户刚发问）；批准/取消同一轮时传 false，
     *                     否则 user 事件那一轮已被计过一次，这里会把轮次算两遍
     */
    public void recordTurn(RunSession session, String userText, String errorSummary, boolean advance) {
        TrialTurnOutcome.keepOpen(session);
        if (advance) {
            session.setMessageCount(safeCount(session) + 1);
        }
        ensureTitle(session, userText);
        session.setErrorSummary(errorSummary);
        sessions.updateOutcome(session, operatorContext.requireUserId());
    }

    /**
     * 把当前会话和本轮事件装进响应。状态与错误摘要先照会话行填，调用方再按成功或失败覆盖。
     *
     * @param session 当前会话
     * @param preview 左栏预览
     * @param written 本轮已写事件
     * @return 尚未盖上本轮终态的响应
     */
    public MessageResp response(RunSession session, String preview, List<RunEvent> written) {
        MessageResp resp = new MessageResp();
        resp.setSessionId(session.getId());
        resp.setStatus(session.getStatus());
        resp.setAssistantPreview(preview);
        resp.setErrorSummary(session.getErrorSummary());
        resp.setEvents(written.stream().map(TrialSessionQueryService::toEvent).toList());
        return resp;
    }

    /**
     * 只在还没有预览时用用户原文生成 last_msg_preview。
     *
     * <p>严禁在这里写 session_title：首轮开始时系统只落一条副标题预览，
     * 真正的主标题由 {@link SessionTitleGeneratorAppService} 在本轮结束后异步生成，
     * 或由用户手动改名产生。若这里顺手写了标题，异步任务会因为「已有值」而永远跳过。
     *
     * @param session  会话
     * @param userText 用户原文
     */
    private void ensureTitle(RunSession session, String userText) {
        if (session.getLastMsgPreview() == null || session.getLastMsgPreview().isBlank()) {
            session.setLastMsgPreview(TrialTexts.preview(userText));
        }
    }

    /**
     * 轮次空值当 0，避免首轮把 null 加一。
     *
     * @param session 当前会话
     * @return 已记录的轮次
     */
    private int safeCount(RunSession session) {
        return session.getMessageCount() == null ? 0 : session.getMessageCount();
    }
}
