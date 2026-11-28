package com.agenthub.runtime.application.router;

import com.agenthub.runtime.application.PlanProgressRecorder;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.service.PlanJson;

import java.util.ArrayList;
import java.util.List;

/**
 * 方案本轮计划的落库旁路。所属域：runtime 的 application。
 *
 * <p>为什么不能直接复用 {@link PlanProgressRecorder}：那是单 Agent P&E 的「全量过程流水」，
 * 会把思考 / 工具也登记一遍；方案串行链的思考与工具已由 router 分段落库，再套一层会重复。
 * 本类只抄 PLAN / STEP 两类帧，执行结束（含失败 / 停等）由入口统一写成事件。
 *
 * <p>线程模型：只在请求线程内 begin / record / drain / clear，不跨请求、不跨线程。
 * 拓扑退出时不能清空本旁路——入口还要在 finally 之前 drain 落库；清理由入口 finally 做。
 */
public final class MaRoundPlanJournal {

    private static final ThreadLocal<List<PlanProgressRecorder.Frame>> CURRENT = new ThreadLocal<>();

    private MaRoundPlanJournal() {
    }

    /** 本轮开始：开一份新的帧列表；未调用时 record 为空操作。 */
    public static void begin() {
        CURRENT.set(new ArrayList<>());
    }

    /**
     * 抄一条计划事件。没有 begin（例如单测直接调拓扑）时静默忽略。
     *
     * @param plan 计划快照
     */
    static void recordPlan(PlanView plan) {
        List<PlanProgressRecorder.Frame> frames = CURRENT.get();
        if (frames == null || plan == null) {
            return;
        }
        String summary = plan.steps().isEmpty() ? "计划" + plan.stateText() : plan.summary();
        frames.add(new PlanProgressRecorder.Frame(EventType.PLAN, summary, PlanJson.planPayload(plan)));
    }

    /**
     * 抄一条步骤事件。没有 begin 时静默忽略。
     *
     * @param step 单步快照
     */
    static void recordStep(StepView step) {
        List<PlanProgressRecorder.Frame> frames = CURRENT.get();
        if (frames == null || step == null) {
            return;
        }
        frames.add(new PlanProgressRecorder.Frame(EventType.STEP, step.displayLine(),
                PlanJson.stepPayload(step)));
    }

    /**
     * 取走本轮已抄的计划 / 步骤帧；不清 begin 状态，便于失败路径先落已产生的部分。
     *
     * @return 按发生顺序的帧副本；无帧时为空列表
     */
    public static List<PlanProgressRecorder.Frame> drain() {
        List<PlanProgressRecorder.Frame> frames = CURRENT.get();
        if (frames == null || frames.isEmpty()) {
            return List.of();
        }
        List<PlanProgressRecorder.Frame> out = List.copyOf(frames);
        frames.clear();
        return out;
    }

    /** 本轮结束：丢弃旁路，避免线程复用把上一轮的计划带进下一轮。 */
    public static void clear() {
        CURRENT.remove();
    }
}
