package com.agenthub.eval.application;

import com.agenthub.audit.domain.OperLogWriter;
import com.agenthub.common.api.PageResult;
import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.common.text.TextClip;
import com.agenthub.eval.api.dto.EvalImportResp;
import com.agenthub.eval.api.dto.EvalOnlinePromoteReq;
import com.agenthub.eval.api.dto.EvalOnlineScorePageReq;
import com.agenthub.eval.api.dto.EvalOnlineScoreResp;
import com.agenthub.eval.api.dto.EvalOnlineSummaryReq;
import com.agenthub.eval.api.dto.EvalOnlineSummaryResp;
import com.agenthub.eval.domain.model.EvalCaseSpec;
import com.agenthub.eval.domain.model.EvalOnlineScore;
import com.agenthub.eval.domain.repository.EvalOnlineScoreRepository;
import com.agenthub.eval.domain.service.EvalTenantProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 线上打分的查看、汇总与失败回流。所属域：eval 的 application。
 * <p>汇总只读已经留下的打分记录。回流不写断言，写入后仍是待补断言。
 */
@Service
public class OnlineEvalAppService {

    private static final int SUMMARY_LIMIT = 5000;

    private final EvalOnlineScoreRepository scores;
    private final CaseStoreAppService caseStore;
    private final EvalAssembler assembler;
    private final EvalTenantProvider tenantProvider;
    private final OperLogWriter operLogWriter;
    private final ObjectMapper json;

    /**
     * @param scores         线上打分
     * @param caseStore      升版写用例
     * @param assembler      JSON 装配
     * @param tenantProvider 租户
     * @param operLogWriter  操作日志
     * @param json           JSON
     */
    public OnlineEvalAppService(EvalOnlineScoreRepository scores, CaseStoreAppService caseStore,
                                EvalAssembler assembler, EvalTenantProvider tenantProvider,
                                OperLogWriter operLogWriter, ObjectMapper json) {
        this.scores = scores;
        this.caseStore = caseStore;
        this.assembler = assembler;
        this.tenantProvider = tenantProvider;
        this.operLogWriter = operLogWriter;
        this.json = json;
    }

    /**
     * 分页列出线上打分。
     *
     * @param req 筛选
     * @return 分页
     */
    public PageResult<EvalOnlineScoreResp> page(EvalOnlineScorePageReq req) {
        long current = req == null ? 1 : req.getCurrent();
        long size = req == null ? 20 : req.getSize();
        String targetType = req == null ? null : req.getTargetType();
        Long targetId = req == null ? null : req.getTargetId();
        String verdict = req == null ? null : req.getVerdict();
        PageResult<EvalOnlineScore> page = scores.page(tenantProvider.currentTenantId(),
                targetType, targetId, verdict, current, size);
        return PageResult.of(page.getTotal(), page.getCurrent(), page.getSize(),
                page.getRecords().stream().map(this::toResp).toList());
    }

    /**
     * 按天或按周汇总已留下的线上打分。
     *
     * @param req 粒度、时间和被测对象
     * @return 汇总
     */
    public EvalOnlineSummaryResp summarize(EvalOnlineSummaryReq req) {
        String grain = req == null || req.getGrain() == null || req.getGrain().isBlank()
                ? "day" : req.getGrain().trim().toLowerCase();
        if (!"day".equals(grain) && !"week".equals(grain)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "汇总粒度只支持 day 或 week");
        }
        LocalDateTime from = parseStart(req == null ? null : req.getFrom());
        LocalDateTime to = parseEndExclusive(req == null ? null : req.getTo());
        String targetType = req == null ? null : req.getTargetType();
        Long targetId = req == null ? null : req.getTargetId();
        List<EvalOnlineScore> rows = scores.listForSummary(tenantProvider.currentTenantId(),
                from, to, targetType, targetId, SUMMARY_LIMIT);

        Map<String, EvalOnlineSummaryResp.Bucket> buckets = new LinkedHashMap<>();
        Map<String, long[]> latency = new LinkedHashMap<>();
        Map<String, long[]> llm = new LinkedHashMap<>();
        Map<String, long[]> tool = new LinkedHashMap<>();
        for (EvalOnlineScore row : rows) {
            if (row == null) {
                continue;
            }
            String period = periodOf(row.getFinishedTime(), grain);
            EvalOnlineSummaryResp.Bucket bucket = buckets.computeIfAbsent(period, key -> {
                EvalOnlineSummaryResp.Bucket one = new EvalOnlineSummaryResp.Bucket();
                one.setPeriod(key);
                return one;
            });
            bucket.setTotal(bucket.getTotal() + 1);
            if ("PASS".equals(row.getVerdict())) {
                bucket.setPassed(bucket.getPassed() + 1);
            } else if ("FAIL".equals(row.getVerdict())) {
                bucket.setFailed(bucket.getFailed() + 1);
                addReasons(bucket, row.getFailReasonsJson());
            } else {
                bucket.setErrored(bucket.getErrored() + 1);
                addReasons(bucket, row.getFailReasonsJson());
                if (row.getErrorMessage() != null && !row.getErrorMessage().isBlank()) {
                    bucket.getFailReasons().merge(row.getErrorMessage(), 1, Integer::sum);
                }
            }
            addAvg(latency, period, row.getLatencyMs());
            addAvg(llm, period, row.getLlmCallCount());
            addAvg(tool, period, row.getToolCallCount());
        }
        for (EvalOnlineSummaryResp.Bucket bucket : buckets.values()) {
            int judged = bucket.getPassed() + bucket.getFailed() + bucket.getErrored();
            bucket.setPassRate(judged == 0 ? 0D : (double) bucket.getPassed() / judged);
            bucket.setAvgLatencyMs(avgOf(latency.get(bucket.getPeriod())));
            bucket.setAvgLlmCallCount(avgOf(llm.get(bucket.getPeriod())));
            bucket.setAvgToolCallCount(avgOf(tool.get(bucket.getPeriod())));
        }
        EvalOnlineSummaryResp resp = new EvalOnlineSummaryResp();
        resp.setGrain(grain);
        resp.setTargetType(targetType);
        resp.setTargetId(targetId);
        resp.setBuckets(new ArrayList<>(buckets.values()));
        return resp;
    }

    /**
     * 把线上失败的一轮留进回归用例。带回原始输入；多轮带回前文。
     * 不写断言，写入后仍是待补断言。
     *
     * @param scoreId 线上打分主键
     * @param req     目标套件
     * @return 升版结果
     */
    @Transactional
    public EvalImportResp promote(Long scoreId, EvalOnlinePromoteReq req) {
        if (scoreId == null || req == null || req.getSuiteId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "scoreId 与 suiteId 不能为空");
        }
        long tenantId = tenantProvider.currentTenantId();
        EvalOnlineScore score = scores.findById(scoreId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "线上打分不存在"));
        if (score.getTenantId() == null || score.getTenantId() != tenantId) {
            throw new BizException(ErrorCode.NOT_FOUND, "线上打分不存在");
        }
        if (!"FAIL".equals(score.getVerdict()) && !"ERROR".equals(score.getVerdict())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "只有线上失败的一轮可以留进回归用例");
        }
        JsonNode input = assembler.readNode(score.getInputJson());
        if (input == null || !input.isObject() || input.get("message") == null
                || !input.get("message").isTextual() || input.get("message").asText().isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "找不到该轮的原始输入，不能留进回归");
        }
        EvalCaseSpec spec = new EvalCaseSpec();
        String caseKey = req.getCaseKey() == null || req.getCaseKey().isBlank()
                ? "ol-" + score.getId() : req.getCaseKey().trim();
        spec.setCaseKey(caseKey);
        String title = req.getTitle() == null || req.getTitle().isBlank()
                ? "线上回流：" + TextClip.raw(input.get("message").asText(), 40)
                : req.getTitle().trim();
        spec.setTitle(title);
        spec.setTargetType(score.getTargetType() == null ? "AGENT" : score.getTargetType());
        spec.setEnabled(1);
        spec.setSortOrder(0);
        spec.setInput(input);
        ObjectNode expect = json.createObjectNode();
        expect.put("from_online_score_id", score.getId());
        expect.put("from_trace_id", score.getTraceId() == null ? "" : score.getTraceId());
        expect.put("from_session_id", score.getSessionId() == null ? 0L : score.getSessionId());
        expect.put("pending_assert", true);
        if (req.getNote() != null && !req.getNote().isBlank()) {
            expect.put("note", TextClip.raw(req.getNote().trim(), 1000));
        }
        spec.setExpect(expect);
        spec.setTags(List.of("from-online", "pending-assert", "待补断言"));
        // 不写 assertions：没有断言就不能当通过，补好前不进门禁
        EvalImportResp resp = caseStore.upsertCase(req.getSuiteId(), spec);
        operLogWriter.write("eval", "promoteOnline", "eval_online_score", String.valueOf(score.getId()),
                "线上失败留进套件 " + req.getSuiteId() + " case=" + spec.getCaseKey());
        return resp;
    }

    private EvalOnlineScoreResp toResp(EvalOnlineScore row) {
        EvalOnlineScoreResp resp = new EvalOnlineScoreResp();
        resp.setId(row.getId());
        resp.setSessionId(row.getSessionId());
        resp.setTraceId(row.getTraceId());
        resp.setTargetType(row.getTargetType());
        resp.setTargetId(row.getTargetId());
        resp.setVerdict(row.getVerdict());
        resp.setRulePassed(row.getRulePassed());
        resp.setFailReasons(assembler.readNode(row.getFailReasonsJson()));
        resp.setChecks(assembler.readNode(row.getChecksJson()));
        resp.setInput(assembler.readNode(row.getInputJson()));
        resp.setHasArtifact(row.getHasArtifact());
        resp.setLatencyMs(row.getLatencyMs());
        resp.setLlmCallCount(row.getLlmCallCount());
        resp.setToolCallCount(row.getToolCallCount());
        resp.setErrorMessage(row.getErrorMessage());
        resp.setFinishedTime(row.getFinishedTime());
        resp.setCreateTime(row.getCreateTime());
        return resp;
    }

    private void addReasons(EvalOnlineSummaryResp.Bucket bucket, String failReasonsJson) {
        JsonNode node = assembler.readNode(failReasonsJson);
        if (node == null || !node.isArray()) {
            return;
        }
        for (JsonNode one : node) {
            if (one != null && one.isTextual() && !one.asText().isBlank()) {
                bucket.getFailReasons().merge(one.asText(), 1, Integer::sum);
            }
        }
    }

    private static void addAvg(Map<String, long[]> acc, String period, Integer value) {
        if (value == null) {
            return;
        }
        long[] slot = acc.computeIfAbsent(period, key -> new long[2]);
        slot[0] += value;
        slot[1] += 1;
    }

    private static Double avgOf(long[] slot) {
        if (slot == null || slot[1] == 0) {
            return null;
        }
        return (double) slot[0] / slot[1];
    }

    private static String periodOf(LocalDateTime time, String grain) {
        LocalDate day = time == null ? LocalDate.now() : time.toLocalDate();
        if ("week".equals(grain)) {
            return day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString();
        }
        return day.toString();
    }

    private static LocalDateTime parseStart(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim()).atStartOfDay();
        } catch (DateTimeParseException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, "开始日期格式应为 yyyy-MM-dd");
        }
    }

    private static LocalDateTime parseEndExclusive(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim()).plusDays(1).atTime(LocalTime.MIDNIGHT);
        } catch (DateTimeParseException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, "结束日期格式应为 yyyy-MM-dd");
        }
    }
}
