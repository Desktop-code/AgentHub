package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.model.MeterScope;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.infra.agentscope.ReActTrialExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 方案主本轮计划生成与有界改写。所属域：runtime（方案主规划）。
 *
 * <p>每次开跑调用一次方案已配置的方案主模型：候选目录 + 协调规划 Skill + 会话事实
 * → 结构化计划 → 平台校验。方案已配置的检查成员若被漏掉，由校验器补进第一次计划，
 * 不再为此整份重写。其它校验失败只把原因交回模型重写，最多 {@value #MAX_REVISIONS}
 * 次；仍不合法则本轮明确失败，绝不退回 {@code SchemePlanRoster.compose} 的代码组名单。
 *
 * <p>规划结果立即由调用方落计划卡并锁定；后续执行按这份计划机械交接，不再逐步调模型排人。
 */
@Component
public class SchemePlanCoordinator {

    private static final Logger log = LoggerFactory.getLogger(SchemePlanCoordinator.class);

    /** 校验失败后允许模型重写的次数；总尝试次数 = 1 + MAX_REVISIONS。 */
    public static final int MAX_REVISIONS = 2;

    private final ReActTrialExecutor react;
    private final SchemePlanPromptFactory prompts;
    private final SchemePlanValidator validator;
    private final SchemeSessionFacts facts;
    private final SchemePlanSkillProvider skills;

    /**
     * @param react     单轮无工具模型调用（同一套 AgentScope 出站）
     * @param prompts   规划提示装配
     * @param validator 计划校验
     * @param facts     会话结构化事实
     * @param skills    协调规划 Skill
     */
    public SchemePlanCoordinator(ReActTrialExecutor react, SchemePlanPromptFactory prompts,
                                 SchemePlanValidator validator, SchemeSessionFacts facts,
                                 SchemePlanSkillProvider skills) {
        this.react = react;
        this.prompts = prompts;
        this.validator = validator;
        this.facts = facts;
        this.skills = skills;
    }

    /**
     * 装配动态加人顾问：复用方案主规划的模型出口、提示装配、平台校验与协调 Skill。
     *
     * <p>为什么不单独做成 Bean：补人是本轮计划的兜底路径，用的必须是与首次规划
     * 完全同一份出站与校验口径；再从容器装配一份容易悄悄漂移。
     *
     * @param answers 模型解析（方案判路由 / 汇总模型优先）；非空
     * @return 动态加人顾问
     */
    MaDynamicAdd dynamicAddAdvisor(AnswerAggregator answers) {
        return new MaDynamicAdd(react, prompts, validator, skills, answers);
    }

    /**
     * 一次合法规划结果。
     *
     * @param members         计划成员（数组顺序只是名单排列，执行顺序看 dependsOn）
     * @param gateTargets     闸门 key → 交回的交付者 key
     * @param raw             模型最后一次原文（只用于日志长度，不落库）
     */
    public record PlanOutcome(List<MaPlanMember> members, Map<String, String> gateTargets, String raw) {
    }

    /**
     * 让方案主生成本轮计划。
     *
     * @param parent        编排根；旧 Agent 试跑为 null，方案链路可空
     * @param spec          方案执行来源；本方法只服务业务方案，不能为空
     * @param runtime       方案运行配置
     * @param userText      本轮用户原文
     * @param modelUser     已注入记忆 / 近轮的上下文
     * @param candidates    本轮可用候选
     * @param userId        平台用户
     * @param sessionId     会话主键
     * @param limits        本次规划上限
     * @param modelId       方案主模型实例 id；为空时明确失败
     * @param progress      思考出口；可空
     * @param cap           平台人数上限
     * @return 合法计划
     * @throws TrialFailure 模型不可用、没有 Skill、改写次数用尽仍不合法
     */
    public PlanOutcome plan(AgentDef parent, MaRunSpec spec, AgentRuntimeConfig runtime, String userText,
                            String modelUser, List<Candidate> candidates, long userId, long sessionId,
                            EffectiveLimits limits, Long modelId, TrialProgress progress, int cap) {
        if (spec == null || spec.maId() == null) {
            throw new TrialFailure("本轮计划只能由业务方案生成，当前运行没有方案来源");
        }
        if (modelId == null) {
            throw new TrialFailure("方案主没有可用的规划模型，本轮已失败；请在方案里配置方案主模型后重试");
        }
        String skillText = skills.requireText();
        List<String> sessionFacts = facts.collect(sessionId);
        String systemPrompt = prompts.systemPrompt(spec, runtime, candidates, skillText, cap);
        String basePayload = prompts.userPayload(userText, modelUser, sessionFacts);
        MeterScope scope = MeterScope.console(spec.maId(), modelId, sessionId, userId);
        String payload = basePayload;
        List<String> lastErrors = List.of();
        String lastRaw = "";
        for (int attempt = 0; attempt <= MAX_REVISIONS; attempt++) {
            lastRaw = react.plan(scope, systemPrompt, payload, limits, progress);
            SchemePlanValidator.PlanResult result = validator.validate(lastRaw, candidates, cap);
            if (result.ok()) {
                if (attempt > 0) {
                    log.info("方案主计划在第 {} 次改写后通过校验 maId={} members={}",
                            attempt, spec.maId(), result.members().size());
                }
                return new PlanOutcome(result.members(), result.gateReworkTargets(), lastRaw);
            }
            lastErrors = result.errors();
            log.warn("方案主计划校验失败 maId={} attempt={}/{} errors={}",
                    spec.maId(), attempt + 1, MAX_REVISIONS + 1, lastErrors);
            // 其它不合法原因仍只交回模型重写；已配置检查被漏掉时由校验器补进第一次计划，不再为此整份重写
            payload = basePayload + "\n\n【上一次计划不合法，请整份重写】\n- "
                    + String.join("\n- ", lastErrors)
                    + "\n只输出完整 JSON，不要解释。";
        }
        throw new TrialFailure("方案主连续 " + (MAX_REVISIONS + 1) + " 次没有生成合法计划："
                + String.join("；", lastErrors) + "；本轮已失败，未退回代码组名单");
    }
}
