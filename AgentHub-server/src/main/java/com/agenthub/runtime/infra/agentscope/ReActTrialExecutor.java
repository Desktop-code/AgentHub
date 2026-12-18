package com.agenthub.runtime.infra.agentscope;

import com.agenthub.rag.application.RagToolContext;
import com.agenthub.runtime.application.TurnInterrupt;
import com.agenthub.runtime.domain.model.EffectiveLimits;
import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.ChoiceCapture;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.MemoryFact;
import com.agenthub.runtime.domain.model.MeterScope;
import com.agenthub.runtime.domain.model.TrialPlan;
import com.agenthub.runtime.domain.model.TrialTrace;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.CauseDigest;
import com.agenthub.runtime.domain.service.ChoiceCaptureHolder;
import com.agenthub.runtime.domain.service.FactKeyCanonicalizer;
import com.agenthub.runtime.domain.service.GateResultCaptureHolder;
import com.agenthub.runtime.domain.service.MemberConclusionCaptureHolder;
import com.agenthub.runtime.domain.service.limit.LimitHitReasons;
import com.agenthub.runtime.domain.service.ModelCallErrors;
import com.agenthub.runtime.domain.service.ModelStreamTimeoutException;
import com.agenthub.runtime.domain.service.RequiredToolArgs;
import com.agenthub.runtime.domain.service.limit.RunBudget;
import com.agenthub.runtime.domain.service.limit.RuntimeLimitResolver;
import com.agenthub.runtime.domain.service.ScratchContext;
import com.agenthub.runtime.domain.service.TextToolCallGuard;
import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.WorkbenchChoiceCollector;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallSignals;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeCodec;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScopeContext;
import com.agenthub.runtime.infra.agentscope.builtin.MaScratchTool;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreActingEvent;
import io.agentscope.core.hook.PreReasoningEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 用 AgentScope ReActAgent 跑一轮。所属域：runtime 的 infra。
 * 推理循环在引擎内部。这里只装配模型、工具和系统提示，并按生效限制拦截。
 * 思考来自 ThinkingBlock；工具调用前的普通正文也归入推理，终答只在本轮结束时给出一次。
 * Skill 正文由装配器拼进 system prompt：库里是 skill_def.content_md，不是目录型 SKILL.md，
 * 因此不走 AgentScope SkillRepository。
 * 系统提示必须已经由 SystemPromptAssembler 带上平台前缀，这里不再用另一句默认提示替换空段。
 */
@Component
public class ReActTrialExecutor {

    private static final Logger log = LoggerFactory.getLogger(ReActTrialExecutor.class);

    private final MeteredModelOpener models;
    private final InMemoryAgentStateStore states;
    private final BuiltinToolkitAssembler tools;
    private final McpToolkitAssembler mcpTools;
    private final AssembledPromptGuard prompts;
    private final RuntimeLimitResolver limitResolver;
    private final FactKeyCanonicalizer factKeys;
    private final RequiredArgProperties requiredArgProperties;
    /** 超长工具结果落盘；与文件工具共用同一个工作区沙箱 */
    private final ToolResultOffloadStore offload;
    /** 落盘阈值与摘要长度来自 trial 配置 */
    private final TrialProperties trialProperties;
    /** 结构化选项的后端兜底：模型没调 {@code agenthub_choice} 时把终答再收一次 */
    private final WorkbenchChoiceCollector choiceCollector;
    /** 用户点停止时打断本轮，并收掉还在操作页面的浏览器 */
    private final TurnInterrupt turnInterrupt;

    /**
     * 非机械交接（方案主判定 / 规划 / 收口综述 / 生成终答）的思考预算。
     *
     * <p>只为这类调用要求思考：它的结论是模型自己判的，用户看不到推理就容易误解。
     * 机械交接（代码判断的固定文案）不请求思考，也不补假思考。
     */
    private static final int THINKING_BUDGET = 2048;

    /**
     * @param models         打开模型并按轮记账
     * @param states         进程内短期记忆
     * @param tools          按目录名注册 @Tool Bean
     * @param mcpTools       按绑定注册 MCP 可调用句柄
     * @param prompts        创建前确认平台前缀仍在最前
     * @param limitResolver  判定用限制（无 Agent 覆盖时）
     * @param factKeys       参数名/事实键归一，供必填参数闸门补参
     * @param requiredArgs   必填参数闸门开关与实体字段口径
     * @param offload        超长工具结果落盘（阈值见 {@link TrialProperties}）
     * @param trialProperties 试跑参数（句柄化阈值与摘要长度）
     * @param choiceCollector 结构化选项兜底整理（失败只降级成「没有 chips」）
     * @param turnInterrupt   手动中断登记；执行期间绑定当前线程
     */
    public ReActTrialExecutor(MeteredModelOpener models, InMemoryAgentStateStore states,
                              BuiltinToolkitAssembler tools, McpToolkitAssembler mcpTools,
                              AssembledPromptGuard prompts, RuntimeLimitResolver limitResolver,
                              FactKeyCanonicalizer factKeys, RequiredArgProperties requiredArgs,
                              ToolResultOffloadStore offload, TrialProperties trialProperties,
                              WorkbenchChoiceCollector choiceCollector, TurnInterrupt turnInterrupt) {
        this.models = models;
        this.states = states;
        this.tools = tools;
        this.mcpTools = mcpTools;
        this.prompts = prompts;
        this.limitResolver = limitResolver;
        this.factKeys = factKeys;
        this.requiredArgProperties = requiredArgs;
        this.offload = offload;
        this.trialProperties = trialProperties;
        this.choiceCollector = choiceCollector;
        this.turnInterrupt = turnInterrupt;
    }

    /**
     * 停掉这个会话正在执行的一轮。没在跑时返回 false，取消接口保持原来的拒绝文案。
     *
     * @param sessionId 运行会话
     * @return 已记下中断
     */
    public boolean interrupt(long sessionId) {
        return turnInterrupt.cancel(sessionId);
    }

    /**
     * 组装本轮事实来源。当前用户话与会话上下文都来自已拼好的模型输入，
     * 因此「用户说过」与「会话已确认」两档天然包含在同一段文本里；长期记忆只取本轮真正注入的。
     *
     * @param plan 已装配计划
     * @param userText 本轮送进模型的用户侧文本
     * @return 供必填参数闸门使用
     */
    private RequiredToolArgs.Evidence evidenceOf(TrialPlan plan, String userText) {
        return new RequiredToolArgs.Evidence(
                userText == null ? "" : userText,
                userText == null ? "" : userText,
                plan == null ? List.of() : plan.getToolArgsFacts());
    }

    /**
     * 合并配置与内置的实体参数口径；配置为空时用内置默认（城市/地点/时区 + 居住城市）。
     *
     * @return 闸门规则
     */
    private RequiredToolArgs.Rules rules() {
        RequiredToolArgs.Rules defaults = RequiredToolArgs.Rules.defaults();
        if (requiredArgProperties.getEntityParamNames().isEmpty()
                && requiredArgProperties.getEntityFactKeys().isEmpty()) {
            return defaults;
        }
        Set<String> params = new HashSet<>(defaults.entityParamNames());
        Set<String> keys = new HashSet<>(defaults.entityFactKeys());
        for (String param : requiredArgProperties.getEntityParamNames()) {
            if (param != null && !param.isBlank()) {
                params.add(param.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_'));
            }
        }
        for (String key : requiredArgProperties.getEntityFactKeys()) {
            if (key != null && !key.isBlank()) {
                keys.add(key.trim());
            }
        }
        return new RequiredToolArgs.Rules(params, keys);
    }

    /**
     * 执行用户输入。状态键带上 agentId，避免 Router 切换子 Agent 时串记忆。
     *
     * @param plan      已装配的 ReAct 计划
     * @param userText  用户原文，只送进引擎
     * @param userId    平台用户
     * @param sessionId 试跑会话
     * @return 助手文本、token、真实思考和工具结果
     * @throws TrialFailure 超时或引擎没有可用结果
     */
    public TrialTurn execute(TrialPlan plan, String userText, long userId, long sessionId) {
        return execute(plan, userText, userId, sessionId, null);
    }

    /**
     * 同 {@link #execute(TrialPlan, String, long, long)}，边跑边把增量交给 progress。
     *
     * @param progress 可空。空则只在结束时返回整轮
     * @return 助手文本、token、真实思考和工具结果
     * @throws TrialFailure 超时、撞限或引擎没有可用结果
     */
    public TrialTurn execute(TrialPlan plan, String userText, long userId, long sessionId, TrialProgress progress) {
        EffectiveLimits limits = plan.getLimits() != null ? plan.getLimits() : limitResolver.resolve(null);
        RunBudget budget = new RunBudget(limits);
        // 先注册工具。BUILTIN 缺 Bean 或 MCP 无法建句柄时直接失败，不必先解密模型 Key。
        Toolkit toolkit = tools.assemble(plan.getTools());
        // 共享草稿区：只有编排根选中 SHARED_SCRATCH 时上下文里才有板。
        // 板随本轮 run 生命周期，工具实例直接持有板，因此工具跑在 boundedElastic 上也不会串轮。
        ScratchContext.Scope scratch = ScratchContext.current();
        if (scratch != null) {
            toolkit = MaScratchTool.install(toolkit, scratch.board(), scratch.ownerRouteKey());
        }
        mcpTools.register(toolkit, plan.getMcpTools());
        /*
         * 归属传本轮专家 id：熔断计数按专家分开。
         * 「制度知识专家」把自己搜到 consecutive_fail_abort，不得连坐后面同方案的
         * 「报告撰写专家」——每个专家的 ReAct 执行都有各自的 RunBudget，这里再把归属写实。
         */
        toolkit = ToolkitBudget.wrap(toolkit, budget, "agent-" + plan.getAgentId());
        // 必填参数闸门：被拦下的调用不执行、不占工具配额，也不产生任何出站
        toolkit = ToolkitRequiredArgs.wrap(toolkit, evidenceOf(plan, userText), rules(), factKeys::canonical,
                new RequiredArgBlocks(), requiredArgProperties.isEnabled());
        // 产物标记拦截：必须在交给引擎之前、且在配额/闸门之外，
        // 这样「哪个工具写了文件」都能被看见，标记也从模型上下文里被物理剔除。
        // 同一个 sink 既实时推给前端，也收集起来供整轮结束后落成 FILE 事件（刷新后回放要用）。
        GeneratedFileSink generated = new GeneratedFileSink(progress);
        // 超长结果在这里就落盘：出站时只看到一堆 messages，已经分不清「哪条结果来自哪个工具」，
        // 也无法把落盘路径写回时间线给用户看。工具返回那一刻落盘，信息最全。
        // 统计对象随包装一起注入：工具跑在 boundedElastic 上，ThreadLocal 取不到。
        // 容器调用信号：工具包装层按调用 id 记，事件采集层按同一 id 取；只服务展示，不改隔离
        SandboxCallSignals sandboxSignals = new SandboxCallSignals();
        toolkit = ToolkitFileMarker.wrap(toolkit, generated, offload,
                trialProperties.offloadChars(),
                plan.getInjection(), sandboxSignals);
        // 最外层重绑 RagToolContext：ToolExecutor 在 boundedElastic 上跑工具，主线程 ThreadLocal 不可见。
        // 带上本轮会话与用户：查询改写的出站要按这一轮记账（计量与 Trace 关联）。
        toolkit = ToolkitRagContext.wrap(toolkit, plan.getAgentId(), sessionId, userId);
        /*
         * 可点选项：只有编排侧显式开启、且请求线程已放采集槽时才安装。
         *
         * <p>必须放在所有工具包装**之后**：这是平台内部的控制面工具，不是用户配置的业务工具，
         * 不该占「工具调用次数」配额、不该进连续失败熔断（模型一次参数写错就整轮停摆），
         * 也不该被产物标记 / 参数闸门二次加工。工具实例持有同一个采集槽，
         * 因此它跑在 boundedElastic 上也能写回本轮结果。
         */
        if (plan.isChoiceEnabled()) {
            toolkit = ChoiceAgentTool.install(toolkit, ChoiceCaptureHolder.current());
        }
        /*
         * 闸门结论工具：只在串行链运行检查角色时开启。与选项工具同样放在所有业务包装之后，
         * 不占工具配额、不进熔断、不出现在时间线。采集槽由串行链在线程上开好，
         * 工具实例持有同一引用；取不到槽时不安装，后续按「没给结构化结果」停等。
         */
        if (plan.isGateResultEnabled()) {
            toolkit = GateResultAgentTool.install(toolkit, GateResultCaptureHolder.current());
        }
        /*
         * 成员的一句话结论：只在串行计划点名这些非闸门、非询问成员时安装。
         * 与闸门工具一样放在业务包装之后，不占配额、不进时间线。单 Agent 不装。
         */
        if (plan.isMemberConclusionEnabled()) {
            toolkit = MemberConclusionAgentTool.install(toolkit, MemberConclusionCaptureHolder.current());
        }
        Model model = new LimitingModel(
                models.open(MeterScope.console(plan.getAgentId(), plan.getModelInstanceId(), sessionId, userId)),
                budget);
        Duration wall = Duration.ofMillis(Math.max(limits.timeoutMs(), 1000L));
        Duration llmTimeout = Duration.ofMillis(Math.min(Math.max(limits.llmTimeoutMs(), 1000L), wall.toMillis()));
        Duration toolTimeout = Duration.ofMillis(Math.min(Math.max(limits.toolTimeoutMs(), 1000L), wall.toMillis()));
        // maxAttempts = 首次 + 额外重试
        int toolAttempts = Math.max(1, limits.toolMaxRetries() + 1);
        ExecutionConfig modelExec = ExecutionConfig.builder().timeout(llmTimeout).maxAttempts(1).build();
        ExecutionConfig toolExec = ExecutionConfig.builder().timeout(toolTimeout).maxAttempts(toolAttempts).build();
        String prompt = prompts.require(plan.getSystemPrompt(), plan.getLayout());
        if (scratch != null) {
            // 平台前缀与锁定段已在上方校验过；共享草稿段只追加在工具目录之后，不改受保护前缀
            prompt = prompt + MaScratchTool.promptSection();
        }
        if (plan.isGateResultEnabled()) {
            // 闸门说明只追加在本成员本轮末尾，不改受保护前缀；单 Agent / 工作流不会走到这里
            prompt = prompt + GateResultAgentTool.promptSection();
        }
        if (plan.isMemberConclusionEnabled()) {
            // 结论字段说明只追加给非闸门、非询问成员；单 Agent 与询问成员看不到这段
            prompt = prompt + MemberConclusionAgentTool.promptSection();
        }
        // RAG 检索工具只能从上下文取 Agent：@Tool 方法签名里没有 agentId。
        // 必须在 finally 清掉，否则线程池会把上一个 Agent 的身份带到下一次试跑（跨库串数据）。
        RagToolContext.bind(plan.getAgentId());
        // 停止按钮按这个会话找到本线程。必须在进入模型循环前登记，工具等待中才能被打断
        turnInterrupt.bind(sessionId);
        try (ReActAgent agent = ReActAgent.builder()
                .name(agentName(plan))
                .sysPrompt(prompt)
                .model(model)
                .toolkit(toolkit)
                .maxIters(Math.max(limits.maxRounds(), 1))
                .hook(cancelHook(sessionId))
                .stateStore(states)
                .modelExecutionConfig(modelExec)
                .toolExecutionConfig(toolExec)
                .build()) {
            // 近轮已经由 Redis 窗口拼进用户消息。这里每轮换一把状态键，避免引擎再把旧对话拼一次
            // 文件工具只能拿到 sessionId：把服务端作用域编进尾部，模型看不到运行 id / 线路号 / 主机路径
            String stateSessionId = "trial-" + sessionId + "-agent-" + plan.getAgentId()
                    + "-" + System.nanoTime();
            WorkspaceScope scope = WorkspaceScopeContext.current();
            if (scope != null && !scope.chain().isEmpty()) {
                stateSessionId = WorkspaceScopeCodec.encode(stateSessionId, scope.chain());
            }
            RuntimeContext context = RuntimeContext.builder()
                    .userId(Long.toString(userId))
                    .sessionId(stateSessionId)
                    .build();
            TrialEventCollector collector = new TrialEventCollector(progress, budget, true, sandboxSignals);
            // 终答源码回显守卫只在本轮真的写过文件时生效
            collector.watchGeneratedFiles(() -> generated.snapshot().size());
            List<AgentEvent> events = agent.streamEvents(List.of(new UserMessage(userText)), context)
                    .doOnNext(event -> {
                        throwIfCancelled(sessionId);
                        collector.accept(event);
                    })
                    .collectList()
                    .block(wall.plusSeconds(2));
            throwIfCancelled(sessionId);
            budget.assertNotTimedOut();
            // 撞限前的中途说明留在推理里，不进入终答
            if (budget.isMaxRoundsHit()) {
                collector.keepPendingAsReasoning();
            }
            budget.assertRoundsOk();
            if (events == null || events.isEmpty()) {
                throw new TrialFailure("模型没有返回结果");
            }
            TrialTurn turn = collector.finish();
            // 产物随本轮结果带走：调用方据此落 FILE 事件，刷新后仍能回放出下载卡片
            turn.setFiles(generated.snapshot());
            budget.assertRoundsOk();
            // 文本假 tool_call 且无真工具结果：失败收束，禁止半截当成功
            TextToolCallGuard.assertNoOrphanTextToolCall(turn);
            throwIfCancelled(sessionId);
            if (turn.getAssistantText() == null || turn.getAssistantText().isBlank()) {
                throw new TrialFailure("模型没有返回文本");
            }
            // 选项收口：模型没调工具时由后端把终答整理成同一份结构，并推到本块（见方法注释）
            settleChoice(plan, turn, userId, sessionId, progress);
            return turn;
        } catch (TrialFailure ex) {
            // 用户停止不按执行失败刷栈；其它已映射失败仍只在挂了 cause 时打栈
            if (!"cancelled".equals(ex.getFinishReason())) {
                logIfCaused("ReAct 执行失败（已映射） agentId=" + plan.getAgentId(), ex);
            }
            throw ex;
        } catch (RuntimeException ex) {
            TrialFailure cancelled = cancelledFailure(sessionId, ex);
            if (cancelled != null) {
                throw cancelled;
            }
            // 带 Throwable 打全栈：上层只会看到「模型调用失败」一类人话，真实 cause 只在这里可见
            log.warn("ReAct 执行失败 agentId={} type={} root={} cause={}",
                    plan.getAgentId(), ex.getClass().getSimpleName(), rootType(ex), CauseDigest.of(ex), ex);
            if (ModelStreamTimeoutException.isStreamTimeout(ex)) {
                // 流式空闲超时：失败卡与串行链都要认得出「流式响应超时」，不能降级成通用失败
                throw new TrialFailure(ModelStreamTimeoutException.SUMMARY, LimitHitReasons.TIMEOUT, ex);
            }
            if (isTimeout(ex) || System.nanoTime() >= budget.deadlineNanos()) {
                throw new TrialFailure("撞限：timeout（运行超时）", LimitHitReasons.TIMEOUT, ex);
            }
            Throwable cause = ex;
            while (cause != null) {
                if (cause instanceof TrialFailure failure) {
                    throw failure;
                }
                cause = cause.getCause();
            }
            // 网络、鉴权等按类型转成人话；不拼异常原文，避免 URL/Key 进 error_summary；
            // 但把原始异常挂成 cause，日志与追踪才能看到真正的失败点
            throw new TrialFailure(ModelCallErrors.describe(ex), LimitHitReasons.ERROR, ex);
        } finally {
            turnInterrupt.clear(sessionId);
            // 必须清：线程池复用会把上一个 Agent 的 id 带到下一轮，导致 RAG 工具查错库
            RagToolContext.clear();
        }
    }

    /**
     * 下一轮模型调用或下一次工具调用开始前停下。已经在跑的那一次由中断登记去关浏览器、打断线程。
     *
     * @param sessionId 运行会话
     */
    private Hook cancelHook(long sessionId) {
        return new Hook() {
            @Override
            public <T extends HookEvent> Mono<T> onEvent(T event) {
                if (turnInterrupt.isCancelled(sessionId)
                        && (event instanceof PreReasoningEvent || event instanceof PreActingEvent)) {
                    return Mono.error(new TrialFailure("已中断", "cancelled"));
                }
                return Mono.just(event);
            }
        };
    }

    /**
     * 用户已经点了停止时，用「已中断」结束，不写成超时或没返回文本。
     * 清掉中断标记，避免后面的落库被打断。
     *
     * @param sessionId 运行会话
     */
    private void throwIfCancelled(long sessionId) {
        if (!turnInterrupt.isCancelled(sessionId)) {
            return;
        }
        Thread.interrupted();
        throw new TrialFailure("已中断", "cancelled");
    }

    /**
     * 引擎把停止包进运行时异常时，还原成「已中断」。没被停止则返回 null，交给原来的失败映射。
     *
     * @param sessionId 运行会话
     * @param ex        引擎抛出的异常
     * @return 已中断；否则 null
     */
    private TrialFailure cancelledFailure(long sessionId, RuntimeException ex) {
        if (!turnInterrupt.isCancelled(sessionId) && !turnInterrupt.isCancelledCurrentThread()) {
            return null;
        }
        Thread.interrupted();
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof TrialFailure failure && "cancelled".equals(failure.getFinishReason())) {
                return failure;
            }
            cause = cause.getCause();
        }
        return new TrialFailure("已中断", "cancelled", ex);
    }

    /**
     * 本轮选项收口：优先用模型通过 {@code agenthub_choice} 给出的结构；
     * 没有就由后端把终答整理成同一份标准选项，再推给本块。
     *
     * <p>为什么收口放在执行器里而不是 AppService：
     * <ul>
     *   <li>只有这里同时拿到「本轮装配槽 / 叶子模型实例 / 叶子终答 / 已绑定参与者身份的 progress」；</li>
     *   <li>选项必须挂在<b>这一位专家</b>的块上（chips 在它的气泡下方），
     *       到了一轮汇总的 AppService 层已经分不清是哪一位；</li>
     *   <li>整理失败只在执行器内降级为「本轮没有 chips」，既不抛给上层，也不改这一轮成败。</li>
     * </ul>
     *
     * <p>线程边界：采集槽是请求线程放的，叶子单意图内联执行时同一线程可见；
     * 多意图 / 嵌套 / 计划执行根本没装选项工具（也不会被标记 eligible），取不到槽时直接跳过。
     *
     * @param plan      本轮装配计划（取叶子 Agent 与对话模型实例）
     * @param turn      本轮终答（整理以助手正文为输入）
     * @param userId    平台用户（整理出站的计量归属）
     * @param sessionId 会话主键
     * @param progress  参与者已绑定的出口；空表示本轮没有实时出口，只把结果留在采集槽供上层落库
     */
    private void settleChoice(TrialPlan plan, TrialTurn turn, long userId, long sessionId,
                              TrialProgress progress) {
        ChoiceCapture capture = ChoiceCaptureHolder.current();
        // 没装过选项工具（调试 / 多专家 / 方案汇总 / 计划执行）时不做任何事
        if (capture == null || !capture.isEligible() || !plan.isChoiceEnabled()) {
            return;
        }
        AgentChoice choice = capture.choice();
        // 模型已经调过工具就以工具结果为准：不要再花一次出站去「改」它已经给出的选项
        if (choice == null && trialProperties.isChoiceStructEnabled()) {
            choice = choiceCollector.collect(turn.getAssistantText(), plan.getAgentId(),
                    plan.getModelInstanceId(), userId, sessionId);
            if (choice != null) {
                // 写回采集槽：上层据此落 CHOICE 事件，刷新后仍能重建 chips
                capture.accept(choice);
            }
        }
        // 只推一次：结构不合法的结果一律不出 chip 栏，绝不编造半组按钮
        if (choice != null && progress != null) {
            progress.choice(choice);
        }
    }

    /**
     * 父 Router 只问一次该选哪些 route_key（可多意图 JSON）。不挂工具，也不写入会话状态。
     *
     * <p>不需要思考出口的调用方（调试 / 单测）走这条：与带 {@code progress} 的重载同源，
     * 只是没人接收推理。
     *
     * @param scope    父 Agent、父模型和当前会话。判定本身也是一轮模型调用
     * @param prompt   候选列表，不含密钥
     * @param userText 用户原文
     * @param limits   父 Agent 生效限制；可空则用平台默认
     * @return 模型原文；超时或失败时抛 TrialFailure
     */
    public String judge(MeterScope scope, String prompt, String userText, EffectiveLimits limits) {
        return judge(scope, prompt, userText, limits, null);
    }

    /**
     * 给平台内置的单轮提示补上 L1 平台前缀。
     *
     * <p>仅供不走 {@code SystemPromptAssembler} 的固定契约单轮使用（如主及时纠错的判定器）：
     * 这类提示是平台手拼的短提示，没有模板装配，若直接交给 {@link #evaluate} 会在
     * {@link AssembledPromptGuard#require(String)} 处被「系统提示词未带平台前缀」拦下，
     * 结果是模型一次都没请求就被降级。这里复用同一份 L1 口径补前缀，判定文案本身不改。
     *
     * @param body 平台内置提示正文
     * @return 带平台前缀的提示；开关关闭 / 无生效 L1 时原样返回
     */
    public String systemPromptWithPrefix(String body) {
        return prompts.prependBase(body);
    }

    /**
     * 判路由（带思考出口）：判定模型的真实推理经 {@code progress} 推出，与子专家同一条 reasoning 协议。
     *
     * <p>为什么不再用「只出最终一句」的黑盒调用：入口块与方案分流块也要「先真思考、再出结果」。
     * 判定结果本身是给解析器读的机器 JSON，**不能**当助手正文推给页面，
     * 因此这里只放行思考增量（见 {@link #thinkingOnly}），正文仍由返回值交给调用方解析。
     *
     * <p>能流式就流式（{@link #oneShotStreamed}）：模型边想边推，页面框内跟滚；
     * 若模型只把思考整段挂在最终消息的 ThinkingBlock 上，收尾时也会作为一段 reasoning 推出。
     * 模型确实没有思考块时什么都不推——前端因此不画思考框，不补假文案。
     *
     * @param scope    父 Agent、父模型和当前会话。判定本身也是一轮模型调用
     * @param prompt   候选列表，不含密钥
     * @param userText 用户原文
     * @param limits   父 Agent 生效限制；可空则用平台默认
     * @param progress 可空的思考出口；空则与三参版本行为一致
     * @return 模型原文；超时或失败时抛 TrialFailure
     */
    public String judge(MeterScope scope, String prompt, String userText, EffectiveLimits limits,
                        TrialProgress progress) {
        StreamedAnswer answer = oneShotStreamed(scope, "trial-router", prompt, userText, limits,
                "父模型判定超时", "路由判定失败", thinkingOnly(progress));
        return answer.text();
    }

    /**
     * 方案主「主及时纠错」的一次结构化判断：单轮、不挂工具，思考可收给调用方。
     *
     * <p>与 {@link #judge} 的差别只在出口：判定模型的正文是机器 JSON，调用方不应把它
     * 流进对话；这里把 {@code progress} 原样交给单轮采集器，由调用方传入一个只收
     * {@code reasoning} 的出口。思考仍来自模型真实的 ThinkingBlock，不补假文案。
     *
     * @param scope    方案主模型 / 会话
     * @param prompt   判定系统提示（含 JSON 契约）
     * @param userText 任务 + 交卷正文（已截断）
     * @param limits   本次判定上限（1 次 LLM、不挂工具）
     * @param progress 只收思考的出口；可空
     * @return 模型原文；超时或失败时抛 {@link TrialFailure}
     */
    public String evaluate(MeterScope scope, String prompt, String userText, EffectiveLimits limits,
                           TrialProgress progress) {
        // 判定本身是方案主自己判的结论（非机械交接）：出站要求思考，模型给了才画，不给不补
        StreamedAnswer answer = oneShotStreamed(scope, "trial-ma-main-correction", prompt, userText, limits,
                "方案主判定超时", "方案主判定失败", progress, true);
        return answer.text();
    }

    /**
     * 等待卡「停 / 答」判定：单轮、不挂工具，正文是机器 JSON，不流进对话。
     *
     * <p>与 {@link #evaluate} 同一条单轮出站能力，只换内部用途标记；不新增模型槽位。
     * 失败 / 超时由调用方按「继续」降级，不能打断主链。
     *
     * @param scope    方案模型 / 会话
     * @param prompt   判定系统提示（含 JSON 契约）
     * @param userText 当前问题 + 可选项 + 用户原话
     * @param limits   本次判定上限（1 次 LLM、不挂工具）
     * @return 模型原文；超时或失败时抛 {@link TrialFailure}
     */
    public String evaluateWaitStop(MeterScope scope, String prompt, String userText, EffectiveLimits limits) {
        StreamedAnswer answer = oneShotStreamed(scope, "trial-ma-wait-stop", prompt, userText, limits,
                "等待卡回复判定超时", "等待卡回复判定失败", null);
        return answer.text();
    }

    /**
     * 等待卡「这次选择是否已经带来所需内容」判定：单轮、不挂工具，正文是机器 JSON。
     *
     * <p>与 {@link #evaluateWaitStop} 同一条单轮出站能力，只换内部用途标记；
     * 只用于用户点选已列选项后判断「现在就续跑」还是「等用户下一条消息补内容」。
     * 失败 / 超时仍抛给调用方；调用方必须按内容未到等待，不能把失败当成内容已经到了。
     *
     * @param scope    方案模型 / 会话
     * @param prompt   判定系统提示（含 JSON 契约）
     * @param userText 当前问题 + 可选项 + 用户这次选择
     * @param limits   本次判定上限（1 次 LLM、不挂工具）
     * @return 模型原文；超时或失败时抛 {@link TrialFailure}
     */
    public String evaluateAnswerReady(MeterScope scope, String prompt, String userText, EffectiveLimits limits) {
        StreamedAnswer answer = oneShotStreamed(scope, "trial-ma-answer-ready", prompt, userText, limits,
                "回答内容判定超时", "回答内容判定失败", null);
        return answer.text();
    }

    /**
     * 方案本轮计划的「模型综述」：平台汇总发出后的一次单轮补充，不挂工具、不流进对话。
     *
     * <p>与 {@link #evaluate} 同一条单轮出站能力，只换内部用途标记：正文是机器 JSON，
     * 由调用方解析成一段短综述再挂回同一张收口卡，不能把机器 JSON 当成助手正文推出。
     * 本次调用自己的思考随返回值交给调用方，与综述一起落进同一张收口卡的 JSON，
     * 直播、刷新、回放才能读到同一段思考；没有思考块时返回空串，不补假文案。
     * 失败 / 超时由调用方按「降级为平台拼接」处理，不改变整轮已成功收口的结论。
     *
     * @param scope    方案模型 / 会话
     * @param prompt   综述系统提示（含 JSON 契约，已带平台 L1 前缀）
     * @param userText 收口 JSON 里的结构化字段（结论、检查句、线路标签、产物指针）
     * @param limits   本次综述上限（1 次 LLM、不挂工具）
     * @return 模型原文 + 本次调用的思考；超时或失败时抛 {@link TrialFailure}
     */
    public StreamedAnswer evaluateRoundSummary(MeterScope scope, String prompt, String userText,
                                               EffectiveLimits limits) {
        // 收口综述是方案主模型写的（非机械交接）：要求思考，随正文一起交回同一张收口卡
        return oneShotStreamed(scope, "trial-ma-round-summary", prompt, userText, limits,
                "方案综述超时", "方案综述失败", null, true);
    }

    /**
     * 多子终答汇总：用父 Router 模型做一轮连贯答复。不挂工具。
     * LLM span 挂在调用方当前 bind 的父步骤下（通常是 ROUTE）。
     *
     * @param scope    父 Agent、ROUTER/CHAT 模型与会话
     * @param prompt   汇总系统提示（已含平台前缀）
     * @param userText 用户原问 + 各子终答拼接
     * @param limits   父限制
     * @return 汇总正文
     */
    public String summarize(MeterScope scope, String prompt, String userText, EffectiveLimits limits) {
        return oneShot(scope, "trial-router-summarize", prompt, userText, limits,
                "父模型汇总超时", "终答汇总失败", null);
    }

    /**
     * 多子终答汇总（流式版）：同一轮父模型调用，但正文按增量推给页面。
     *
     * <p>为什么单独开一条：汇总往往要两三秒且是整轮最后一步，用户等的是「看着字出来」；
     * 一次性推全文在 MA 三栏里表现为「最后整块闪现」。这里只改投递方式，
     * 提示词、模型、限制、计量与 LLM 步骤落库与 {@link #summarize} 完全同源。
     *
     * @param scope    父 Agent、ROUTER/CHAT 模型与会话
     * @param prompt   汇总系统提示（已含平台前缀）
     * @param userText 用户原问 + 各子终答拼接
     * @param limits   父限制
     * @param progress 增量出口；非空时正文边收边推，调用方不得再整段补推
     * @return 汇总正文 + 是否已投递（true 表示正文已经推给 progress）
     * @throws TrialFailure 超时或调用失败
     */
    public StreamedAnswer summarizeStreamed(MeterScope scope, String prompt, String userText,
                                            EffectiveLimits limits, TrialProgress progress) {
        // 终答由方案主模型写出（非机械交接）：要求思考，交给 relay 挂在「方案结论：X」那一条上
        return oneShotStreamed(scope, "trial-router-summarize", prompt, userText, limits,
                "父模型汇总超时", "终答汇总失败", progress, true);
    }

    /**
     * 计划执行模式的规划调用：不挂工具，单轮产出有序步骤 JSON。
     * 与 {@link #judge} 同一条无工具路径，只是名字与失败文案不同，便于链路上一眼区分。
     *
     * <p>带 progress 是为了把规划阶段的思考也交给时间线：规划本身是一次独立的模型调用，
     * 它的推理属于「计划阶段」，与后续逐步执行的推理是两回事，前端要分开折叠展示。
     *
     * @param scope    Agent、CHAT 槽模型与会话。规划本身也是一次模型调用，照常计量
     * @param prompt   规划提示（已含平台前缀与步数上限）
     * @param userText 用户原文
     * @param limits   本 Agent 生效限制
     * @param progress 可空的增量出口；用于推出规划阶段的思考
     * @return 模型原文；调用方用 {@link com.agenthub.runtime.domain.service.modelreply.PlanOutputParser} 解析
     * @throws TrialFailure 超时或调用失败
     */
    public String plan(MeterScope scope, String prompt, String userText, EffectiveLimits limits,
                       TrialProgress progress) {
        /*
         * 规划是模型自己排的（非机械交接）：方案主的开场计划 / 补人提议、成员自己的 P&E 计划
         * 都要求这一轮能拿到思考。模型给了就经 progress 画出来；没给不补假文案。
         */
        return oneShot(scope, "trial-plan", prompt, userText, limits, "规划超时", "计划生成失败", progress, true);
    }

    /**
     * 无工具、单轮 ReAct 调用；判路由、规划与没有增量出口时的汇总共用。
     * 思考块只在引擎真的给出时经 progress 推出（规划阶段也要有可折叠思考），
     * 拿不到就不推，不编造。
     *
     * <p>要连正文一起流式推给页面时用 {@link #oneShotStreamed}，装配口径与本方法一致。
     *
     * @param progress 可空的增量出口；用于把该次单轮调用的思考交给时间线
     */
    private String oneShot(MeterScope scope, String agentName, String prompt, String userText,
                           EffectiveLimits limits, String timeoutLabel, String failLabel,
                           TrialProgress progress) {
        return oneShot(scope, agentName, prompt, userText, limits, timeoutLabel, failLabel, progress, false);
    }

    /**
     * 无工具、单轮 ReAct 调用，可要求模型返回思考；判路由、规划与没有增量出口时的汇总共用。
     *
     * @param think true 表示这类调用属于非机械交接（结论由模型自己判），出站要带思考开关；
     *              模型没给思考时仍然什么都不补，不编造
     */
    private String oneShot(MeterScope scope, String agentName, String prompt, String userText,
                           EffectiveLimits limits, String timeoutLabel, String failLabel,
                           TrialProgress progress, boolean think) {
        EffectiveLimits effective = limits != null ? limits : limitResolver.resolve(null);
        RunBudget budget = new RunBudget(effective);
        Model model = new LimitingModel(models.open(scope, think), budget);
        Duration timeout = Duration.ofMillis(Math.min(
                Math.max(effective.llmTimeoutMs(), 1000L),
                Math.max(effective.timeoutMs(), 1000L)));
        ExecutionConfig execution = ExecutionConfig.builder().timeout(timeout).maxAttempts(1).build();
        Long boundSession = bindScope(scope);
        try (ReActAgent agent = ReActAgent.builder()
                .name(agentName)
                .sysPrompt(prompts.require(prompt))
                .model(model)
                .toolkit(new Toolkit())
                .maxIters(1)
                .modelExecutionConfig(execution)
                .generateOptions(think ? thinkingOptions() : null)
                .build()) {
            Msg reply = agent.call(userText, RuntimeContext.builder().sessionId("trial-route").build())
                    .block(timeout);
            if (boundSession != null) {
                throwIfCancelled(boundSession);
            }
            if (reply == null) {
                return "";
            }
            emitThinking(reply, progress);
            return reply.getTextContent();
        } catch (TrialFailure ex) {
            logIfCaused(failLabel + "（已映射）", ex);
            throw ex;
        } catch (RuntimeException ex) {
            if (boundSession != null) {
                TrialFailure cancelled = cancelledFailure(boundSession, ex);
                if (cancelled != null) {
                    throw cancelled;
                }
            }
            // 单轮调用（判路由 / 规划 / 汇总）失败：同样带栈，否则父模型这步只会剩一句人话
            log.warn("{} type={} root={} cause={}", failLabel, ex.getClass().getSimpleName(),
                    rootType(ex), CauseDigest.of(ex), ex);
            if (ModelStreamTimeoutException.isStreamTimeout(ex)) {
                throw new TrialFailure(ModelStreamTimeoutException.SUMMARY, LimitHitReasons.TIMEOUT, ex);
            }
            if (isTimeout(ex)) {
                throw new TrialFailure("撞限：timeout（" + timeoutLabel + "）", LimitHitReasons.TIMEOUT, ex);
            }
            throw new TrialFailure(ModelCallErrors.describe(ex), LimitHitReasons.ERROR, ex);
        } finally {
            if (boundSession != null) {
                turnInterrupt.clear(boundSession);
            }
        }
    }

    /**
     * 单轮流式调用：与 {@link #oneShot} 同一套装配，只把投递换成「边收边推」。
     *
     * <p>复用 {@link TrialEventCollector}：正文增量、思考增量都走它已有的口径
     * （ThinkingBlock 才算思考、正文只进助手回答），这里不再写第二套解析。
     * collector 在收尾时若发现流里没推过正文，会自己补推一次整段，
     * 因此返回的 {@code delivered} 按「progress 非空且拿到了正文」判定：
     * 调用方据此决定是否还需要自己补推。
     *
     * @param scope      Agent、模型与会话
     * @param agentName  引擎侧 Agent 名，便于日志排查
     * @param prompt     系统提示（已含平台前缀）
     * @param userText   用户侧输入
     * @param limits     生效限制；空则用平台默认
     * @param timeoutLabel 超时文案前缀
     * @param failLabel  失败日志标签
     * @param progress   增量出口；可空，空则退化成整段返回
     * @return 正文 + 是否已投递给 progress
     * @throws TrialFailure 超时或调用失败
     */
    private StreamedAnswer oneShotStreamed(MeterScope scope, String agentName, String prompt, String userText,
                                          EffectiveLimits limits, String timeoutLabel, String failLabel,
                                          TrialProgress progress) {
        return oneShotStreamed(scope, agentName, prompt, userText, limits, timeoutLabel, failLabel, progress, false);
    }

    /**
     * 单轮流式调用，可要求模型返回思考。
     *
     * <p>开关只表达「这次要思考」：OpenAI 兼容族翻成 {@code enable_thinking}，灵积原生走
     * parameters，Messages 走 thinking 块，翻译都在 ACL 的 impl 内，这里不出现厂商字段。
     *
     * @param think true 表示本次调用属于非机械交接，出站要带思考开关
     */
    private StreamedAnswer oneShotStreamed(MeterScope scope, String agentName, String prompt, String userText,
                                          EffectiveLimits limits, String timeoutLabel, String failLabel,
                                          TrialProgress progress, boolean think) {
        EffectiveLimits effective = limits != null ? limits : limitResolver.resolve(null);
        RunBudget budget = new RunBudget(effective);
        Model model = new LimitingModel(models.open(scope, think), budget);
        Duration timeout = Duration.ofMillis(Math.min(
                Math.max(effective.llmTimeoutMs(), 1000L),
                Math.max(effective.timeoutMs(), 1000L)));
        ExecutionConfig execution = ExecutionConfig.builder().timeout(timeout).maxAttempts(1).build();
        Long boundSession = bindScope(scope);
        try (ReActAgent agent = ReActAgent.builder()
                .name(agentName)
                .sysPrompt(prompts.require(prompt))
                .model(model)
                .toolkit(new Toolkit())
                .maxIters(1)
                .hook(boundSession == null ? cancelHook(0) : cancelHook(boundSession))
                .modelExecutionConfig(execution)
                .generateOptions(think ? thinkingOptions() : null)
                .build()) {
            TrialEventCollector collector = new TrialEventCollector(progress, budget);
            List<AgentEvent> events = agent
                    .streamEvents(List.of(new UserMessage(userText)),
                            RuntimeContext.builder().sessionId("trial-route").build())
                    .doOnNext(event -> {
                        if (boundSession != null) {
                            throwIfCancelled(boundSession);
                        }
                        collector.accept(event);
                    })
                    .collectList()
                    .block(timeout);
            // 超时由预算统一判定：与 execute 一致，避免只看 block 结果而放过内部已超时
            budget.assertNotTimedOut();
            if (events == null || events.isEmpty()) {
                return StreamedAnswer.empty();
            }
            // 收尾会把「流里没推过的正文 / 思考 / 工具」补齐，因此这里拿到的就是最终正文
            TrialTurn turn = collector.finish();
            String text = turn.getAssistantText() == null ? "" : turn.getAssistantText();
            // 本次调用自己的思考（仅 ThinkingBlock）：调用方按需挂到自己的卡片上，不混进正文
            return new StreamedAnswer(text, progress != null && !text.isBlank(), reasoningTextOf(turn));
        } catch (TrialFailure ex) {
            logIfCaused(failLabel + "（已映射）", ex);
            throw ex;
        } catch (RuntimeException ex) {
            if (boundSession != null) {
                TrialFailure cancelled = cancelledFailure(boundSession, ex);
                if (cancelled != null) {
                    throw cancelled;
                }
            }
            // 与 oneShot 同口径：带栈记录真实的出站失败点
            log.warn("{} type={} root={} cause={}", failLabel, ex.getClass().getSimpleName(),
                    rootType(ex), CauseDigest.of(ex), ex);
            if (ModelStreamTimeoutException.isStreamTimeout(ex)) {
                throw new TrialFailure(ModelStreamTimeoutException.SUMMARY, LimitHitReasons.TIMEOUT, ex);
            }
            if (isTimeout(ex) || System.nanoTime() >= budget.deadlineNanos()) {
                throw new TrialFailure("撞限：timeout（" + timeoutLabel + "）", LimitHitReasons.TIMEOUT, ex);
            }
            throw new TrialFailure(ModelCallErrors.describe(ex), LimitHitReasons.ERROR, ex);
        } finally {
            if (boundSession != null) {
                turnInterrupt.clear(boundSession);
            }
        }
    }

    /**
     * 非机械交接的单轮生成参数：只要思考，不改其它采样口径。
     *
     * <p>传 null 表示沿用引擎与模型的默认值（与改前逐字一致）。
     *
     * @return 带思考预算的生成参数
     */
    private static GenerateOptions thinkingOptions() {
        return GenerateOptions.builder().thinkingBudget(THINKING_BUDGET).build();
    }

    /**
     * 取本轮单轮调用自己的思考正文：只认 REASONING trace，按事件顺序拼接。
     *
     * <p>思考可能来自流式 ThinkingBlock，也可能只在最终消息上出现；两种都由
     * {@link TrialEventCollector#finish()} 收进同一个 traces。没有思考时返回空串，
     * 调用方据此不画空折叠行，也不补假文案。
     *
     * @param turn 本次单轮调用的结果；可空
     * @return 思考正文；没有时为空串
     */
    private static String reasoningTextOf(TrialTurn turn) {
        if (turn == null || turn.getTraces() == null || turn.getTraces().isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (TrialTrace trace : turn.getTraces()) {
            if (trace == null || trace.getType() != EventType.REASONING) {
                continue;
            }
            String text = trace.getContent();
            if (text == null || text.isBlank()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(text.trim());
        }
        return out.toString();
    }

    /**
     * 有会话号才登记中断。单测或没有会话的调用不占登记。
     *
     * @param scope 计量范围，可空
     * @return 已登记的会话；没登记时为 null
     */
    private Long bindScope(MeterScope scope) {
        Long sessionId = scope == null ? null : scope.sessionId();
        if (sessionId == null || sessionId <= 0) {
            return null;
        }
        turnInterrupt.bind(sessionId);
        return sessionId;
    }

    /**
     * 单轮流式调用的结果。
     *
     * @param text      正文；空串表示模型没给出可用内容
     * @param delivered 正文是否已经推给 progress（true 时调用方禁止再整段补推，否则页面重影）
     * @param thinking  本次调用自己的思考（仅 ThinkingBlock）；没有思考块时为空串
     */
    public record StreamedAnswer(String text, boolean delivered, String thinking) {

        /** 兼容旧调用：只关心正文与投递状态时，思考按空串处理。 */
        public StreamedAnswer(String text, boolean delivered) {
            this(text, delivered, "");
        }

        /**
         * 流里一条事件都没有：既没有正文也没有可投递内容。
         *
         * @return 空结果
         */
        public static StreamedAnswer empty() {
            return new StreamedAnswer("", false, "");
        }
    }

    /**
     * 判定 / 选优调用的进度出口：只放行思考，正文、路由、工具一律不转发给用户。
     *
     * <p>这类单轮调用的正文是给解析器读的机器 JSON，绝不能进消息流；但模型的思考属于
     * 「这一步怎么判的」，入口块与方案分流块都要先出可折叠思考、再出结果句。
     * 因此 phase 只透传 reasoning，reasoning 原样透传；路由行仍只由真正分发的那一步写。
     *
     * @param progress 下游出口；可空
     * @return 只放行思考的出口；入参为空时返回 null
     */
    static TrialProgress thinkingOnly(TrialProgress progress) {
        if (progress == null) {
            return null;
        }
        return new TrialProgress() {
            @Override
            public void phase(String phase) {
                // 只转发「思考中」：判定调用没有可见正文，answering 会让状态条空转
                if ("reasoning".equals(phase)) {
                    progress.phase(phase);
                }
            }

            @Override
            public void route(String summary) {
                // 判定调用不产生新的参与者：路由行只能由真正分发的那一步推
            }

            @Override
            public void reasoning(String delta) {
                // 入口 / 方案分流的真实思考：直播与「刷新后仍在」都靠这一段
                progress.reasoning(delta);
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
                // 单轮判定不挂工具，真出现也不该进页面
            }

            @Override
            public void assistant(String delta) {
                // 判定正文是机器 JSON，进正文会污染消息流
            }
        };
    }

    /**
     * 单轮调用不带增量流，思考只可能出现在最终消息的 ThinkingBlock 上。
     * 这里把它作为一段 reasoning 推出，让「规划阶段」在页面上有可折叠的思考区；
     * 模型没给思考块时什么都不推。
     *
     * @param reply    模型最终消息
     * @param progress 可空的增量出口
     */
    private void emitThinking(Msg reply, TrialProgress progress) {
        if (progress == null || reply == null) {
            return;
        }
        List<ContentBlock> blocks = reply.getContent();
        if (blocks == null || blocks.isEmpty()) {
            return;
        }
        for (ContentBlock block : blocks) {
            // 只认 ThinkingBlock：普通正文即使像思考也只属于回答，不能混进思考区
            if (block instanceof ThinkingBlock thinking
                    && thinking.getThinking() != null
                    && !thinking.getThinking().isBlank()) {
                progress.phase("reasoning");
                progress.reasoning(thinking.getThinking());
            }
        }
    }

    /**
     * 只在失败带了原始 cause 时补一条带栈 WARN。
     *
     * <p>为什么要区分：{@link TrialFailure} 既可能是「撞限」「未绑模型」这类正常业务拒绝，
     * 也可能是上游真炸了才被包成人话。前者打栈只会把控制台刷满噪音，后者没有栈就查不出原因。
     *
     * @param label 日志标签，含定位 id
     * @param failure 已映射的失败
     */
    private static void logIfCaused(String label, TrialFailure failure) {
        if (failure == null || failure.getCause() == null) {
            return;
        }
        log.warn("{} msg={} cause={}", label, failure.getMessage(), CauseDigest.of(failure.getCause()), failure);
    }

    /**
     * 日志只记最内层类型名，方便对照 obs 的 SocketException 等，不打 message。
     */
    private static String rootType(Throwable error) {
        Throwable cursor = error;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return cursor.getClass().getSimpleName();
    }

    private String agentName(TrialPlan plan) {
        String raw = plan.getAgentName() == null ? "" : plan.getAgentName().trim();
        String cleaned = raw.replaceAll("[^A-Za-z0-9_\\-]", "_");
        if (cleaned.isBlank() || cleaned.chars().allMatch(ch -> ch == '_')) {
            return "agent-" + plan.getAgentId();
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    /**
     * 丢掉该试跑会话在进程内的短期记忆。键前缀与执行时的 sessionId 一致。
     *
     * @param userId    平台用户
     * @param sessionId 试跑会话
     */
    public void forget(long userId, long sessionId) {
        String user = Long.toString(userId);
        String prefix = "trial-" + sessionId + "-";
        for (String key : List.copyOf(states.listSessionIds(user))) {
            if (key != null && key.startsWith(prefix)) {
                states.delete(user, key);
            }
        }
    }

    private boolean isTimeout(RuntimeException ex) {
        if (ex.getClass().getName().contains("Timeout")) {
            return true;
        }
        String message = ex.getMessage();
        return message != null && message.startsWith("Timeout on blocking read");
    }
}
