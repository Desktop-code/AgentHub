package com.agenthub.common;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;

import java.net.URI;

/**
 * http/https 地址收口。所属域：common。
 * <p>
 * 只检查能不能当作出站基址：非空、长度、能解析成 URI、协议是 http 或 https 且有 host。
 * 不拒绝 localhost、本地域名或内网地址，那是另一条规则。
 * 超长在 {@link URI#create(String)} 之前拒绝。解析失败与协议/host 不合法用不同文案。
 */
public final class HttpUrls {

    private HttpUrls() {
    }

    /**
     * @param raw   原文
     * @param max   去掉首尾空白后的最大长度（Java char）
     * @param label 字段名，拼进错误文案（调用方传 baseUrl）
     * @return 去掉首尾空白后的地址
     * @throws BizException 空白、超长、解析失败，或不是带 host 的 http/https
     */
    public static String httpUrl(String raw, int max, String label) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, label + " 不能为空");
        }
        String url = raw.trim();
        if (url.length() > max) {
            throw new BizException(ErrorCode.BAD_REQUEST, label + " 最长 " + max);
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, label + " 不合法");
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, label + " 必须以 http 或 https 开头");
        }
        return url;
    }
}
