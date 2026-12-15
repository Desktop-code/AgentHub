package com.agenthub.model.domain.service;

import com.agenthub.model.domain.model.ModelProtocol;

import java.util.Locale;

/**
 * 模型协议名解析入口。所属域：model 的 domain，与 {@link DashScopeBases} 相邻。
 *
 * <p>只集中「去掉首尾空白、转大写、按枚举名解析」这一条规则；空值与非法值仍抛
 * {@link IllegalArgumentException}，由调用方按各自业务异常和文案包装。
 * 空白处理或大小写容忍不同的调用方不强行改走这里。
 */
public final class ModelProtocols {

    private ModelProtocols() {
    }

    /**
     * 去掉首尾空白并转大写后按枚举名解析协议。
     *
     * @param raw 协议文本，可空
     * @return 对应协议枚举
     * @throws IllegalArgumentException 协议为空或不是已登记的枚举名
     */
    public static ModelProtocol parse(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("协议名为空");
        }
        return ModelProtocol.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    }
}
