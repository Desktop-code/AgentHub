package com.agenthub.eval.api.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 线上打分汇总。所属域：eval。
 * <p>数字来自已经留下的打分记录，不另编一套结果。只查看，不做告警。
 */
@Data
public class EvalOnlineSummaryResp {

    /** day|week */
    private String grain;
    private String targetType;
    private Long targetId;
    /** 各时间桶 */
    private List<Bucket> buckets = new ArrayList<>();

    /**
     * 一个时间桶。所属域：eval。
     */
    @Data
    public static class Bucket {
        /** 天：yyyy-MM-dd；周：该周周一 yyyy-MM-dd */
        private String period;
        private int total;
        private int passed;
        private int failed;
        private int errored;
        /** 通过数 / 已判定数；没有记录时为 0 */
        private double passRate;
        private Double avgLatencyMs;
        private Double avgLlmCallCount;
        private Double avgToolCallCount;
        /** 失败原因 → 次数 */
        private Map<String, Integer> failReasons = new LinkedHashMap<>();
    }
}
