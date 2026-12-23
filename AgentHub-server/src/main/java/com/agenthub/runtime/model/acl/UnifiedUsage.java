package com.agenthub.runtime.model.acl;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 统一用量统计。所属域：runtime（模型出站 ACL）。
 * 计费与观测只读本结构；上游没有返回用量时字段可为 null，由计费侧按既定估算策略兜底，
 * 禁止在 Adapter 里伪造 0 掩盖缺失。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UnifiedUsage {

    /** 输入 token（提示词侧） */
    private Integer prompt;

    /** 输出 token（生成侧） */
    private Integer completion;

    /** 总 token。上游只给部分值时可为 null，不在此类里做加总推断 */
    private Integer total;

    /**
     * 脱敏后的厂商 usage 原文 JSON。仅供调用追踪观测缓存命中等字段，不参与计费。
     * 上游没给 usage 或脱敏失败时为 null，禁止用 0 或空对象冒充。
     */
    private String vendorJson;
}
