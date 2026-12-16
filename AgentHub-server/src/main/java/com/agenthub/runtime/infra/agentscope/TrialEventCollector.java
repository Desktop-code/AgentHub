package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.TrialTrace;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.FinalAnswerSourceGuard;
import com.agenthub.runtime.domain.service.InternalToolNames;
import com.agenthub.runtime.domain.service.limit.RunBudget;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.agenthub.runtime.domain.service.TrialTraceAccumulator;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallMarker;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallSignals;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.ChatUsage;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;

/**
 * 把 AgentScope 事件收成可落库的一轮结果。所属域：runtime 的 infra。
 * ThinkingBlock 记 reasoning。工具调用之前的普通正文也记 reasoning：那是为了继续调工具说的中途说明，不是终稿。
 * 只有最后一次工具之后留下的正文才是终答。
 *
 * <p>正文按真实增量推给前端，但工具前的这段先「压后定性」：确认要调工具就整段进思考，
 * 确认是终答再逐条 delta 放出。这样既不会出现「正文闪一截又消失」，也不做假打字。
 * 终答若把已落盘文件的整份源码再贴一遍，收尾按 {@link FinalAnswerSourceGuard} 摘掉并补一句说明。
 */
public final class TrialEventCollector {

    private final TrialTraceAccumulator traces = new TrialTraceAccumulator();
    private final TrialProgress progress;
    private final RunBudget budget;
    /**
     * 本轮容器调用信号；可空。
     *
     * <p>工具结果包装层按 toolCallId 记下「这条调用走了容器」，这里在结果结束时取走，
     * 落到本次 trace 并决定调用行是否带【容器】。为空时按「未采集」处理，不显示标记。
     */
    private final SandboxCallSignals sandboxSignals;
    /**
     * true：ReAct 多轮。正文同样边生成边推，但一旦开始调工具就把已推那段撤回、改记推理。
     * false：无工具单轮调用，正文按增量直接当终答推。
     */
    private final boolean narrationBeforeTool;
    /** 构造时取走当前 trace。工具事件若换线程，仍写到同一次调用上 */
    private final TrialSpanSink obsSpans = TrialSpanSink.capture();
    /** 最近一次工具之后的正文。后面若又调工具，整段改记 reasoning，不进终答 */
    private final StringBuilder pendingText = new StringBuilder();
    private final List<String> messageThinking = new ArrayList<>();
    /** 已经归进推理的最后一段中途说明。终态消息若原样再带一次，不能再当成终答 */
    private String lastFlushedNarration = "";
    private String assistantText;
    private Integer promptTokens;
    private Integer completionTokens;
    /**
     * 当前这一段待定正文是否已经按增量推给前端。
     *
     * <p>正文会边生成边推；若随后开始调工具，这段会被撤回并改记推理，
     * 这里必须在撤回时清零，收尾才不会再整段补一次。为 false 时说明模型没走流式
     * （或这段是新一段），终答仍由 {@link #finish()} 整段补发。
     */
    private boolean pendingStreamed;
    private int emittedTools;

    /*
     * —— 工具前中途说明的「先压后定性」——
     *
     * 模型在调工具前常先说一句「让我看一下…」。这句话与终答在流里长得一模一样，
     * 只有等工具调用真的出现才知道它是中途说明。上一版先按正文推出去、出现工具再撤回，
     * 用户就会看到正文闪一截又消失（检查连读工作区时每轮闪一次）。
     *
     * 现在：带工具的轮次先压住这段字，确认要调工具就整段进思考；确认是终答再按真实增量
     * （逐条 delta，不是拼成一段）放出。压字有上限，避免终答迟迟不出现：
     * 超过 {@link #HOLD_RELEASE_CHARS} 字或 {@link #HOLD_RELEASE_NANOS} 仍未出现工具，
     * 就按终答开始流式；一旦压住的内容里出现代码围栏，则一直压到工具或收尾
     * （在思考里起草源码时不能先把半份源码闪进正文）。
     */
    /** 压字放行下限：常见中途说明都在这个长度以内 */
    private static final int HOLD_RELEASE_CHARS = 120;
    /** 压字放行时限：模型出字很慢时也要让短终答出现，不能一直等到本轮结束 */
    private static final long HOLD_RELEASE_NANOS = 1_500_000_000L;
    /** 代码围栏：出现即视为「可能正在起草源码」，不再按字数 / 时间放行 */
    private static final String CODE_FENCE = "```";

    private final StringBuilder heldText = new StringBuilder();
    private final List<String> heldDeltas = new ArrayList<>();
    private long heldSinceNanos;
    /** 本段是否已经放行成正文：放行后同一段不再回压，直到下一次工具重新开始 */
    private boolean heldReleased;
    /** 本轮已写出的文件数：终答源码回显守卫只在真有产物时生效 */
    private IntSupplier writtenFiles = () -> 0;

    /**
     * 单测和同步收集用，不推增量。
     */
    public TrialEventCollector() {
        this(null, null, true);
    }

    /**
     * @param progress 边收边推。可空，空则只在结束时返回整轮
     */
    public TrialEventCollector(TrialProgress progress) {
        this(progress, null, true);
    }

    /**
     * 无工具单轮：正文增量直接当终答推。ReAct 多轮要走 {@link #TrialEventCollector(TrialProgress, RunBudget, boolean)}。
     *
     * @param progress 边收边推。可空
     * @param budget   可空；有则把超轮事件记成撞限
     */
    public TrialEventCollector(TrialProgress progress, RunBudget budget) {
        this(progress, budget, false);
    }

    /**
     * @param progress            边收边推。可空
     * @param budget              可空；有则把超轮事件记成撞限
     * @param narrationBeforeTool true 表示这一轮带工具：工具前的中途说明先压住，
     *                            确认要调工具就整段进思考，确认是终答再按真实增量放出
     */
    public TrialEventCollector(TrialProgress progress, RunBudget budget, boolean narrationBeforeTool) {
        this(progress, budget, narrationBeforeTool, null);
    }

    /**
     * @param progress            边收边推。可空
     * @param budget              可空；有则把超轮事件记成撞限
     * @param narrationBeforeTool true 表示这一轮带工具：工具前的中途说明先压住
     * @param sandboxSignals      本轮容器调用信号表，可空；空时所有调用行都不显示【容器】
     */
    public TrialEventCollector(TrialProgress progress, RunBudget budget, boolean narrationBeforeTool,
                               SandboxCallSignals sandboxSignals) {
        this.progress = progress;
        this.budget = budget;
        this.narrationBeforeTool = narrationBeforeTool;
        this.sandboxSignals = sandboxSignals;
    }

    /**
     * 观察本轮产物数量，供终答源码回显守卫判断「工具已经落盘」。
     *
     * @param supplier 取当前已写文件数；可空（空 = 0）
     */
    public void watchGeneratedFiles(IntSupplier supplier) {
        this.writtenFiles = supplier == null ? () -> 0 : supplier;
    }

    /**
     * @param events 一轮 streamEvents，可空
     * @return 助手正文、token、按顺序的思考和工具
     */
    public static TrialTurn collect(List<AgentEvent> events) {
        TrialEventCollector collector = new TrialEventCollector();
        if (events != null) {
            for (AgentEvent event : events) {
                collector.accept(event);
            }
        }
        return collector.finish();
    }

    /**
     * 收一条引擎事件。思考和正文增量会立刻交给 progress。
     *
     * @param event AgentScope 事件，可空
     */
    public void accept(AgentEvent event) {
        if (event == null || event.getType() == null) {
            return;
        }
        switch (event.getType()) {
            case THINKING_BLOCK_DELTA -> thinkingDelta(event);
            case THINKING_BLOCK_END -> traces.onThinkingEnd();
            case TOOL_CALL_START -> toolStart(event);
            case TOOL_CALL_DELTA -> toolArg(event);
            case TOOL_RESULT_TEXT_DELTA -> toolDelta(event);
            case TOOL_RESULT_END -> toolEnd(event);
            case TEXT_BLOCK_DELTA -> textDelta(event);
            case AGENT_RESULT -> agentResult(event);
            case EXCEED_MAX_ITERS -> markMaxRounds(event);
            default -> {
                // 生命周期事件不入库
            }
        }
    }

    private void markMaxRounds(AgentEvent event) {
        if (budget != null && event instanceof ExceedMaxItersEvent) {
            budget.markMaxRounds();
        }
    }

    /**
     * 收尾。流里没推过的最终思考和正文在这里补一次，避免只有整包结果时前端空白。
     * 终答只取最后一次工具之后的正文，中途说明留在推理里。
     *
     * @return 助手正文、token、按顺序的思考和工具
     */
    public TrialTurn finish() {
        // 压着的中途说明 / 终答先定性：还没出现工具，按终答放行（逐条真实增量）
        releaseHeldAsAssistant();
        // 终答这一段是否已经边生成边推过：推过就不能在收尾再整段补一次（否则重影）
        boolean finalStreamed = pendingStreamed;
        settleAnswer();
        stripEchoedSource(finalStreamed);
        boolean streamedReasoning = traces.hasReasoning();
        TrialTurn turn = toTurn();
        if (progress == null) {
            return turn;
        }
        if (!streamedReasoning && turn.getTraces() != null) {
            for (TrialTrace trace : turn.getTraces()) {
                if (trace.getType() == EventType.REASONING && trace.getContent() != null && !trace.getContent().isBlank()) {
                    progress.phase("reasoning");
                    progress.reasoning(trace.getContent());
                }
            }
        }
        emitNewTools(turn.getTraces());
        if (!finalStreamed && turn.getAssistantText() != null && !turn.getAssistantText().isBlank()) {
            progress.phase("answering");
            progress.assistant(turn.getAssistantText());
        }
        return turn;
    }

    /**
     * 终答源码回显守卫：本轮写过文件时，摘掉末尾整份源码，只留交付说明。
     *
     * <p>已经按增量推过的原文用撤回通道精确摘除（后端给出的就是原文后缀）；
     * 撤回对不上时前端原地不动，不会把正文删花。
     *
     * @param finalStreamed 终答是否已经按增量推给前端
     */
    private void stripEchoedSource(boolean finalStreamed) {
        FinalAnswerSourceGuard.Result guarded = FinalAnswerSourceGuard.guard(assistantText, writtenFiles.getAsInt());
        if (!guarded.changed()) {
            return;
        }
        assistantText = guarded.text();
        if (finalStreamed && progress != null) {
            progress.assistantRetracted(guarded.removed());
            progress.phase("answering");
            progress.assistant("\n\n" + FinalAnswerSourceGuard.NOTE);
        }
    }

    /**
     * 撞限或中断收尾前调用：还没跟工具的那段正文归入推理，避免被当成终答。
     * 已经归过的段落不会再推一遍。
     */
    public void keepPendingAsReasoning() {
        flushHeldAsReasoning();
        flushPendingAsReasoning();
    }

    private TrialTurn toTurn() {
        // 流式思考优先。只有流里完全没有思考时，才采用最终消息上的 ThinkingBlock
        if (!traces.hasReasoning()) {
            traces.prependReasoningIfAbsent(messageThinking);
        }
        TrialTurn turn = new TrialTurn();
        turn.setAssistantText(assistantText == null ? "" : assistantText);
        turn.setPromptTokens(promptTokens);
        turn.setCompletionTokens(completionTokens);
        // 落库时间线与 SSE 同截时用；obs 读 traces 原文
        if (budget != null) {
            turn.setToolResultMaxChars(budget.limits().toolResultMaxChars());
        }
        turn.setTraces(traces.finish());
        return turn;
    }

    private void thinkingDelta(AgentEvent event) {
        if (event instanceof ThinkingBlockDeltaEvent delta && delta.getDelta() != null) {
            traces.onThinkingDelta(delta.getDelta());
            if (progress != null && !delta.getDelta().isEmpty()) {
                progress.phase("reasoning");
                progress.reasoning(delta.getDelta());
            }
        }
    }

    private void toolStart(AgentEvent event) {
        if (event instanceof ToolCallStartEvent start) {
            /*
             * 工具前的正文是中途说明：压着的整段直接进推理（从未进过正文，用户看不到闪现），
             * 已经放行成正文的那一段再按撤回通道摘回推理。
             */
            flushHeldAsReasoning();
            flushPendingAsReasoning();
            traces.onToolStart(start.getToolCallId(), start.getToolCallName());
            /*
             * 平台内部工具（选项提交）对用户不可见：连「正在调用」胶囊都不画，
             * 前端只该看到正文与 chips。obs 也不开 span，避免 Trace 里出现一条无名机器调用。
             */
            if (InternalToolNames.isQuiet(start.getToolCallName())) {
                return;
            }
            obsSpans.onStart(start.getToolCallId(), start.getToolCallName());
            if (progress != null) {
                progress.phase("tool");
                /*
                 * 同步推一条「工具开始」：前端据此先画「正在调用 xxx…」胶囊。
                 * 只有这里（引擎真的开始执行工具）才是这条事件的正确时机；
                 * 结果到达时 toolEnd 会用同一个工具名把胶囊补成成功 / 失败。
                 */
                progress.toolStart(start.getToolCallName());
            }
        }
    }

    private void toolArg(AgentEvent event) {
        if (event instanceof ToolCallDeltaEvent delta) {
            traces.onToolArgDelta(delta.getToolCallId(), delta.getToolCallName(), delta.getDelta());
        }
    }

    private void toolDelta(AgentEvent event) {
        if (event instanceof ToolResultTextDeltaEvent delta) {
            traces.onToolResultDelta(delta.getToolCallId(), delta.getToolCallName(), delta.getDelta());
        }
    }

    private void toolEnd(AgentEvent event) {
        if (!(event instanceof ToolResultEndEvent end)) {
            return;
        }
        boolean success = end.getState() == ToolResultState.SUCCESS;
        TrialTrace tool = traces.onToolResultEnd(end.getToolCallId(), end.getToolCallName(), success);
        // 静音工具：onToolResultEnd 已返回 null，这里不再落进度 / 不再计数
        if (InternalToolNames.isQuiet(end.getToolCallName())) {
            return;
        }
        // 信号只对这一条调用有效：取走即删除，后续同名但已降级为目录的调用不会被误标
        boolean container = sandboxSignals != null && sandboxSignals.takeContainer(end.getToolCallId());
        if (tool != null) {
            tool.setSandboxMode(container ? SandboxMode.CONTAINER : null);
        }
        obsSpans.onEnd(end.getToolCallId(), end.getToolCallName(), tool);
        emittedTools++;
        if (progress != null && tool != null) {
            progress.phase("tool");
            // 时间线与回灌同截，避免暗示模型看见了未回灌全文；obs span 仍用 traces 原文
            String body = displayToolResult(tool.getContent());
            progress.tool(tool.getName(), tool.getArguments(),
                    SandboxCallMarker.markIfContainer(withFirstFailure(body, tool.isSuccess()), container),
                    tool.isSuccess());
        }
    }

    /**
     * 失败结果后面附上本轮首错，让「胶囊详情」与「完整链路」都能看到真正的第一次异常。
     *
     * <p>为什么必须附：熔断文案（{@code consecutive_fail_abort}）只说明次数，
     * 后续每一路失败都只写这一句，首错就被盖掉了。这里把 {@link RunBudget#firstFailure()}
     * 拼在失败结果末尾；成功结果不附，避免噪音。
     *
     * @param body    工具结果正文（已脱敏）
     * @param success 是否成功
     * @return 需要展示的结果正文
     */
    private String withFirstFailure(String body, boolean success) {
        if (success || budget == null) {
            return body;
        }
        RunBudget.FirstFailure first = budget.firstFailure();
        if (first == null) {
            return body;
        }
        String raw = body == null ? "" : body.trim();
        // 首错本身已在正文里（第一次失败那条）就不重复拼
        if (!first.detail().isBlank() && raw.contains(first.detail())) {
            return raw;
        }
        String note = "首次失败原因（" + first.kind() + "）：" + first.detail();
        return raw.isEmpty() ? note : raw + "\n\n" + note;
    }

    private void textDelta(AgentEvent event) {
        if (!(event instanceof TextBlockDeltaEvent delta) || delta.getDelta() == null || delta.getDelta().isEmpty()) {
            return;
        }
        /*
         * 带工具的轮次先压住，等「真出现工具」或「确认是终答」再定性：
         * 直接按正文推出去、出现工具再撤回，会让中途说明在正文里闪一截又消失。
         * 放行后同一段按真实增量继续边生成边推，直到下次工具重新开始压。
         */
        if (narrationBeforeTool && !heldReleased) {
            holdText(delta.getDelta());
            return;
        }
        emitAssistant(delta.getDelta());
    }

    /**
     * 把一段待定正文按正文推给前端，并累计进终答缓冲。
     *
     * @param delta 真实增量
     */
    private void emitAssistant(String delta) {
        if (progress != null) {
            progress.phase("answering");
            progress.assistant(delta);
        }
        pendingStreamed = true;
        pendingText.append(delta);
    }

    /**
     * 压住一段工具前还不确定的正文。
     *
     * @param delta 真实增量
     */
    private void holdText(String delta) {
        if (heldDeltas.isEmpty()) {
            heldSinceNanos = System.nanoTime();
        }
        heldDeltas.add(delta);
        heldText.append(delta);
        if (shouldReleaseHeld()) {
            releaseHeldAsAssistant();
        }
    }

    /**
     * 压着的这段字能否按终答放行。
     *
     * <p>出现代码围栏时一直压住：模型常在思考里起草整份源码再调写入工具，
     * 放行会把半份源码闪进正文；这类内容只会在工具开始或收尾时定性。
     *
     * @return true 表示可以开始按终答流式
     */
    private boolean shouldReleaseHeld() {
        if (heldText.indexOf(CODE_FENCE) >= 0) {
            return false;
        }
        if (heldText.length() >= HOLD_RELEASE_CHARS) {
            return true;
        }
        return System.nanoTime() - heldSinceNanos >= HOLD_RELEASE_NANOS;
    }

    /**
     * 把压着的这段按终答放行：逐条真实增量交给前端，再累计进终答缓冲。
     * 之后同一段不再回压，直到下一次工具开始。
     */
    private void releaseHeldAsAssistant() {
        if (heldDeltas.isEmpty()) {
            return;
        }
        List<String> parts = new ArrayList<>(heldDeltas);
        heldDeltas.clear();
        heldText.setLength(0);
        heldSinceNanos = 0L;
        heldReleased = true;
        boolean first = true;
        for (String part : parts) {
            if (progress != null) {
                if (first) {
                    progress.phase("answering");
                }
                progress.assistant(part);
            }
            first = false;
            pendingStreamed = true;
            pendingText.append(part);
        }
    }

    /**
     * 把压着的这段整段记成推理：工具真的开始了，说明它只是中途说明。
     * 这段从未进过正文，所以不需要撤回。
     */
    private void flushHeldAsReasoning() {
        if (heldText.isEmpty()) {
            resetHeld();
            return;
        }
        String text = heldText.toString();
        resetHeld();
        if (text.isBlank()) {
            return;
        }
        lastFlushedNarration = text;
        traces.onThinkingDelta(text);
        traces.onThinkingEnd();
        if (progress != null) {
            progress.phase("reasoning");
            progress.reasoning(text);
        }
    }

    /** 清空压字段并允许下一段重新开始压。 */
    private void resetHeld() {
        heldDeltas.clear();
        heldText.setLength(0);
        heldSinceNanos = 0L;
        heldReleased = false;
    }

    /**
     * 终答只保留「最后一次工具之后」的正文。
     * 引擎在结束消息里若把已经归进推理的中途说明再带一遍，这里丢掉，避免同一段出现两次。
     */
    private void settleAnswer() {
        String pending = pendingText.toString();
        pendingText.setLength(0);
        if (!pending.isBlank()) {
            assistantText = pending;
            return;
        }
        if (assistantText != null && !assistantText.isBlank() && assistantText.equals(lastFlushedNarration)) {
            assistantText = "";
        }
    }

    /**
     * 把尚未定性的正文整段记成推理，并清空缓冲。空白不产生步骤。
     *
     * <p>这段字此前已按正文增量推给前端（{@link #pendingStreamed}）：先撤回，
     * 再补一条推理，直播画面才与落库时间线一致，不会在终止时把中途说明当成终答。
     */
    private void flushPendingAsReasoning() {
        String text = pendingText.toString();
        pendingText.setLength(0);
        boolean streamed = pendingStreamed;
        pendingStreamed = false;
        if (text.isBlank()) {
            return;
        }
        lastFlushedNarration = text;
        traces.onThinkingDelta(text);
        traces.onThinkingEnd();
        if (progress != null) {
            if (streamed) {
                progress.assistantRetracted(text);
            }
            progress.phase("reasoning");
            progress.reasoning(text);
        }
    }

    /**
     * 工具结束时把新增的那条推出去。参数已在累积器里脱敏。
     */
    private void emitNewTools(List<TrialTrace> all) {
        if (progress == null || all == null) {
            return;
        }
        int seen = 0;
        for (TrialTrace trace : all) {
            if (trace.getType() != EventType.TOOL) {
                continue;
            }
            seen++;
            if (seen <= emittedTools) {
                continue;
            }
            progress.phase("tool");
            // 补推的这条也要带首错：熔断短路常从这条路进来，不带就只剩一句「撞限」
            // 容器标记只认这条 trace 自己的 sandboxMode；未采集到（null）就按不标处理
            boolean container = trace.getSandboxMode() == SandboxMode.CONTAINER;
            progress.tool(trace.getName(), trace.getArguments(),
                    SandboxCallMarker.markIfContainer(
                            withFirstFailure(displayToolResult(trace.getContent()), trace.isSuccess()), container),
                    trace.isSuccess());
        }
        emittedTools = seen;
    }

    /**
     * 试跑时间线展示用：与 {@link ToolResultClipper} 回灌规则一致。
     * traces / obs 仍保留未按 tool_result_max_chars 截断的正文。
     */
    private String displayToolResult(String raw) {
        if (budget == null) {
            return raw;
        }
        return ToolResultClipper.clipText(raw, budget.limits().toolResultMaxChars());
    }

    private void agentResult(AgentEvent event) {
        if (!(event instanceof AgentResultEvent result) || result.getResult() == null) {
            return;
        }
        // 模型没有后续工具了：压着的那段就是终答，按真实增量放行
        releaseHeldAsAssistant();
        Msg msg = result.getResult();
        // 仅在没有流式正文时兜底。有增量时以最后一次工具之后的缓冲为准，避免整段历史被当成终答
        if (pendingText.isEmpty() && (assistantText == null || assistantText.isBlank())) {
            assistantText = msg.getTextContent();
        }
        applyUsage(msg.getChatUsage() != null ? msg.getChatUsage() : msg.getUsage());
        messageThinking.clear();
        messageThinking.addAll(thinkingBlocks(msg));
    }

    /**
     * 只认 ThinkingBlock。文本块不算思考。
     */
    private List<String> thinkingBlocks(Msg msg) {
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        List<String> found = new ArrayList<>();
        for (ContentBlock block : blocks) {
            if (block instanceof ThinkingBlock thinking
                    && thinking.getThinking() != null
                    && !thinking.getThinking().isBlank()) {
                found.add(thinking.getThinking());
            }
        }
        return found;
    }

    private void applyUsage(ChatUsage usage) {
        if (usage == null) {
            return;
        }
        if (usage.getInputTokens() >= 0) {
            turnTokens(usage.getInputTokens(), true);
        }
        if (usage.getOutputTokens() >= 0) {
            turnTokens(usage.getOutputTokens(), false);
        }
    }

    private void turnTokens(int value, boolean prompt) {
        if (prompt) {
            promptTokens = value;
        } else {
            completionTokens = value;
        }
    }

    /**
     * 给单测看最终步骤里有没有 reasoning。生产路径用 {@link #collect(List)}。
     *
     * @param traces 已收集步骤
     * @return 存在 reasoning 时为 true
     */
    public static boolean hasReasoning(List<TrialTrace> traces) {
        if (traces == null) {
            return false;
        }
        return traces.stream().anyMatch(item -> item.getType() == EventType.REASONING);
    }
}
