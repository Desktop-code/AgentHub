package com.agenthub.workflow.application.schedule;

import com.agenthub.runtime.application.workspace.WorkspaceRunArtifacts;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.workflow.domain.model.WorkflowNodeRun;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.repository.WorkflowNodeRunRepository;
import com.agenthub.workflow.domain.repository.WorkflowRunRepository;
import com.agenthub.workflow.domain.service.WorkflowContinuation;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 网关判定这次请求接着上一轮已有结果继续做时，规划本次要沿用的内容。所属域：workflow 的 application。
 *
 * <p>职责：从同一会话里这个工作流最近一条已收口的运行上，取「上一轮已确认的答复与答复给的是哪一步、
 * 真正交出去的文件」，把沿用内容交给本次运行。
 *
 * <p>是否沿用只认智能网关的结构化意图结论（{@code RoutedIntent.continuesPrevious}），
 * 由调用方以布尔值传入；判断里不做任何文本规则、动作词、文件名或相似度匹配。
 *
 * <p>硬边界：
 * <ul>
 *   <li><b>不按具体文件名 / 某句原话判</b>：没有网关结论或结论为不相干时直接返回空，走全新运行；</li>
 *   <li><b>不把会话里所有旧结果都带上</b>：文件只取上一轮自己交出去的那几份，
 *       答复只对上一轮真的问过并被回答的那几步生效；</li>
 *   <li><b>读不到就当没有</b>：上一轮不存在、清单或节点行读取失败、答复为空时退回全新运行，
 *       不影响主路径可用性；</li>
 *   <li>只读，不落库、不改上一轮的运行与文件。</li>
 * </ul>
 */
@Component
public class WorkflowContinuationPlanner {

    private static final Logger log = LoggerFactory.getLogger(WorkflowContinuationPlanner.class);

    /** 只为读运行输入里的几个字段，不额外引入装配 */
    private static final ObjectMapper JSON = new ObjectMapper();

    private final WorkflowRunRepository runs;
    private final WorkflowNodeRunRepository nodeRuns;
    /** 上一轮产物清单；窄测可为空，此时只沿用已确认答复、不沿用文件 */
    private WorkspaceRunArtifacts artifacts;

    /**
     * @param runs     运行仓储（取同一会话里上一条已收口的运行）
     * @param nodeRuns 节点行仓储（取上一轮哪几步问过并被回答）
     */
    public WorkflowContinuationPlanner(WorkflowRunRepository runs, WorkflowNodeRunRepository nodeRuns) {
        this.runs = runs;
        this.nodeRuns = nodeRuns;
    }

    /**
     * 注入产物清单读取（可选）。
     *
     * <p>用 setter 而不是构造参数：窄测只关心「要不要沿用」时不必接工作区清单。
     *
     * @param artifacts 产物清单只读入口；可空
     */
    @Autowired(required = false)
    public void setArtifacts(WorkspaceRunArtifacts artifacts) {
        this.artifacts = artifacts;
    }

    /**
     * 一次运行要沿用的内容。
     *
     * @param previousRunId 上一轮运行主键
     * @param reply         上一轮已确认的答复；可能为空
     * @param replyNodes    这份答复属于哪几步询问（节点原始编码）；可能为空
     * @param files         上一轮相关文件逻辑路径；可能为空
     */
    public record Carried(Long previousRunId, String reply, List<String> replyNodes, List<String> files) {

        /**
         * @return true 表示确实有可沿用的内容
         */
        public boolean present() {
            return !reply.isBlank() || !files.isEmpty();
        }
    }

    /**
     * 按智能网关的意图结论规划沿用内容。
     *
     * <p>只有 {@code continuesPrevious == true} 才读取上一轮；网关判定不相干、
     * 请求没经过网关意图识别、拿不到结论时都传 false，直接返回空，走全新运行。
     * 条件判断只看「上一轮有没有可沿用的确认结果」，不看当前这句话里有没有写出那个选择。
     *
     * @param workflowId         工作流定义主键
     * @param sessionId          工作台会话主键
     * @param continuesPrevious  智能网关意图结论：true 表示接着上一轮已有结果继续做
     * @return 可沿用内容；不相干、没有结论或没有上一轮时为空
     */
    public Optional<Carried> plan(Long workflowId, long sessionId, boolean continuesPrevious) {
        if (!continuesPrevious || workflowId == null) {
            return Optional.empty();
        }
        WorkflowRun previous;
        try {
            previous = runs.findLatestFinishedByWorkbenchSession(workflowId, sessionId).orElse(null);
        } catch (RuntimeException ex) {
            log.warn("读取上一轮工作流运行失败 workflowId={} session={} type={}",
                    workflowId, sessionId, ex.getClass().getSimpleName());
            return Optional.empty();
        }
        if (previous == null || previous.getId() == null) {
            return Optional.empty();
        }
        // 网关已判定继续做：沿用范围只取上一轮自己交出的文件与确认过的答复
        List<String> produced = producedFiles(previous, sessionId);
        String reply = WorkflowContinuation.replyOf(JSON, previous.getInputJson());
        List<String> replyNodes = reply.isEmpty() ? List.of() : answeredNodes(previous);
        Carried carried = new Carried(previous.getId(), reply, replyNodes, produced);
        return carried.present() ? Optional.of(carried) : Optional.empty();
    }

    /**
     * 上一轮问过并被回答的步骤编码。答复只对这几步生效，其它询问节点照常提问。
     *
     * @param previous 上一轮运行
     * @return 节点原始编码；读不到时为空表（此时答复不会被任何询问节点采用）
     */
    private List<String> answeredNodes(WorkflowRun previous) {
        List<WorkflowNodeRun> rows;
        try {
            rows = nodeRuns.listByRunId(previous.getId());
        } catch (RuntimeException ex) {
            log.warn("读取上一轮节点行失败 runId={} type={}",
                    previous.getId(), ex.getClass().getSimpleName());
            return List.of();
        }
        List<String> codes = new ArrayList<>();
        for (WorkflowNodeRun row : rows == null ? List.<WorkflowNodeRun>of() : rows) {
            if (row == null || row.getNodeCode() == null || row.getNodeCode().isBlank()) {
                continue;
            }
            if (row.getReplyText() == null || row.getReplyText().isBlank()) {
                continue;
            }
            if (!codes.contains(row.getNodeCode())) {
                codes.add(row.getNodeCode());
            }
        }
        return List.copyOf(codes);
    }

    /**
     * 上一轮真正交到会话根的文件。
     *
     * @param previous  上一轮运行
     * @param sessionId 工作台会话主键
     * @return 逻辑路径；没有产物或未装配清单时为空表
     */
    private List<String> producedFiles(WorkflowRun previous, long sessionId) {
        if (artifacts == null || previous.getWorkflowId() == null || previous.getId() == null) {
            return List.of();
        }
        String sessionKey = "trial-" + sessionId;
        try {
            return artifacts.producedFiles(sessionKey, WorkspaceRunKind.WORKFLOW.name(),
                    String.valueOf(previous.getId()));
        } catch (RuntimeException ex) {
            log.warn("读取上一轮工作流产物失败 runId={} type={}",
                    previous.getId(), ex.getClass().getSimpleName());
            return List.of();
        }
    }
}
