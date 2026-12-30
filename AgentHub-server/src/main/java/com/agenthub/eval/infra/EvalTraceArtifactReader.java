package com.agenthub.eval.infra;

import com.agenthub.common.api.PageResult;
import com.agenthub.common.text.TextClip;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.service.EvalProcessChecks;
import com.agenthub.obs.domain.model.ObsSpan;
import com.agenthub.obs.domain.model.ObsStatus;
import com.agenthub.obs.domain.model.ObsTrace;
import com.agenthub.obs.domain.model.ObsTraceQuery;
import com.agenthub.obs.domain.model.SpanType;
import com.agenthub.obs.domain.repository.ObsSpanRepository;
import com.agenthub.obs.domain.repository.ObsTraceRepository;
import com.agenthub.obs.domain.service.ObsAttrs;
import com.agenthub.obs.domain.service.ObsTexts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从这次评测会话对应的调用追踪回填产物过程字段。所属域：eval 的 infra。
 * <p>只读 obs 仓储，不另存追踪、不改观测写入。追踪缺失或字段缺失时留空，
 * 禁止把工具失败写成成功、禁止把缓存命中默认写成否、禁止编造结束原因。
 * <p>工具入参沿用 {@link ObsTexts#mask}，与调用追踪落库打码同一套规则。
 */
@Slf4j
@Component
public class EvalTraceArtifactReader {

    /** 入参摘要上限，避免 artifact_summary_json 膨胀 */
    static final int ARGS_DIGEST_MAX = 256;

    private final ObsTraceRepository traces;
    private final ObsSpanRepository spans;
    private final ObjectMapper json;

    /**
     * @param traces 只读拉会话下的 trace
     * @param spans  只读拉步骤
     * @param json   解析 attrs / usage
     */
    public EvalTraceArtifactReader(ObsTraceRepository traces, ObsSpanRepository spans, ObjectMapper json) {
        this.traces = traces;
        this.spans = spans;
        this.json = json;
    }

    /**
     * 按会话拉取本次运行的追踪并回填产物。obs 不可用时只打日志，过程字段保持空。
     *
     * @param artifact  已写入会话终态的产物，非空
     * @param sessionId 评测会话 id
     */
    public void fill(EvalArtifact artifact, String sessionId) {
        if (artifact == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            long id = Long.parseLong(sessionId);
            List<ObsTrace> rows = loadTraces(id);
            if (rows.isEmpty()) {
                return;
            }
            List<ObsSpan> allSpans = new ArrayList<>();
            // page 按开始时间倒序；回填工具序列时改成时间正序，避免多轮顺序反了
            for (int i = rows.size() - 1; i >= 0; i--) {
                ObsTrace trace = rows.get(i);
                if (trace == null || trace.getTraceId() == null || trace.getTraceId().isBlank()) {
                    continue;
                }
                List<ObsSpan> one = spans.listByTraceId(trace.getTraceId());
                if (one != null) {
                    allSpans.addAll(one);
                }
            }
            fillFrom(artifact, rows, allSpans);
        } catch (RuntimeException ex) {
            log.warn("评测从调用追踪回填产物失败 session={}：{}", sessionId, ex.getMessage());
        }
    }

    /**
     * 只回填这一条调用追踪上的产物。线上打分按轮次取数，不能把同会话其它轮次混进来。
     *
     * @param artifact 产物，非空
     * @param traceId  这次调用追踪
     */
    public void fillByTraceId(EvalArtifact artifact, String traceId) {
        if (artifact == null || traceId == null || traceId.isBlank()) {
            return;
        }
        try {
            ObsTrace trace = traces.findByTraceId(traceId.trim()).orElse(null);
            if (trace == null) {
                return;
            }
            List<ObsSpan> spanRows = spans.listByTraceId(trace.getTraceId());
            fillFrom(artifact, List.of(trace), spanRows == null ? List.of() : spanRows);
            if (artifact.getLatencyMs() == null) {
                artifact.setLatencyMs(trace.getLatencyMs());
            }
        } catch (RuntimeException ex) {
            log.warn("线上打分从调用追踪回填产物失败 trace={}：{}", traceId, ex.getMessage());
        }
    }

    /**
     * 按工作流运行拉取追踪并回填产物。优先用 run 上已记下的 traceId，没有再按 workflow_run_id 查。
     *
     * @param artifact      产物
     * @param workflowRunId 工作流运行主键
     * @param traceId       run 上的追踪 id，可空
     */
    public void fillByWorkflowRun(EvalArtifact artifact, Long workflowRunId, String traceId) {
        if (artifact == null || workflowRunId == null) {
            return;
        }
        try {
            List<ObsTrace> rows = new ArrayList<>();
            if (traceId != null && !traceId.isBlank()) {
                traces.findByTraceId(traceId.trim()).ifPresent(rows::add);
            }
            if (rows.isEmpty()) {
                rows.addAll(loadWorkflowTraces(workflowRunId));
            }
            if (rows.isEmpty()) {
                return;
            }
            List<ObsSpan> allSpans = new ArrayList<>();
            for (ObsTrace trace : rows) {
                if (trace == null || trace.getTraceId() == null || trace.getTraceId().isBlank()) {
                    continue;
                }
                List<ObsSpan> one = spans.listByTraceId(trace.getTraceId());
                if (one != null) {
                    allSpans.addAll(one);
                }
            }
            fillFrom(artifact, rows, allSpans);
        } catch (RuntimeException ex) {
            log.warn("评测从工作流调用追踪回填产物失败 run={}：{}", workflowRunId, ex.getMessage());
        }
    }

    /**
     * 用已经取出的追踪与步骤回填产物。单测直接喂内存对象，不连库。
     *
     * @param artifact 产物
     * @param traces   该会话下的追踪，开始时间倒序（与仓储 page 一致）
     * @param spans    这些追踪上的步骤，时间正序
     */
    public void fillFrom(EvalArtifact artifact, List<ObsTrace> traces, List<ObsSpan> spans) {
        if (artifact == null) {
            return;
        }
        List<ObsTrace> traceRows = traces == null ? List.of() : traces;
        List<ObsSpan> spanRows = spans == null ? List.of() : spans;
        if (!traceRows.isEmpty() && traceRows.get(0) != null) {
            artifact.setTraceId(traceRows.get(0).getTraceId());
        }
        artifact.setToolCalls(readTools(spanRows));
        artifact.setRouteDecisions(readRoutes(spanRows));
        artifact.setChildAgentIds(readChildAgents(spanRows));
        artifact.setRetrieveHits(readRetrieves(spanRows));
        artifact.setSteps(readSteps(spanRows));
        List<EvalArtifact.MemberSummary> members = readMembers(spanRows);
        artifact.setMembers(members);
        artifact.setHandoffs(readHandoffs(members));
        artifact.setLlmCallCount(readCallCount(traceRows, spanRows, SpanType.LLM, true));
        artifact.setToolCallCount(readCallCount(traceRows, spanRows, SpanType.TOOL, false));
        artifact.setCacheHit(readCacheHit(traceRows, spanRows));
        artifact.setPromptBreakdown(readPromptBreakdown(spanRows));
        artifact.setFinishReason(readFinishReason(traceRows, spanRows));
        EvalArtifact.UsageSummary usage = readUsage(traceRows, spanRows);
        if (usage != null) {
            artifact.setUsage(usage);
        }
    }

    /**
     * 该会话最近若干条追踪。评测单会话轮次有限，一页 100 足够。
     */
    private List<ObsTrace> loadTraces(long sessionId) {
        ObsTraceQuery query = new ObsTraceQuery();
        query.setSessionId(sessionId);
        query.setCurrent(1);
        query.setSize(100);
        PageResult<ObsTrace> page = traces.page(query);
        if (page == null || page.getRecords() == null) {
            return List.of();
        }
        return page.getRecords();
    }

    /**
     * 该工作流运行对应的追踪。工作流 trace 的 sessionId 是占位 0，必须按 workflow_run_id 查。
     */
    private List<ObsTrace> loadWorkflowTraces(long workflowRunId) {
        ObsTraceQuery query = new ObsTraceQuery();
        query.setWorkflowRunIds(List.of(String.valueOf(workflowRunId)));
        query.setCurrent(1);
        query.setSize(100);
        PageResult<ObsTrace> page = traces.page(query);
        if (page == null || page.getRecords() == null) {
            return List.of();
        }
        return page.getRecords();
    }

    /**
     * TOOL 步：名称取 toolName，成败取 toolSuccess，入参取已落库的 inputText 再打码截断。
     */
    private List<EvalArtifact.ToolCallSummary> readTools(List<ObsSpan> spanRows) {
        List<EvalArtifact.ToolCallSummary> list = new ArrayList<>();
        for (ObsSpan span : spanRows) {
            if (span == null || span.getSpanType() != SpanType.TOOL) {
                continue;
            }
            EvalArtifact.ToolCallSummary one = new EvalArtifact.ToolCallSummary();
            String name = firstNonBlank(span.getToolName(), span.getName());
            one.setName(name == null ? "tool" : TextClip.trimmed(name, 64));
            one.setSuccess(readToolSuccess(span));
            one.setArgsDigest(digestArgs(span.getInputText()));
            list.add(one);
        }
        return list;
    }

    /**
     * 成败优先 toolSuccess：1 成功、0 失败。列为空时才看步骤终态；仍未知则留空。
     */
    static Boolean readToolSuccess(ObsSpan span) {
        if (span.getToolSuccess() != null) {
            return span.getToolSuccess() != 0;
        }
        if (span.getStatus() == ObsStatus.OK) {
            return Boolean.TRUE;
        }
        if (span.getStatus() == ObsStatus.ERROR || span.getStatus() == ObsStatus.CANCELLED) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * 入参摘要：先按追踪打码规则再截断。空白入参留空。
     */
    static String digestArgs(String inputText) {
        String masked = ObsTexts.mask(inputText);
        if (masked == null) {
            return null;
        }
        return TextClip.trimmed(masked, ARGS_DIGEST_MAX);
    }

    /**
     * 步骤摘要：类型、名称、终态与成败。工具步优先 toolSuccess，其它步看 status。
     * 未知成败留空，禁止写成成功。
     */
    private List<EvalArtifact.StepSummary> readSteps(List<ObsSpan> spanRows) {
        List<EvalArtifact.StepSummary> list = new ArrayList<>();
        for (ObsSpan span : spanRows) {
            if (span == null) {
                continue;
            }
            EvalArtifact.StepSummary one = new EvalArtifact.StepSummary();
            one.setType(span.getSpanType() == null ? null : span.getSpanType().name());
            one.setName(firstNonBlank(span.getToolName(), span.getName()));
            one.setStatus(span.getStatus() == null ? null : span.getStatus().name());
            if (span.getSpanType() == SpanType.TOOL) {
                one.setSuccess(readToolSuccess(span));
            } else if (span.getStatus() == ObsStatus.OK) {
                one.setSuccess(Boolean.TRUE);
            } else if (span.getStatus() == ObsStatus.ERROR || span.getStatus() == ObsStatus.CANCELLED) {
                one.setSuccess(Boolean.FALSE);
            }
            list.add(one);
        }
        return list;
    }

    /**
     * 上场成员：带 agentId 的 AGENT 步。方案根本身 agentId 为空，不当成成员。
     * 检查身份先看 attrs.ma.role，再看名称是否带检查类标记。
     */
    private List<EvalArtifact.MemberSummary> readMembers(List<ObsSpan> spanRows) {
        List<EvalArtifact.MemberSummary> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ObsSpan span : spanRows) {
            if (span == null || span.getSpanType() != SpanType.AGENT || span.getAgentId() == null) {
                continue;
            }
            String name = firstNonBlank(span.getName(), String.valueOf(span.getAgentId()));
            String key = span.getAgentId() + "/" + name;
            if (!seen.add(key)) {
                continue;
            }
            EvalArtifact.MemberSummary one = new EvalArtifact.MemberSummary();
            one.setName(name);
            one.setAgentId(span.getAgentId());
            String role = ObsAttrs.textField(span.getAttrsJson(), "ma.role");
            one.setRole(role);
            one.setCheck(EvalProcessChecks.isCheckMember(one) || EvalProcessChecks.nameLooksLikeCheck(name));
            list.add(one);
        }
        return list;
    }

    /**
     * 交接：按上场顺序，后一位与前一位不是同一人即记一次交接。
     * 只有一位成员时没有交接。
     */
    private List<EvalArtifact.HandoffSummary> readHandoffs(List<EvalArtifact.MemberSummary> members) {
        List<EvalArtifact.HandoffSummary> list = new ArrayList<>();
        if (members == null || members.size() < 2) {
            return list;
        }
        for (int i = 1; i < members.size(); i++) {
            EvalArtifact.MemberSummary prev = members.get(i - 1);
            EvalArtifact.MemberSummary next = members.get(i);
            if (prev == null || next == null) {
                continue;
            }
            if (sameMember(prev, next)) {
                continue;
            }
            EvalArtifact.HandoffSummary one = new EvalArtifact.HandoffSummary();
            one.setFrom(prev.getName());
            one.setTo(next.getName());
            list.add(one);
        }
        return list;
    }

    private static boolean sameMember(EvalArtifact.MemberSummary left, EvalArtifact.MemberSummary right) {
        if (left.getAgentId() != null && left.getAgentId().equals(right.getAgentId())) {
            return true;
        }
        return left.getName() != null && left.getName().equals(right.getName());
    }

    private List<String> readRoutes(List<ObsSpan> spanRows) {
        List<String> list = new ArrayList<>();
        for (ObsSpan span : spanRows) {
            if (span == null || span.getRouteDecision() == null || span.getRouteDecision().isBlank()) {
                continue;
            }
            list.add(span.getRouteDecision().trim());
        }
        return list;
    }

    private List<Long> readChildAgents(List<ObsSpan> spanRows) {
        Set<Long> ids = new LinkedHashSet<>();
        for (ObsSpan span : spanRows) {
            if (span != null && span.getChildAgentId() != null) {
                ids.add(span.getChildAgentId());
            }
        }
        return new ArrayList<>(ids);
    }

    private List<EvalArtifact.RetrieveHitSummary> readRetrieves(List<ObsSpan> spanRows) {
        List<EvalArtifact.RetrieveHitSummary> list = new ArrayList<>();
        for (ObsSpan span : spanRows) {
            if (span == null || span.getSpanType() != SpanType.RETRIEVE) {
                continue;
            }
            // 没有问句、命中数、库 id 的检索步不编造一行空摘要
            if (isBlank(span.getRetrieveQuery()) && span.getRetrieveHitCount() == null
                    && span.getRetrieveKbId() == null) {
                continue;
            }
            EvalArtifact.RetrieveHitSummary one = new EvalArtifact.RetrieveHitSummary();
            one.setQuery(ObsTexts.mask(span.getRetrieveQuery()));
            one.setHitCount(span.getRetrieveHitCount());
            one.setKbId(span.getRetrieveKbId());
            one.setTopK(span.getRetrieveTopK());
            list.add(one);
        }
        return list;
    }

    /**
     * 调用次数优先用追踪汇总列；列为空时再数对应类型的步骤。没有任何追踪则留空。
     */
    private Integer readCallCount(List<ObsTrace> traceRows, List<ObsSpan> spanRows,
                                  SpanType type, boolean llm) {
        if (traceRows.isEmpty()) {
            return null;
        }
        int fromTrace = 0;
        boolean any = false;
        for (ObsTrace trace : traceRows) {
            if (trace == null) {
                continue;
            }
            Integer count = llm ? trace.getLlmCallCount() : trace.getToolCallCount();
            if (count != null) {
                fromTrace += count;
                any = true;
            }
        }
        if (any) {
            return fromTrace;
        }
        int fromSpan = 0;
        for (ObsSpan span : spanRows) {
            if (span != null && span.getSpanType() == type) {
                fromSpan++;
            }
        }
        return fromSpan;
    }

    /**
     * 缓存命中：先认 attrs.cache_hit，再认 LLM usage.prompt_cache_hit_tokens。
     * 两处都没有时返回 null，不写成 false。
     */
    private Boolean readCacheHit(List<ObsTrace> traceRows, List<ObsSpan> spanRows) {
        Boolean explicit = null;
        for (ObsTrace trace : traceRows) {
            Boolean one = cacheHitOfAttrs(trace == null ? null : trace.getAttrsJson());
            if (one != null) {
                explicit = one;
                if (Boolean.TRUE.equals(one)) {
                    return Boolean.TRUE;
                }
            }
        }
        for (ObsSpan span : spanRows) {
            Boolean one = cacheHitOfAttrs(span == null ? null : span.getAttrsJson());
            if (one != null) {
                explicit = one;
                if (Boolean.TRUE.equals(one)) {
                    return Boolean.TRUE;
                }
            }
        }
        if (explicit != null) {
            return explicit;
        }
        Boolean fromUsage = null;
        for (ObsSpan span : spanRows) {
            if (span == null || span.getSpanType() != SpanType.LLM) {
                continue;
            }
            Integer hitTokens = cacheHitTokens(span.getAttrsJson());
            if (hitTokens == null) {
                continue;
            }
            fromUsage = hitTokens > 0;
            if (Boolean.TRUE.equals(fromUsage)) {
                return Boolean.TRUE;
            }
        }
        return fromUsage;
    }

    private Boolean cacheHitOfAttrs(String attrsJson) {
        JsonNode node = field(attrsJson, "cache_hit");
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.asInt() != 0;
        }
        if (node.isTextual()) {
            String text = node.asText().trim();
            if ("true".equalsIgnoreCase(text) || "1".equals(text)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(text) || "0".equals(text)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    /**
     * @return usage 里的 prompt_cache_hit_tokens；字段不存在时 null（0 是真实未命中）
     */
    private Integer cacheHitTokens(String attrsJson) {
        String usageJson = ObsAttrs.jsonField(attrsJson, "usage");
        if (usageJson == null) {
            return null;
        }
        try {
            JsonNode usage = json.readTree(usageJson);
            JsonNode hit = usage.get("prompt_cache_hit_tokens");
            if (hit == null || !hit.isNumber()) {
                return null;
            }
            return hit.asInt();
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 取最后一次带分段计量的 LLM 步。追踪键映射到评测断言使用的短名。
     */
    private Map<String, Integer> readPromptBreakdown(List<ObsSpan> spanRows) {
        Map<String, Integer> last = null;
        for (ObsSpan span : spanRows) {
            if (span == null || span.getSpanType() != SpanType.LLM) {
                continue;
            }
            Map<String, Integer> one = breakdownOf(span.getAttrsJson());
            if (one != null && !one.isEmpty()) {
                last = one;
            }
        }
        return last;
    }

    private Map<String, Integer> breakdownOf(String attrsJson) {
        if (attrsJson == null || attrsJson.isBlank()) {
            return null;
        }
        Map<String, Integer> map = new LinkedHashMap<>();
        putChars(map, "user_total", ObsAttrs.intField(attrsJson, "user_chars"));
        putChars(map, "user_summary", ObsAttrs.intField(attrsJson, "user_summary_chars"));
        putChars(map, "recent", ObsAttrs.intField(attrsJson, "user_recent_chars"));
        putChars(map, "short", ObsAttrs.intField(attrsJson, "user_short_chars"));
        putChars(map, "current", ObsAttrs.intField(attrsJson, "user_current_chars"));
        putChars(map, "offloaded", ObsAttrs.intField(attrsJson, "tool_results_offloaded_chars"));
        putChars(map, "prompt_chars", ObsAttrs.intField(attrsJson, "prompt_chars"));
        putChars(map, "memory", ObsAttrs.intField(attrsJson, "memory_chars"));
        putChars(map, "skill", ObsAttrs.intField(attrsJson, "skill_chars"));
        return map.isEmpty() ? null : map;
    }

    private static void putChars(Map<String, Integer> map, String key, Integer value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    /**
     * 结束原因优先最近一条追踪的 finishReason，否则最后一次 LLM 步的 finishReason。
     * 都没有则留空。
     */
    private String readFinishReason(List<ObsTrace> traceRows, List<ObsSpan> spanRows) {
        if (!traceRows.isEmpty() && traceRows.get(0) != null
                && !isBlank(traceRows.get(0).getFinishReason())) {
            return traceRows.get(0).getFinishReason().trim();
        }
        String last = null;
        for (ObsSpan span : spanRows) {
            if (span != null && span.getSpanType() == SpanType.LLM && !isBlank(span.getFinishReason())) {
                last = span.getFinishReason().trim();
            }
        }
        return last;
    }

    /**
     * 用量优先追踪汇总列；列为空时再加 LLM 步 token。都没有则返回 null，调用方保留原 usage。
     */
    private EvalArtifact.UsageSummary readUsage(List<ObsTrace> traceRows, List<ObsSpan> spanRows) {
        int prompt = 0;
        int completion = 0;
        boolean any = false;
        for (ObsTrace trace : traceRows) {
            if (trace == null) {
                continue;
            }
            if (trace.getTokenPrompt() != null) {
                prompt += trace.getTokenPrompt();
                any = true;
            }
            if (trace.getTokenCompletion() != null) {
                completion += trace.getTokenCompletion();
                any = true;
            }
        }
        if (!any) {
            for (ObsSpan span : spanRows) {
                if (span == null || span.getSpanType() != SpanType.LLM) {
                    continue;
                }
                if (span.getTokenPrompt() != null) {
                    prompt += span.getTokenPrompt();
                    any = true;
                }
                if (span.getTokenCompletion() != null) {
                    completion += span.getTokenCompletion();
                    any = true;
                }
            }
        }
        if (!any) {
            return null;
        }
        EvalArtifact.UsageSummary usage = new EvalArtifact.UsageSummary();
        usage.setPrompt(prompt);
        usage.setCompletion(completion);
        usage.setTotal(prompt + completion);
        return usage;
    }

    private JsonNode field(String attrsJson, String name) {
        if (attrsJson == null || attrsJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = json.readTree(attrsJson);
            return root == null ? null : root.get(name);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (!isBlank(first)) {
            return first.trim();
        }
        if (!isBlank(second)) {
            return second.trim();
        }
        return null;
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}
