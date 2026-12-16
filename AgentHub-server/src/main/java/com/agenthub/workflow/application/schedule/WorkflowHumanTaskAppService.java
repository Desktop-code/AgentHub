package com.agenthub.workflow.application.schedule;

import cn.dev33.satoken.stp.StpUtil;
import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.common.text.TextClip;
import com.agenthub.common.web.OperatorContext;
import com.agenthub.runtime.domain.service.WorkflowAgentFileScope;
import com.agenthub.workflow.api.dto.WorkflowHumanTaskItemResp;
import com.agenthub.workflow.application.config.WorkflowGraphCodec;
import com.agenthub.workflow.domain.enums.HumanTaskStatus;
import com.agenthub.workflow.domain.enums.HumanTimeoutPolicy;
import com.agenthub.workflow.domain.enums.WorkflowEdgeType;
import com.agenthub.workflow.domain.enums.WorkflowNodeRunStatus;
import com.agenthub.workflow.domain.enums.WorkflowRunStatus;
import com.agenthub.workflow.domain.model.WorkflowEdge;
import com.agenthub.workflow.domain.model.WorkflowDef;
import com.agenthub.workflow.domain.model.WorkflowGraph;
import com.agenthub.workflow.domain.model.WorkflowHumanTask;
import com.agenthub.workflow.domain.model.WorkflowNodeRun;
import com.agenthub.workflow.domain.model.WorkflowRun;
import com.agenthub.workflow.domain.model.WorkflowRunDetail;
import com.agenthub.workflow.domain.repository.WorkflowDefRepository;
import com.agenthub.workflow.domain.repository.WorkflowHumanTaskRepository;
import com.agenthub.workflow.domain.repository.WorkflowNodeRunRepository;
import com.agenthub.workflow.domain.repository.WorkflowRunRepository;
import com.agenthub.workflow.domain.service.WorkflowAssigneeRule;
import com.agenthub.workflow.domain.service.WorkflowOutcomeTexts;
import com.agenthub.workflow.domain.service.WorkflowRunListener;
import com.agenthub.workflow.domain.service.WorkflowStateMachine;
import com.agenthub.workflow.domain.service.WorkflowTenantProvider;
import com.agenthub.workflow.domain.service.WorkflowTraceWriter;
import com.agenthub.workflow.domain.service.WorkflowTrialLive;
import com.agenthub.workflow.domain.service.WorkbenchTimelinePort;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;

/**
 * 人工待办处理用例。所属域：workflow 的 application。
 * <p>职责：approve / reject 人工卡点，批准后把 run 从 PAUSED_HUMAN 拉回 RUNNING 并续跑；
 * 以及「懒超时」：GET run 详情或人工接口调用时把到期待办按策略自动结算。
 * <p>请求线程只落人工决定与状态迁移，后续节点交给后台执行器继续跑；
 * 续跑线程沿用同一次运行的共享目录与工作台会话号，结束后再把结果追写回工作台会话。
 * <p>权限：接口层要求 {@code workflow:human:act}；这里再按 assigneeRule（USER/ROLE）校验处理人。
 */
@Service
public class WorkflowHumanTaskAppService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowHumanTaskAppService.class);

    private final WorkflowHumanTaskRepository humanTasks;
    private final WorkflowNodeRunRepository nodeRuns;
    private final WorkflowRunRepository runs;
    private final WorkflowEngine engine;
    private final WorkflowGraphCodec codec;
    private final WorkflowRunAssembler assembler;
    private final WorkflowTenantProvider tenantProvider;
    private final OperatorContext operatorContext;
    private final OperLogWriter operLogWriter;
    private final WorkflowDefRepository defs;
    private final ObjectMapper json;
    /** 埋点端口：驳回后直接 FAILED 的分支不经过引擎，需要自己收口根 trace */
    private final WorkflowTraceWriter traces;
    /** 工作台时间线端口（刀5B）：人工恢复跑到终态后，把结果主动追写回原会话 */
    private final WorkbenchTimelinePort workbenchTimeline;
    /**
     * 调试直播挂载口：人工通过 / 驳回续跑时也把过程接回同一条 TRIAL 运行。
     * <p>工作台 run 的 open 返回空，这里不会碰会话直播。
     */
    private final ObjectProvider<WorkflowTrialLive> trialLive;
    /**
     * 子图范围还原：只用于「子图内部的人工节点」按所属子图的出边续跑。
     *
     * <p>子图节点的运行 id 带范围前缀，根图里查不到出边；缺失时退化为根图口径，
     * 与改动前一致。这是展示 / 续跑旁路，单测可不起 Spring 容器。
     */
    private WorkflowScopeTreeBuilder scopeTreeBuilder;
    /**
     * 共享运行目录。人工通过、驳回后沿错误边继续、超时自动通过，都从这里续跑。
     * 单测不注入时仍直接跑引擎。
     */
    private WorkflowRunWorkspace runWorkspace;
    /**
     * 人工处理后的后台续跑执行器。
     *
     * <p>Spring 装配 {@code workflowTrialExecutor}：人工决定与状态迁移在请求线程落库后立即返回，
     * 后续节点在后台继续，不被前端请求超时当成失败。单测可注入当前线程执行器保持同步断言；
     * 未注入时用公共后台池兜底，避免退回请求线程阻塞接口。
     */
    private Executor resumeExecutor = ForkJoinPool.commonPool();

    /**
     * 单测构造：不接直播。
     *
     * @param humanTasks      待办仓储
     * @param nodeRuns        节点运行态
     * @param runs            run 仓储
     * @param engine          调度引擎（批准后续跑）
     * @param codec           图解析（取 HUMAN 节点出边）
     * @param assembler       详情组装
     * @param tenantProvider  当前租户
     * @param operatorContext 当前操作人
     * @param operLogWriter   操作日志
     * @param defs            工作流定义（待办列表展示工作流名）
     * @param json            全站 ObjectMapper
     * @param traces          工作流埋点
     * @param workbenchTimeline 工作台时间线（人工恢复后追写结果）；无工作台会话时不写
     */
    public WorkflowHumanTaskAppService(WorkflowHumanTaskRepository humanTasks,
                                       WorkflowNodeRunRepository nodeRuns,
                                       WorkflowRunRepository runs,
                                       WorkflowEngine engine,
                                       WorkflowGraphCodec codec,
                                       WorkflowRunAssembler assembler,
                                       WorkflowTenantProvider tenantProvider,
                                       OperatorContext operatorContext,
                                       OperLogWriter operLogWriter,
                                       WorkflowDefRepository defs,
                                       ObjectMapper json,
                                       WorkflowTraceWriter traces,
                                       WorkbenchTimelinePort workbenchTimeline) {
        this(humanTasks, nodeRuns, runs, engine, codec, assembler, tenantProvider, operatorContext,
                operLogWriter, defs, json, traces, workbenchTimeline, null);
    }

    /**
     * @param humanTasks      待办仓储
     * @param nodeRuns        节点运行态
     * @param runs            run 仓储
     * @param engine          调度引擎（批准后续跑）
     * @param codec           图解析（取 HUMAN 节点出边）
     * @param assembler       详情组装
     * @param tenantProvider  当前租户
     * @param operatorContext 当前操作人
     * @param operLogWriter   操作日志
     * @param defs            工作流定义（待办列表展示工作流名）
     * @param json            全站 ObjectMapper
     * @param traces          工作流埋点
     * @param workbenchTimeline 工作台时间线（人工恢复后追写结果）；无工作台会话时不写
     * @param trialLive       调试试跑直播挂载口；可空
     */
    /**
     * 兼容旧装配：接直播挂载口，不显式注入后台执行器（使用兜底公共池）。
     *
     * @param humanTasks      待办仓储
     * @param nodeRuns        节点运行态
     * @param runs            run 仓储
     * @param engine          调度引擎（批准后续跑）
     * @param codec           图解析（取 HUMAN 节点出边）
     * @param assembler       详情组装
     * @param tenantProvider  当前租户
     * @param operatorContext 当前操作人
     * @param operLogWriter   操作日志
     * @param defs            工作流定义（待办列表展示工作流名）
     * @param json            全站 ObjectMapper
     * @param traces          工作流埋点
     * @param workbenchTimeline 工作台时间线（人工恢复后追写结果）；无工作台会话时不写
     * @param trialLive       调试直播挂载口；可空
     */
    public WorkflowHumanTaskAppService(WorkflowHumanTaskRepository humanTasks,
                                       WorkflowNodeRunRepository nodeRuns,
                                       WorkflowRunRepository runs,
                                       WorkflowEngine engine,
                                       WorkflowGraphCodec codec,
                                       WorkflowRunAssembler assembler,
                                       WorkflowTenantProvider tenantProvider,
                                       OperatorContext operatorContext,
                                       OperLogWriter operLogWriter,
                                       WorkflowDefRepository defs,
                                       ObjectMapper json,
                                       WorkflowTraceWriter traces,
                                       WorkbenchTimelinePort workbenchTimeline,
                                       ObjectProvider<WorkflowTrialLive> trialLive) {
        this(humanTasks, nodeRuns, runs, engine, codec, assembler, tenantProvider, operatorContext,
                operLogWriter, defs, json, traces, workbenchTimeline, trialLive, null);
    }

    /**
     * Spring 装配构造：人工通过 / 驳回后的续跑交给工作流后台调度池。
     *
     * @param humanTasks      待办仓储
     * @param nodeRuns        节点运行态
     * @param runs            run 仓储
     * @param engine          调度引擎（批准后续跑）
     * @param codec           图解析（取 HUMAN 节点出边）
     * @param assembler       详情组装
     * @param tenantProvider  当前租户
     * @param operatorContext 当前操作人
     * @param operLogWriter   操作日志
     * @param defs            工作流定义（待办列表展示工作流名）
     * @param json            全站 ObjectMapper
     * @param traces          工作流埋点
     * @param workbenchTimeline 工作台时间线（人工恢复后追写结果）；无工作台会话时不写
     * @param trialLive       调试直播挂载口；可空
     * @param resumeExecutor  人工续跑后台执行器；空时使用兜底公共池
     */
    @Autowired
    public WorkflowHumanTaskAppService(WorkflowHumanTaskRepository humanTasks,
                                       WorkflowNodeRunRepository nodeRuns,
                                       WorkflowRunRepository runs,
                                       WorkflowEngine engine,
                                       WorkflowGraphCodec codec,
                                       WorkflowRunAssembler assembler,
                                       WorkflowTenantProvider tenantProvider,
                                       OperatorContext operatorContext,
                                       OperLogWriter operLogWriter,
                                       WorkflowDefRepository defs,
                                       ObjectMapper json,
                                       WorkflowTraceWriter traces,
                                       WorkbenchTimelinePort workbenchTimeline,
                                       ObjectProvider<WorkflowTrialLive> trialLive,
                                       @Qualifier("workflowTrialExecutor") Executor resumeExecutor) {
        this.humanTasks = humanTasks;
        this.nodeRuns = nodeRuns;
        this.runs = runs;
        this.engine = engine;
        this.codec = codec;
        this.assembler = assembler;
        this.tenantProvider = tenantProvider;
        this.operatorContext = operatorContext;
        this.operLogWriter = operLogWriter;
        this.defs = defs;
        this.json = json;
        this.traces = traces;
        this.workbenchTimeline = workbenchTimeline;
        this.trialLive = trialLive;
        if (resumeExecutor != null) {
            this.resumeExecutor = resumeExecutor;
        }
    }

    /**
     * 单测可注入当前线程执行器（{@code Runnable::run}），让续跑在测试调用线程同步收口。
     *
     * @param executor 执行器；空表示恢复到兜底公共池
     */
    public void setResumeExecutor(Executor executor) {
        this.resumeExecutor = executor == null ? ForkJoinPool.commonPool() : executor;
    }

    /**
     * 注入子图范围还原器（可选）：子图内部的人工节点要按它所属子图的出边续跑。
     *
     * <p>用 setter 而不是构造参数：单测直接 new 本类时缺失，退化为根图出边口径；
     * 非子图节点两种路径结果完全一致，不改变既有行为。
     *
     * @param scopeTreeBuilder 子图范围还原器；可空
     */
    @Autowired(required = false)
    public void setScopeTreeBuilder(WorkflowScopeTreeBuilder scopeTreeBuilder) {
        this.scopeTreeBuilder = scopeTreeBuilder;
    }

    /**
     * 注入共享运行目录（可选）。
     *
     * <p>用 setter 而不是构造参数：已有单测直接 new 本类。
     * 通过、过期自动通过、驳回后沿错误边继续，都绑同一次运行的目录。
     *
     * @param runWorkspace 共享运行目录；可空
     */
    @Autowired(required = false)
    public void setRunWorkspace(WorkflowRunWorkspace runWorkspace) {
        this.runWorkspace = runWorkspace;
    }

    /**
     * 通过人工待办并续跑。
     *
     * @param taskId 待办 id
     * @param note   审批备注，可空
     * @return 续跑后的 run 详情
     * @throws BizException 待办不存在 / 已处理 / 无处理权限 / run 不在等待人工
     */
    public WorkflowRunDetail approve(Long taskId, String note) {
        long operatorId = operatorContext.requireUserId();
        return decide(taskId, true, note, null, operatorId);
    }

    /**
     * 驳回人工待办：默认整 run FAILED；HUMAN 节点若画了 ERROR 边，则走错误边继续。
     *
     * @param taskId 待办 id
     * @param note   驳回原因，可空
     * @return 结算后的 run 详情
     */
    public WorkflowRunDetail reject(Long taskId, String note) {
        long operatorId = operatorContext.requireUserId();
        return decide(taskId, false, note, null, operatorId);
    }

    /**
     * 懒超时结算：只处理当前 run 已到期的 OPEN 待办。
     * <p>ESCALATE 本刀无升级通道：记 WARN 日志后按拒绝处理（交付说明已列明）。
     *
     * @param run run（调用方已做租户校验）
     */
    public void resolveExpired(WorkflowRun run) {
        if (WorkflowRunStatus.parse(run.getStatus()) != WorkflowRunStatus.PAUSED_HUMAN) {
            return;
        }
        List<WorkflowHumanTask> expired = humanTasks.listExpiredOpen(run.getId(), LocalDateTime.now());
        for (WorkflowHumanTask task : expired) {
            HumanTimeoutPolicy policy = HumanTimeoutPolicy.parse(task.getTimeoutPolicy());
            long operator = task.getCreatedBy() == null ? 0L : task.getCreatedBy();
            try {
                if (policy == HumanTimeoutPolicy.AUTO_APPROVE) {
                    decide(task.getId(), true, "超时自动通过", "TIMEOUT_AUTO_APPROVE", operator);
                } else {
                    // AUTO_REJECT 与 ESCALATE 同口径：本刀没有升级通道，先按拒绝收口
                    if (policy == HumanTimeoutPolicy.ESCALATE) {
                        log.warn("人工待办超时升级策略未接线，按拒绝处理 taskId={} runId={}",
                                task.getId(), run.getId());
                    }
                    decide(task.getId(), false, "超时自动拒绝", "TIMEOUT_AUTO_REJECT", operator);
                }
            } catch (RuntimeException ex) {
                // 自动结算失败不能让详情接口 500：记录后由用户手动处理，避免卡住页面
                log.warn("人工待办超时结算失败 taskId={} type={}",
                        task.getId(), ex.getClass().getSimpleName(), ex);
            }
        }
    }

    /**
     * 待办中心列表（WF-P0 刀3）。
     *
     * <p>口径：
     * <ul>
     *   <li>{@code mine=true}：只返回<b>当前用户此刻能处理</b>的 OPEN 待办
     *       （规则命中 + run 仍 PAUSED_HUMAN）；此时忽略 status，恒按 OPEN 查；</li>
     *   <li>{@code mine=false}：按 status 过滤（空=不过滤），OPEN 排在最前；</li>
     *   <li>列表前先做一次「懒超时」结算，避免已到期的任务还显示成可操作 OPEN。</li>
     * </ul>
     *
     * @param mine   true=只看待我处理
     * @param status OPEN / DONE / EXPIRED；空表示全部
     * @return 待办行（含工作流名与中文规则描述）
     */
    public List<WorkflowHumanTaskItemResp> list(boolean mine, String status) {
        long tenantId = tenantProvider.currentTenantId();
        String effectiveStatus = mine ? HumanTaskStatus.OPEN.name() : normalizeStatus(status);
        List<WorkflowHumanTask> candidates = humanTasks.listByTenant(tenantId, effectiveStatus, 100);
        // 懒超时：到期 OPEN 先按节点策略结算；失败只记日志，不阻断列表
        boolean settled = settleExpired(candidates);
        if (settled) {
            candidates = humanTasks.listByTenant(tenantId, effectiveStatus, 100);
        }

        long operatorId = operatorContext.requireUserId();
        List<String> roles;
        try {
            roles = StpUtil.getRoleList();
        } catch (RuntimeException ex) {
            roles = List.of();
        }

        Map<Long, WorkflowRun> runCache = new HashMap<>();
        Map<Long, WorkflowDef> defCache = new HashMap<>();
        List<WorkflowHumanTaskItemResp> items = new ArrayList<>();
        for (WorkflowHumanTask task : candidates) {
            WorkflowRun run = cachedRun(runCache, task.getRunId());
            boolean runWaiting = run != null
                    && WorkflowRunStatus.parse(run.getStatus()) == WorkflowRunStatus.PAUSED_HUMAN;
            boolean assigned = WorkflowAssigneeRule.matches(task.getAssigneeRule(), operatorId, roles);
            boolean actionable = HumanTaskStatus.parse(task.getStatus()) == HumanTaskStatus.OPEN
                    && runWaiting && assigned;
            if (mine && !actionable) {
                continue;
            }
            items.add(toItem(task, run, cachedDef(defCache, run), actionable));
        }
        // OPEN 优先，其次按待办 id 倒序（新的在前），让待办中心首屏就是待处理
        items.sort((left, right) -> {
            boolean leftOpen = HumanTaskStatus.OPEN.name().equals(left.getStatus());
            boolean rightOpen = HumanTaskStatus.OPEN.name().equals(right.getStatus());
            if (leftOpen != rightOpen) {
                return leftOpen ? -1 : 1;
            }
            return Long.compare(right.getId(), left.getId());
        });
        return items;
    }

    /**
     * 对列表里的到期 OPEN 待办做一次懒结算。
     *
     * @param tasks 本次查出的待办
     * @return true 表示至少尝试结算过一条（调用方需要重查）
     */
    private boolean settleExpired(List<WorkflowHumanTask> tasks) {
        LocalDateTime now = LocalDateTime.now();
        Set<Long> runIds = new LinkedHashSet<>();
        for (WorkflowHumanTask task : tasks) {
            if (HumanTaskStatus.parse(task.getStatus()) != HumanTaskStatus.OPEN) {
                continue;
            }
            if (task.getExpireTime() != null && !task.getExpireTime().isAfter(now)) {
                runIds.add(task.getRunId());
            }
        }
        if (runIds.isEmpty()) {
            return false;
        }
        for (Long runId : runIds) {
            try {
                runs.findById(runId).ifPresent(this::resolveExpired);
            } catch (RuntimeException ex) {
                log.warn("待办列表懒超时结算失败 runId={} type={}",
                        runId, ex.getClass().getSimpleName(), ex);
            }
        }
        return true;
    }

    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        HumanTaskStatus parsed = HumanTaskStatus.parse(status);
        if (parsed == null) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "待办状态只能是 OPEN / DONE / EXPIRED，当前为 " + status);
        }
        return parsed.name();
    }

    private WorkflowRun cachedRun(Map<Long, WorkflowRun> cache, Long runId) {
        if (runId == null) {
            return null;
        }
        if (cache.containsKey(runId)) {
            return cache.get(runId);
        }
        WorkflowRun run = runs.findById(runId).orElse(null);
        cache.put(runId, run);
        return run;
    }

    private WorkflowDef cachedDef(Map<Long, WorkflowDef> cache, WorkflowRun run) {
        if (run == null || run.getWorkflowId() == null) {
            return null;
        }
        Long workflowId = run.getWorkflowId();
        if (cache.containsKey(workflowId)) {
            return cache.get(workflowId);
        }
        WorkflowDef def = defs.findById(workflowId).orElse(null);
        cache.put(workflowId, def);
        return def;
    }

    private WorkflowHumanTaskItemResp toItem(WorkflowHumanTask task, WorkflowRun run,
                                             WorkflowDef def, boolean actionable) {
        WorkflowHumanTaskItemResp resp = new WorkflowHumanTaskItemResp();
        resp.setId(task.getId());
        resp.setRunId(task.getRunId());
        resp.setWorkflowId(run == null ? null : run.getWorkflowId());
        resp.setWorkflowCode(def == null ? "" : def.getCode());
        resp.setWorkflowName(def == null ? "" : def.getName());
        resp.setReleaseVersion(run == null ? null : run.getReleaseVersion());
        resp.setRunStatus(run == null ? null : run.getStatus());
        resp.setNodeCode(task.getNodeCode());
        resp.setStatus(task.getStatus());
        resp.setAssigneeRule(task.getAssigneeRule());
        resp.setAssigneeText(WorkflowAssigneeRule.describe(task.getAssigneeRule()));
        resp.setTimeoutPolicy(task.getTimeoutPolicy());
        resp.setExpireTime(task.getExpireTime());
        resp.setCreateTime(task.getCreateTime());
        resp.setActionable(actionable);
        return resp;
    }

    /**
     * @param runId run 主键
     * @return 该 run 的 OPEN 待办（取消时用于批量收口）
     */
    public List<WorkflowHumanTask> openTasks(Long runId) {
        return humanTasks.listOpenByRunId(runId);
    }

    /**
     * 统一决定入口。
     *
     * @param taskId         待办 id
     * @param approved       true 通过 / false 驳回
     * @param note           备注
     * @param decidedByPolicy 自动策略标识；人工操作传 null
     * @param operatorId     操作人（自动策略时为 run 创建人）
     * @return run 详情
     */
    private WorkflowRunDetail decide(Long taskId, boolean approved, String note,
                                     String decidedByPolicy, long operatorId) {
        long tenantId = tenantProvider.currentTenantId();
        WorkflowHumanTask task = humanTasks.findById(taskId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "人工待办不存在"));
        if (task.getTenantId() == null || task.getTenantId() != tenantId) {
            throw new BizException(ErrorCode.NOT_FOUND, "人工待办不存在");
        }
        if (HumanTaskStatus.parse(task.getStatus()) != HumanTaskStatus.OPEN) {
            throw new BizException(ErrorCode.BAD_REQUEST, "该人工待办已处理，请刷新后查看最新状态");
        }
        if (decidedByPolicy == null) {
            requireAssignee(task, operatorId);
        }
        WorkflowRun run = runs.findById(task.getRunId())
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "运行实例不存在"));
        if (WorkflowRunStatus.parse(run.getStatus()) != WorkflowRunStatus.PAUSED_HUMAN) {
            throw new BizException(ErrorCode.BAD_REQUEST, "运行实例不在等待人工状态，无法处理待办");
        }
        WorkflowNodeRun nodeRun = nodeRuns.findById(task.getNodeRunId())
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "人工节点运行态不存在"));
        if (WorkflowNodeRunStatus.parse(nodeRun.getStatus()) != WorkflowNodeRunStatus.WAITING_HUMAN) {
            throw new BizException(ErrorCode.BAD_REQUEST, "人工节点不在等待状态，待办已失效");
        }

        String resultJson = resultJson(approved, note, decidedByPolicy);
        String taskStatus = decidedByPolicy == null
                ? HumanTaskStatus.DONE.name() : HumanTaskStatus.EXPIRED.name();
        boolean changed = humanTasks.decide(taskId, taskStatus, resultJson, operatorId, operatorId);
        if (!changed) {
            throw new BizException(ErrorCode.BAD_REQUEST, "该人工待办已处理，请刷新后查看最新状态");
        }

        boolean deferred;
        if (approved) {
            deferred = approveNode(run, nodeRun, note, operatorId);
            operLogWriter.write("workflow", "human_approve", "workflow_human_task",
                    String.valueOf(taskId), "人工通过 run=" + run.getId());
        } else {
            deferred = rejectNode(run, nodeRun, note, operatorId);
            operLogWriter.write("workflow", "human_reject", "workflow_human_task",
                    String.valueOf(taskId), "人工驳回 run=" + run.getId());
        }
        WorkflowRun fresh = runs.findById(run.getId()).orElse(run);
        if (!deferred) {
            // 驳回直接收 FAILED 不经过后台续跑：这里按原口径追写工作台时间线后返回
            projectWorkbench(fresh, approved);
        }
        // 已派发后台续跑时先返回当前状态；后续节点在后台继续，跑完后自行追写工作台时间线
        return assembler.detail(fresh);
    }

    /**
     * 人工处理后的工作台追写（刀5B）。所属域：workflow 的 application。
     *
     * <p>只处理 {@code workbench_session_id} 非空的 run（即工作台触发）。
     * 试跑 / 应用触发恒为空，因此不会往任何工作台会话里写调试内容。
     *
     * <p>两种落点：
     * <ul>
     *   <li>续跑又停在下一个 HUMAN 节点 → 一条 SYSTEM 提示继续去「编排 → 人工待办」；</li>
     *   <li>已到终态 → 一条 SYSTEM 说明 + 一条助手正文（成功取 END 文本，失败/取消给原因）。</li>
     * </ul>
     *
     * <p><b>禁止</b>在这里做任何审批动作：审批入口仍只在「编排 → 人工待办」。
     *
     * @param run      处理后的 run（状态以库里读回的为准）
     * @param approved 本次是人工通过还是驳回；仅用于提示文案
     */
    private void projectWorkbench(WorkflowRun run, boolean approved) {
        Long sessionId = run.getWorkbenchSessionId();
        if (sessionId == null) {
            return;
        }
        try {
            WorkflowDef def = run.getWorkflowId() == null ? null
                    : defs.findById(run.getWorkflowId()).orElse(null);
            WorkflowRunStatus status = WorkflowRunStatus.parse(run.getStatus());
            String label = WorkflowOutcomeTexts.label(def, run);
            if (status == null) {
                return;
            }
            if (status == WorkflowRunStatus.PAUSED_HUMAN) {
                workbenchTimeline.appendSystem(sessionId,
                        "工作流" + label + "人工待办已处理，运行停在下一个等待人工节点；"
                                + "请继续到「编排 → 人工待办」处理");
                return;
            }
            if (!status.terminal()) {
                // 理论上同步续跑不会停在 RUNNING；真遇到就只提示还在跑，不伪造结果
                workbenchTimeline.appendSystem(sessionId, "工作流" + label + "已继续运行，完成后结果会追加到本会话");
                return;
            }
            workbenchTimeline.appendSystem(sessionId, "工作流" + label
                    + (approved ? "人工待办已通过" : "人工待办已驳回")
                    + "，运行已结束（版本 v" + (run.getReleaseVersion() == null ? 0 : run.getReleaseVersion()) + "）");
            workbenchTimeline.appendAssistant(sessionId, WorkflowOutcomeTexts.assistantText(def, run, json));
        } catch (RuntimeException ex) {
            log.warn("人工处理后追写工作台时间线失败 runId={} sessionId={} type={}",
                    run.getId(), sessionId, ex.getClass().getSimpleName());
        }
    }

    /**
     * 人工通过 / 驳回带错误边续跑：后台线程继续调度。
     *
     * <p>请求线程已经记下人工决定并完成状态迁移，这里只负责把后续节点交给执行器；
     * 人工决定已成功返回，后续节点跑多久都不会再让前端请求超时。
     *
     * @param run        已回到 RUNNING 的 run
     * @param operatorId 操作人（请求线程捕获）
     * @param approved   本次是人工通过还是驳回
     */
    private void scheduleResume(WorkflowRun run, long operatorId, boolean approved) {
        Long runId = run.getId();
        Long tenantId = run.getTenantId();
        // 请求属性不可继承到池线程：在请求线程先抓一份，后台执行时再装回去
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        try {
            resumeExecutor.execute(() -> executeResume(runId, operatorId, tenantId, approved, attrs));
        } catch (RejectedExecutionException ex) {
            // 队列满不能把已记录的人工决定留在永远 RUNNING：收成失败并追写工作台
            log.warn("人工续跑队列已满，本次未开始调度 runId={}", runId);
            refuseResume(runId, operatorId, approved);
        }
    }

    /**
     * 后台续跑执行体：对齐租户与操作人，恢复工作台文件范围，再跑引擎并追写会话。
     *
     * @param runId      run 主键
     * @param operatorId 操作人
     * @param tenantId   提交时捕获的租户；可空
     * @param approved   本次是人工通过还是驳回
     * @param attrs      提交时的请求属性；可空
     */
    private void executeResume(Long runId, long operatorId, Long tenantId, boolean approved,
                               RequestAttributes attrs) {
        RequestAttributes previous = RequestContextHolder.getRequestAttributes();
        boolean switched = false;
        WorkflowRun projectedRun = null;
        try {
            if (attrs != null) {
                RequestContextHolder.setRequestAttributes(attrs, false);
            }
            switched = switchOperator(operatorId);
            WorkflowRun fresh = runId == null ? null : runs.findById(runId).orElse(null);
            if (fresh == null) {
                return;
            }
            // 租户以提交时的快照为准：池线程不读当前请求身份，避免串到别人的运行
            if (tenantId != null && (fresh.getTenantId() == null || !tenantId.equals(fresh.getTenantId()))) {
                log.warn("人工续跑租户不一致，跳过调度 runId={}", runId);
                return;
            }
            if (WorkflowRunStatus.parse(fresh.getStatus()) != WorkflowRunStatus.RUNNING) {
                // 已被取消 / 其它入口收口：不重复调度，只按真实状态追写工作台
                projectedRun = fresh;
                return;
            }
            try {
                executeWithLive(fresh, operatorId);
            } catch (RuntimeException ex) {
                log.warn("人工续跑后台执行失败 runId={} type={} cause={}",
                        runId, ex.getClass().getSimpleName(), ex);
            }
            // 刀5B：工作台触发的人工恢复，把终态结果 / 下一个卡点提示追写回原会话。
            // 时间线是旁路，写失败不能掩盖续跑结果；放在后台执行完后追写，语义与同步一致。
            projectedRun = runs.findById(runId).orElse(fresh);
        } catch (RuntimeException ex) {
            log.warn("人工续跑后台执行失败 runId={} type={} cause={}",
                    runId, ex.getClass().getSimpleName(), ex);
            try {
                projectedRun = runId == null ? null : runs.findById(runId).orElse(null);
            } catch (RuntimeException ignored) {
                // 读取失败时不再强行追写，避免二次异常打断后台收口
            }
        } finally {
            if (projectedRun != null) {
                projectWorkbench(projectedRun, approved);
            }
            if (switched) {
                endSwitch();
            }
            if (previous != null) {
                RequestContextHolder.setRequestAttributes(previous, false);
            } else {
                RequestContextHolder.resetRequestAttributes();
            }
        }
    }

    /**
     * 后台队列已满：把仍为 RUNNING 的续跑按失败收口，并释放停等目录、直播与 trace。
     *
     * @param runId      运行主键
     * @param operatorId 操作人
     * @param approved   本次是人工通过还是驳回
     */
    private void refuseResume(Long runId, long operatorId, boolean approved) {
        if (runId == null) {
            return;
        }
        try {
            WorkflowRun fresh = runs.findById(runId).orElse(null);
            if (fresh != null && WorkflowRunStatus.parse(fresh.getStatus()) == WorkflowRunStatus.RUNNING) {
                String reason = "续跑队列已满，人工处理已记录但后续节点未能开始，请稍后重试";
                WorkflowStateMachine.requireRun(WorkflowRunStatus.RUNNING, WorkflowRunStatus.FAILED);
                runs.updateStatusIfMatches(runId, WorkflowRunStatus.RUNNING.name(),
                        WorkflowRunStatus.FAILED.name(), reason, null, LocalDateTime.now(), operatorId);
                if (runWorkspace != null) {
                    WorkflowRun updated = runs.findById(runId).orElse(fresh);
                    runWorkspace.discard(updated);
                }
                nodeRuns.cancelOpen(runId);
                finishLive(runId);
            }
            WorkflowRun after = runs.findById(runId).orElse(fresh);
            if (after != null) {
                projectWorkbench(after, approved);
            }
        } catch (RuntimeException ex) {
            log.warn("人工续跑队列已满且收口失败 runId={} type={}",
                    runId, ex.getClass().getSimpleName());
        }
    }

    /**
     * 人工通过 / 驳回带错误边续跑时挂上调试直播；工作台 run 的实现返回空，行为不变。
     *
     * <p>工作台运行在人工恢复后继续调度时，必须把工作台会话号带进节点文件范围：
     * 否则沙箱会按运行编号回落到 {@code trial-<runId>}，节点写出的文件落不到当前会话目录。
     * 没有工作台会话的调试运行不在这里打开范围，仍走原来的目录与直播口径。
     *
     * @param run        已回到 RUNNING 的 run
     * @param operatorId 操作人
     */
    private void executeWithLive(WorkflowRun run, long operatorId) {
        WorkflowTrialLive live = liveOrNull();
        WorkflowRunListener listener = openLive(live, run);
        boolean fileScopeOpened = openWorkbenchFileScope(run);
        try {
            // 目录规则在 WorkflowRunWorkspace：与工作台首轮、输入框续跑、后台调度同一套
            if (runWorkspace != null) {
                runWorkspace.around(run, () -> engine.execute(run, operatorId, listener));
            } else {
                engine.execute(run, operatorId, listener);
            }
        } finally {
            // 同线程成对收口：最后一帧按库里终态落定，节点过程范围同时释放
            if (live != null && listener != null) {
                finishLive(run.getId());
            }
            if (fileScopeOpened) {
                WorkflowAgentFileScope.close();
            }
        }
    }

    /**
     * 打开工作台人工续跑的文件范围：沙箱会话用工作台会话号，目录仍由共享运行作用域绑定。
     *
     * <p>只处理有工作台会话的运行；调试运行没有会话号，保持原来的 {@code trial-<runId>} 口径。
     *
     * @param run 已回到 RUNNING 的 run
     * @return true 表示本次打开了范围，必须在 finally 关闭
     */
    private boolean openWorkbenchFileScope(WorkflowRun run) {
        Long sessionId = run == null ? null : run.getWorkbenchSessionId();
        if (sessionId == null || sessionId <= 0) {
            return false;
        }
        WorkflowAgentFileScope.open(null, "", "", sessionId);
        return true;
    }

    /**
     * 把登录身份装到后台线程；没有 Web 上下文时 Sa-Token 会拒绝切换，续跑仍按操作人 id 继续。
     *
     * @param operatorId 操作人
     * @return true 表示需要在 finally 里 {@code endSwitch}
     */
    private static boolean switchOperator(long operatorId) {
        try {
            StpUtil.switchTo(operatorId);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** 结束登录切换；失败只忽略，避免掩盖续跑本身的收尾。 */
    private static void endSwitch() {
        try {
            StpUtil.endSwitch();
        } catch (RuntimeException ex) {
            // 切换没真正生效时 endSwitch 也会抛，不影响 run 结果
        }
    }

    /**
     * @return 直播实现；未装配时为空
     */
    private WorkflowTrialLive liveOrNull() {
        if (trialLive == null) {
            return null;
        }
        try {
            return trialLive.getIfAvailable();
        } catch (RuntimeException ex) {
            log.warn("调试直播实现不可用 type={}", ex.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 挂调试直播观察者；失败按「不接直播」继续，不影响人工结果。
     *
     * @param live 直播实现；可空
     * @param run  运行实例
     * @return 观察者；不接时为空
     */
    private WorkflowRunListener openLive(WorkflowTrialLive live, WorkflowRun run) {
        if (live == null) {
            return null;
        }
        try {
            return live.open(run, null);
        } catch (RuntimeException ex) {
            log.warn("调试直播挂载失败 runId={} type={}", run.getId(), ex.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 按库收口调试直播。没有对应条目时实现方会安全空跑。
     *
     * @param runId 运行主键
     */
    private void finishLive(Long runId) {
        WorkflowTrialLive live = liveOrNull();
        if (live == null || runId == null) {
            return;
        }
        try {
            live.finish(runId);
        } catch (RuntimeException ex) {
            log.warn("调试直播收口失败 runId={} type={}", runId, ex.getClass().getSimpleName());
        }
    }

    /**
     * 通过：节点 SUCCESS，按 NORMAL/COND/DEFAULT 出边继续；run 回 RUNNING 后把续跑派发到后台。
     *
     * @return true 表示已派发后台续跑，调用方不要在这里同步追写工作台
     */
    private boolean approveNode(WorkflowRun run, WorkflowNodeRun nodeRun, String note, long operatorId) {
        List<WorkflowEdge> selected = normalEdges(run, nodeRun);
        nodeRun.setStatus(WorkflowStateMachine.requireNode(
                WorkflowNodeRunStatus.WAITING_HUMAN, WorkflowNodeRunStatus.SUCCESS).name());
        nodeRun.setEndTime(LocalDateTime.now());
        nodeRun.setSelectedEdges(joinIds(selected));
        ObjectNode output = json.createObjectNode();
        output.put("approved", true);
        output.put("note", note == null ? "" : note);
        nodeRun.setOutputJson(output.toString());
        nodeRuns.update(nodeRun);

        resume(run, operatorId);
        scheduleResume(run, operatorId, true);
        return true;
    }

    /**
     * 驳回：HUMAN 有 ERROR 出边则走错误边续跑（后台），否则整 run 立即 FAILED。
     *
     * @return true 表示已派发后台续跑，false 表示已直接收成终态
     */
    private boolean rejectNode(WorkflowRun run, WorkflowNodeRun nodeRun, String note, long operatorId) {
        List<WorkflowEdge> errorEdges = errorEdges(run, nodeRun);
        nodeRun.setStatus(WorkflowStateMachine.requireNode(
                WorkflowNodeRunStatus.WAITING_HUMAN, WorkflowNodeRunStatus.FAILED).name());
        nodeRun.setEndTime(LocalDateTime.now());
        nodeRun.setErrorSummary(truncate(note == null || note.isBlank() ? "人工驳回" : "人工驳回：" + note));
        nodeRun.setSelectedEdges(joinIds(errorEdges));
        nodeRuns.update(nodeRun);

        if (!errorEdges.isEmpty()) {
            // 与普通节点失败同语义：错误边接管，run 继续（后台执行，接口先返回）
            resume(run, operatorId);
            scheduleResume(run, operatorId, false);
            return true;
        }
        WorkflowStateMachine.requireRun(WorkflowRunStatus.PAUSED_HUMAN, WorkflowRunStatus.FAILED);
        run.setStatus(WorkflowRunStatus.FAILED.name());
        run.setErrorSummary(nodeRun.getErrorSummary());
        run.setEndTime(LocalDateTime.now());
        runs.updateStatus(run.getId(), WorkflowRunStatus.FAILED.name(), run.getErrorSummary(),
                null, run.getEndTime(), operatorId);
        // 驳回不再进引擎：停等时留下的目录记录释放，已写文件留在 .run，不上交
        if (runWorkspace != null) {
            runWorkspace.discard(run);
        }
        // 其余未走分支统一收口，画布上不再出现「一直转圈」
        nodeRuns.cancelOpen(run.getId());
        // 这条 FAILED 不经过引擎：把调试直播也按库收口，避免抽屉还停在上一段「等待人工」
        finishLive(run.getId());
        // 这条 FAILED 不经过引擎：收口根 trace，避免 Trace 页一直显示进行中
        // 拒绝已被 accepted 落库，埋点失败不能把操作变红：只告警
        try {
            traces.finishRun(run);
        } catch (RuntimeException ex) {
            log.warn("人工拒绝后收口 trace 失败 runId={} type={}",
                    run.getId(), ex.getClass().getSimpleName());
        }
        return false;
    }

    private void resume(WorkflowRun run, long operatorId) {
        WorkflowStateMachine.requireRun(WorkflowRunStatus.PAUSED_HUMAN, WorkflowRunStatus.RUNNING);
        run.setStatus(WorkflowRunStatus.RUNNING.name());
        runs.updateStatus(run.getId(), WorkflowRunStatus.RUNNING.name(), null, null, null, operatorId);
    }

    /**
     * 取 HUMAN 节点的 NORMAL/COND/DEFAULT 出边；图损坏时按「无出边」处理（后续由引擎判停滞）。
     */
    private List<WorkflowEdge> normalEdges(WorkflowRun run, WorkflowNodeRun nodeRun) {
        List<WorkflowEdge> edges = new ArrayList<>();
        for (WorkflowEdge edge : outgoing(run, nodeRun)) {
            if (WorkflowEdgeType.parseOrDefault(edge.getType()) != WorkflowEdgeType.ERROR) {
                edges.add(edge);
            }
        }
        return edges;
    }

    private List<WorkflowEdge> errorEdges(WorkflowRun run, WorkflowNodeRun nodeRun) {
        return outgoing(run, nodeRun).stream()
                .filter(edge -> WorkflowEdgeType.parseOrDefault(edge.getType()) == WorkflowEdgeType.ERROR)
                .toList();
    }

    private List<WorkflowEdge> outgoing(WorkflowRun run, WorkflowNodeRun nodeRun) {
        try {
            WorkflowGraph graph = codec.parse(run.getGraphJson());
            WorkflowRuntimeGraph runtime = WorkflowRuntimeGraph.of(graph);
            /*
             * 子图内部的人工节点：运行 id 带范围前缀，根图里没有这个节点。
             * 按回放同一套范围还原找到它所属的那一层，用那一层的出边续跑；
             * 找不到（老数据 / 单测没装还原器）退回根图，行为与改动前一致。
             */
            String nodeId = nodeRun.getNodeId();
            if (scopeTreeBuilder != null && nodeId != null && !nodeId.isBlank()) {
                WorkflowScope scope = scopeTreeBuilder
                        .build(run, graph, nodeRuns.listByRunId(run.getId()))
                        .scopeOfNode(nodeId);
                if (scope != null) {
                    runtime = scope.runtime();
                }
            }
            return runtime.outgoing(nodeId == null ? "" : nodeId);
        } catch (RuntimeException ex) {
            log.warn("读取 HUMAN 节点出边失败 runId={} nodeId={} type={}",
                    run.getId(), nodeRun.getNodeId(), ex.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * 处理人规则：空=有按钮权限即可；USER:1,2 指定用户；ROLE:code 角色命中其一。
     *
     * <p>W4：不支持「管理员无条件绕过」——避免把 human:act 变成越权通道；
     * 运维要换人请改图重新发布（assignee 随发布快照生效）。
     *
     * @param task       待办
     * @param operatorId 当前用户
     * @throws BizException FORBIDDEN 表示不是处理人；BAD_REQUEST 表示规则非法
     */
    private void requireAssignee(WorkflowHumanTask task, long operatorId) {
        String rule = WorkflowAssigneeRule.normalize(task.getAssigneeRule());
        WorkflowAssigneeRule.Parsed parsed = WorkflowAssigneeRule.parse(rule);
        if (parsed.problem() != null) {
            // 规则非法属于配置损坏：不放行，也不冒充「无权限」，给出可定位的中文原因
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "该人工待办的处理人规则非法：" + parsed.problem());
        }
        if (parsed.kind() == WorkflowAssigneeRule.Kind.EMPTY) {
            return;
        }
        List<String> roles;
        try {
            roles = StpUtil.getRoleList();
        } catch (RuntimeException ex) {
            // 无登录上下文（自动策略 / 单测）或 Sa-Token 未初始化：按无角色处理
            roles = List.of();
        }
        if (WorkflowAssigneeRule.matches(rule, operatorId, roles)) {
            return;
        }
        String need = parsed.kind() == WorkflowAssigneeRule.Kind.ROLE
                ? "（需要角色 " + parsed.roleCode() + "）"
                : "（仅限名单内用户）";
        throw new BizException(ErrorCode.FORBIDDEN, "你不是该节点处理人" + need);
    }

    private String resultJson(boolean approved, String note, String decidedByPolicy) {
        ObjectNode result = json.createObjectNode();
        result.put("approved", approved);
        result.put("note", note == null ? "" : note);
        if (decidedByPolicy != null) {
            result.put("decidedByPolicy", decidedByPolicy);
        }
        return result.toString();
    }

    private String joinIds(List<WorkflowEdge> edges) {
        StringBuilder builder = new StringBuilder();
        for (WorkflowEdge edge : edges) {
            if (edge.getId() == null || edge.getId().isBlank()) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(edge.getId());
        }
        return builder.toString();
    }

    /**
     * 人工任务备注摘要：500 字上限，null 保持 null。实现见 {@link TextClip#raw(String, int)}。
     *
     * @param text 备注原文（可空）
     * @return 不超过 500 字的原文前缀
     */
    private String truncate(String text) {
        return TextClip.raw(text, 500);
    }
}
