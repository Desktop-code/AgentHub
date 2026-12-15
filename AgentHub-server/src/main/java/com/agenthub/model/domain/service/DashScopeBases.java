package com.agenthub.model.domain.service;

/**
 * DashScope 基址形态。所属域：model 的 domain。
 * <p>
 * 只回答「是不是 compatible-mode」。判断之后走原生对话、原生向量、原生语音还是原生重排，由调用方决定。
 * 子串包含即可，不是只认路径段 {@code /compatible-mode}。
 * 把原生 {@code /api/v1} 改写成兼容基址留给评测打分，不在这里做。
 */
public final class DashScopeBases {

    /** 兼容协议在基址里的特征，大小写敏感，与现有分支一致 */
    private static final String COMPATIBLE_MODE = "compatible-mode";

    private DashScopeBases() {
    }

    /**
     * @param baseUrl 供应商地址，可空
     * @return 基址中包含 {@code compatible-mode} 时为 true；null 或空白为 false
     */
    public static boolean compatibleMode(String baseUrl) {
        return baseUrl != null && !baseUrl.isBlank() && baseUrl.contains(COMPATIBLE_MODE);
    }
}
