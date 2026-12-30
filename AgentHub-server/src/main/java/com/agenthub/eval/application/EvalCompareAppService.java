package com.agenthub.eval.application;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.eval.api.dto.EvalCompareItemResp;
import com.agenthub.eval.api.dto.EvalCompareReq;
import com.agenthub.eval.api.dto.EvalCompareResp;
import com.agenthub.eval.api.dto.EvalCompareSideResp;
import com.agenthub.eval.domain.model.EvalCase;
import com.agenthub.eval.domain.model.EvalResult;
import com.agenthub.eval.domain.model.EvalRun;
import com.agenthub.eval.domain.model.EvalTargetType;
import com.agenthub.eval.domain.model.EvalVerdict;
import com.agenthub.eval.domain.repository.EvalCaseRepository;
import com.agenthub.eval.domain.repository.EvalResultRepository;
import com.agenthub.eval.domain.repository.EvalRunRepository;
import com.agenthub.eval.domain.service.EvalCompareClassifier;
import com.agenthub.eval.domain.service.EvalTenantProvider;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 两次跑批按用例对齐对比。所属域：eval 的 application。
 * <p>只允许同一套件版本、同一被测对象。对象不同或套件版本不同时 comparable=false 并写明原因，
 * 不把两次跑批硬比成改前改后。
 * <p>不出站、不改库。线程：请求内独占。
 */
@Service
public class EvalCompareAppService {

    private final EvalRunRepository runs;
    private final EvalResultRepository results;
    private final EvalCaseRepository cases;
    private final EvalAssembler assembler;
    private final EvalTenantProvider tenantProvider;

    /**
     * @param runs           跑批仓储
     * @param results        结果仓储
     * @param cases          用例仓储
     * @param assembler      JSON 装配
     * @param tenantProvider 租户
     */
    public EvalCompareAppService(EvalRunRepository runs, EvalResultRepository results, EvalCaseRepository cases,
                                 EvalAssembler assembler, EvalTenantProvider tenantProvider) {
        this.runs = runs;
        this.results = results;
        this.cases = cases;
        this.assembler = assembler;
        this.tenantProvider = tenantProvider;
    }

    /**
     * 对比两次跑批。不可比时仍返回 200 语义体（comparable=false），由页面展示原因。
     *
     * @param req 改前 / 改后跑批 id
     * @return 对比结果
     * @throws BizException 跑批不存在或跨租户
     */
    public EvalCompareResp compare(EvalCompareReq req) {
        if (req == null || req.getBeforeRunId() == null || req.getAfterRunId() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请选择改前跑批和改后跑批");
        }
        if (req.getBeforeRunId().equals(req.getAfterRunId())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "改前和改后不能是同一条跑批");
        }
        EvalRun before = requireReadable(req.getBeforeRunId());
        EvalRun after = requireReadable(req.getAfterRunId());

        EvalCompareResp resp = new EvalCompareResp();
        resp.setBeforeRunId(before.getId());
        resp.setAfterRunId(after.getId());
        resp.setSuiteId(before.getSuiteId());
        resp.setSuiteVersion(before.getSuiteVersion());
        resp.setTargetType(targetTypeOf(before));
        resp.setTargetId(targetIdOf(before));

        String block = blockReason(before, after);
        if (block != null) {
            resp.setComparable(false);
            resp.setReason(block);
            return resp;
        }

        resp.setComparable(true);
        Map<String, EvalCase> caseByKey = new LinkedHashMap<>();
        for (EvalCase one : cases.listByVersion(before.getSuiteId(), before.getSuiteVersion())) {
            caseByKey.put(one.getCaseKey(), one);
        }
        Map<String, EvalResult> beforeByKey = index(results.listByRun(before.getId()));
        Map<String, EvalResult> afterByKey = index(results.listByRun(after.getId()));

        int beforeFail = 0;
        int afterFail = 0;
        for (String caseKey : unionKeys(beforeByKey, afterByKey)) {
            EvalResult left = beforeByKey.get(caseKey);
            EvalResult right = afterByKey.get(caseKey);
            if (isFailLike(left)) {
                beforeFail++;
            }
            if (isFailLike(right)) {
                afterFail++;
            }
            EvalCase caseRow = caseByKey.get(caseKey);
            EvalCompareItemResp item = new EvalCompareItemResp();
            item.setCaseKey(caseKey);
            item.setTitle(caseRow == null ? caseKey : caseRow.getTitle());
            item.setTargetType(targetTypeOf(before));
            item.setTargetId(targetIdOf(before));
            item.setChange(EvalCompareClassifier.classify(
                    left == null ? null : left.getVerdict(),
                    right == null ? null : right.getVerdict()));
            item.setBefore(toSide(before.getId(), left, caseRow));
            item.setAfter(toSide(after.getId(), right, caseRow));
            resp.getItems().add(item);
            switch (item.getChange()) {
                case EvalCompareClassifier.WORSE -> resp.setWorseCount(resp.getWorseCount() + 1);
                case EvalCompareClassifier.FIXED -> resp.setFixedCount(resp.getFixedCount() + 1);
                case EvalCompareClassifier.ERROR -> resp.setErrorCount(resp.getErrorCount() + 1);
                default -> resp.setSameCount(resp.getSameCount() + 1);
            }
        }
        resp.setExtraFailCount(afterFail - beforeFail);
        return resp;
    }

    /**
     * 不可比原因；可比返回 null。
     */
    private String blockReason(EvalRun before, EvalRun after) {
        if (!Objects.equals(before.getSuiteId(), after.getSuiteId())
                || !Objects.equals(before.getSuiteVersion(), after.getSuiteVersion())) {
            return "两次跑批的套件版本不同，不能对比。改前是套件 #" + before.getSuiteId()
                    + " v" + before.getSuiteVersion() + "，改后是套件 #" + after.getSuiteId()
                    + " v" + after.getSuiteVersion() + "。";
        }
        if (!EvalTargetType.same(targetTypeOf(before), targetTypeOf(after))
                || !Objects.equals(targetIdOf(before), targetIdOf(after))) {
            return "两次跑批的被测对象不同，不能对比。改前是 "
                    + EvalTargetType.parseOrAgent(targetTypeOf(before)).getLabel() + " #" + targetIdOf(before)
                    + "，改后是 " + EvalTargetType.parseOrAgent(targetTypeOf(after)).getLabel()
                    + " #" + targetIdOf(after) + "。";
        }
        if (!before.isTerminal() || !after.isTerminal()) {
            return "两次跑批都要跑完才能对比。";
        }
        return null;
    }

    private EvalCompareSideResp toSide(Long runId, EvalResult result, EvalCase caseRow) {
        EvalCompareSideResp side = new EvalCompareSideResp();
        side.setRunId(runId);
        if (caseRow != null) {
            side.setInput(assembler.readNode(caseRow.getInputJson()));
            side.setExpect(assembler.readNode(caseRow.getExpectJson()));
        }
        if (result == null) {
            return side;
        }
        side.setResultId(result.getId());
        side.setVerdict(result.getVerdict() == null ? null : result.getVerdict().name());
        side.setSessionId(result.getSessionId());
        side.setTraceId(result.getTraceId());
        JsonNode artifact = assembler.readNode(result.getArtifactSummaryJson());
        if (artifact != null) {
            if (artifact.has("final_answer") && artifact.get("final_answer").isTextual()) {
                side.setActual(artifact.get("final_answer").asText());
            }
            if (artifact.has("turns")) {
                side.setTurns(artifact.get("turns"));
            }
        }
        return side;
    }

    private static boolean isFailLike(EvalResult result) {
        if (result == null || result.getVerdict() == null) {
            return false;
        }
        return result.getVerdict() == EvalVerdict.FAIL || result.getVerdict() == EvalVerdict.PENDING_ASSERT;
    }

    private static Map<String, EvalResult> index(List<EvalResult> rows) {
        Map<String, EvalResult> map = new LinkedHashMap<>();
        for (EvalResult one : rows) {
            map.put(one.getCaseKey(), one);
        }
        return map;
    }

    private static Iterable<String> unionKeys(Map<String, EvalResult> left, Map<String, EvalResult> right) {
        Map<String, Boolean> keys = new LinkedHashMap<>();
        left.keySet().forEach(key -> keys.put(key, Boolean.TRUE));
        right.keySet().forEach(key -> keys.put(key, Boolean.TRUE));
        return keys.keySet();
    }

    private static String targetTypeOf(EvalRun run) {
        return run.getTargetType() == null || run.getTargetType().isBlank() ? "AGENT" : run.getTargetType();
    }

    private static Long targetIdOf(EvalRun run) {
        return run.getTargetId() != null ? run.getTargetId() : run.getAgentId();
    }

    private EvalRun requireReadable(Long id) {
        EvalRun run = runs.findById(id)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "评测跑批不存在"));
        if (!run.getTenantId().equals(tenantProvider.currentTenantId())) {
            throw new BizException(ErrorCode.NOT_FOUND, "评测跑批不存在");
        }
        return run;
    }
}
