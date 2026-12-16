package com.agenthub.workflow.application.schedule;

import com.agenthub.runtime.application.workspace.WorkspaceActiveRunRegistry;
import com.agenthub.runtime.application.workspace.WorkspaceHandoverService;
import com.agenthub.runtime.application.workspace.WorkspaceRunJournal;
import com.agenthub.runtime.application.workspace.WorkspaceSeedService;
import com.agenthub.runtime.domain.model.WorkspaceRunKind;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.workflow.domain.enums.WorkflowRunStatus;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.repository.WorkflowRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 一次工作流运行的共享沙箱。所属域：workflow 的 application。
 *
 * <p>职责：后台调度、工作台首轮、输入框回复续跑、人工待办通过或过期后续跑、应用触发，
 * 都从这里绑定同一次运行的目录 {@code .run/workflow-{工作流主键}-{运行编号}}，
 * 登记活动运行，并在目录还空着时播种。节点只看见这一层，不再因为作用域为空
 * 退回到按 Agent 主键分的目录。
 *
 * <p>约束：目录规则只写在这里。续跑沿用同一目录，目录里已有文件就不再播种，
 * 避免清掉节点已经写出的内容，也不从会话根覆盖节点改过的文件。
 * 只有整段成功才上交到会话根；等待回复、人工挂起、失败、超时、中断都不上交。
 * {@code .run} 仍是保留区，不作为对外路径；下载按文件当前所在位置自己去读，不在这里提前上交。
 */
@Component
public class WorkflowRunWorkspace {

    private static final Logger log = LoggerFactory.getLogger(WorkflowRunWorkspace.class);

    private final WorkflowRunRepository runs;
    private final WorkspaceSeedService seed;
    private final WorkspaceHandoverService handover;
    private final WorkspaceSandboxFacade facade;

    /**
     * 播种、上交、目录探测由容器注入。窄测可以传空：仍会绑定作用域，只是不播种、不上交。
     *
     * @param runs     运行仓储；收口时按库里的终态决定是否上交
     * @param seed     运行前播种；可空
     * @param handover 成功后上交；可空
     * @param facade   判断目录里是否已有文件；可空（空则无法识别续跑目录，只在首次播种）
     */
    public WorkflowRunWorkspace(WorkflowRunRepository runs, WorkspaceSeedService seed,
                                WorkspaceHandoverService handover, WorkspaceSandboxFacade facade) {
        this.runs = runs;
        this.seed = seed;
        this.handover = handover;
        this.facade = facade;
    }

    /**
     * 在本次运行的共享目录里执行一段引擎调用。
     *
     * <p>进入时绑定作用域并登记活动运行；目录还没有文件才播种。
     * 同一进程里已经播过种的续跑不再 {@code begin}，播种基线留着，成功时未改动的文件不会再交回去。
     * 退出时恢复调用前的作用域。没有外层作用域才清活动运行登记，避免把方案线路的登记一起清掉。
     *
     * @param run  已落库的运行；缺主键或工作流主键时直接执行，不绑定
     * @param body 引擎调用；不可空
     */
    public void around(WorkflowRun run, Runnable body) {
        if (run == null || run.getId() == null || run.getWorkflowId() == null) {
            body.run();
            return;
        }
        WorkspaceScope scope = scopeOf(run);
        WorkspaceScope previous = WorkspaceScopeContext.current();
        // 已经在同一次运行的目录里（调度套了一层又进引擎）：不要重开记录，也不要提前上交
        if (previous != null && scope.chainKey().equals(previous.chainKey())) {
            body.run();
            return;
        }
        long sessionId = registrySessionId(run);
        WorkspaceScopeContext.bind(scope);
        WorkspaceActiveRunRegistry.bind(sessionId, scope);
        prepare(scope, run);
        try {
            body.run();
        } finally {
            settle(scope, run.getId());
            WorkspaceScopeContext.bind(previous);
            // 外层方案 / 线路还占着这条会话的登记时，只加不删，交给外层收口
            if (previous == null) {
                WorkspaceActiveRunRegistry.clear(sessionId);
            }
        }
    }

    /**
     * 运行已经在引擎外收到失败或取消：释放停等时留下的记录，不上交、不删目录。
     *
     * @param run 已落到终态的运行；缺主键时忽略
     */
    public void discard(WorkflowRun run) {
        if (run == null || run.getId() == null || run.getWorkflowId() == null) {
            return;
        }
        WorkspaceRunJournal.end(scopeOf(run));
    }

    /**
     * 整段工作流共用的最外层目录。工作台挂到会话，没有会话时挂到运行主键。
     * 编码用工作流主键，不用节点上的 Agent 主键。
     *
     * @param run 已落库的运行
     * @return 共享作用域
     */
    private WorkspaceScope scopeOf(WorkflowRun run) {
        long sandboxSession = run.getWorkbenchSessionId() != null && run.getWorkbenchSessionId() > 0
                ? run.getWorkbenchSessionId() : run.getId();
        String base = "trial-" + sandboxSession;
        return WorkspaceScope.root(base, base, WorkspaceRunKind.WORKFLOW,
                String.valueOf(run.getWorkflowId()), String.valueOf(run.getId()));
    }

    /**
     * 活动运行登记用的会话主键。运行线程还在时下载会用到这份登记；
     * 停住后登记清掉，下载再按磁盘上还在的运行目录取当前文件。
     *
     * @param run 已落库的运行
     * @return 工作台会话主键，或没有会话时的运行主键
     */
    private static long registrySessionId(WorkflowRun run) {
        return run.getWorkbenchSessionId() != null && run.getWorkbenchSessionId() > 0
                ? run.getWorkbenchSessionId() : run.getId();
    }

    /**
     * 首次进入才播种。续跑要么沿用内存里的播种标记，要么看见目录里已有文件就停手。
     *
     * @param scope 本次共享作用域
     * @param run   运行实例
     */
    private void prepare(WorkspaceScope scope, WorkflowRun run) {
        // 同一进程的停等续跑：记录还在，begin 会把基线清掉，接着播种还会清空目录
        if (WorkspaceRunJournal.seeded(scope)) {
            return;
        }
        WorkspaceRunJournal.begin(scope);
        if (occupied(scope)) {
            // 进程重启后的续跑：文件还在共享目录里，不能再用会话根覆盖
            WorkspaceRunJournal.markSeeded(scope);
            return;
        }
        if (seed == null) {
            WorkspaceRunJournal.markSeeded(scope);
            return;
        }
        try {
            seed.seed(scope, run.getInputJson(), null);
        } catch (RuntimeException ex) {
            log.warn("工作流运行前播种失败 runId={} type={}", run.getId(), ex.getClass().getSimpleName());
        }
    }

    /**
     * 共享目录里是否已经有节点写过的文件。读失败按「已有」处理，宁可少播一次也不覆盖。
     *
     * @param scope 本次共享作用域
     * @return true 表示目录非空
     */
    private boolean occupied(WorkspaceScope scope) {
        if (facade == null) {
            return false;
        }
        try {
            return !facade.list(scope.scopedSessionId(), 4, 1).isEmpty();
        } catch (RuntimeException ex) {
            log.warn("工作流运行目录读取失败，跳过播种 runKey={} type={}",
                    scope.runKey(), ex.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * 按库里的状态收口。成功才上交到会话根并删临时目录；挂起留下记录给下一次续跑。
     *
     * @param scope 本次共享作用域
     * @param runId 运行主键
     */
    private void settle(WorkspaceScope scope, Long runId) {
        boolean release = true;
        try {
            WorkflowRun latest = runs == null ? null : runs.findById(runId).orElse(null);
            WorkflowRunStatus status = latest == null ? null : WorkflowRunStatus.parse(latest.getStatus());
            // 等待回复 / 人工挂起不是终态：目录和播种基线都留着
            release = status == null || !status.suspended();
            if (status == WorkflowRunStatus.SUCCESS && !WorkspaceRunJournal.aborted(scope)) {
                WorkspaceRunJournal.success(scope);
                if (handover != null) {
                    handover.handoverSettled(scope);
                    if (!WorkspaceRunJournal.hasFailure(scope)) {
                        handover.finish(scope);
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("工作流运行结束上交失败 runId={} type={}", runId, ex.getClass().getSimpleName());
        } finally {
            if (release) {
                WorkspaceRunJournal.end(scope);
            }
        }
    }
}
