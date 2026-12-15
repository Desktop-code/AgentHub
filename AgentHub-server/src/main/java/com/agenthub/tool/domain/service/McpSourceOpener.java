package com.agenthub.tool.domain.service;

import com.agenthub.tool.domain.model.ToolSource;
import com.agenthub.tool.domain.model.ToolSourceType;
import com.agenthub.tool.infra.mcp.McpClient;
import com.agenthub.tool.infra.mcp.McpClientFactory;
import com.agenthub.spi.crypto.SecretStore;
import org.springframework.stereotype.Component;

/**
 * 打开一个可调用的 MCP 源。所属域：tool 的 domain，与 {@link ToolSourceAuthResolver} 相邻。
 *
 * <p>输入已经加载的源，输出基址、明文鉴权头和客户端。传输缺省、类型、地址、解密和选客户端
 * 只在这里做一次。选客户端仍走 {@link McpClientFactory#require}：空传输按 SSE，非法传输仍抛
 * 工厂现在的 {@code BizException}，本类不改写成别的异常。
 *
 * <p>是否启用留给调用方。同步、工作流和运行时对停用的结果不同，不能在这里收成一种拒绝或跳过。
 * 鉴权头只留在 {@link Handle} 里，{@code toString} 不带明文。
 */
@Component
public class McpSourceOpener {

    private final McpClientFactory clients;
    private final SecretStore secretStore;

    /**
     * @param clients     按传输选择 SSE / HTTP 客户端
     * @param secretStore 鉴权头解密
     */
    public McpSourceOpener(McpClientFactory clients, SecretStore secretStore) {
        this.clients = clients;
        this.secretStore = secretStore;
    }

    /**
     * 把已加载的源打开成可调用句柄。
     *
     * @param source 已加载的工具源
     * @return 基址、鉴权头和客户端
     * @throws OpenException 不是 MCP、没有地址，或鉴权头解密失败
     * @throws com.agenthub.common.error.BizException 传输不是 SSE / HTTP 时，由工厂原样抛出
     */
    public Handle open(ToolSource source) {
        if (source == null || source.getType() == null
                || !ToolSourceType.MCP.name().equalsIgnoreCase(source.getType())) {
            throw new OpenException(Problem.NOT_MCP, null);
        }
        if (source.getBaseUrl() == null || source.getBaseUrl().isBlank()) {
            throw new OpenException(Problem.MISSING_ADDRESS, null);
        }
        // 空传输的 SSE 缺省在工厂里；这里原样传入，避免再写一套大小写规则
        McpClient client = clients.require(source.getTransport());
        String auth;
        try {
            auth = ToolSourceAuthResolver.decryptHeader(secretStore, source.getAuthHeaderCipher(), source.getId());
        } catch (RuntimeException ex) {
            throw new OpenException(Problem.DECRYPT_FAILED, ex);
        }
        return new Handle(source.getBaseUrl().trim(), auth, client);
    }

    /**
     * 打开失败的原因。调用方按自己的句子和异常类型包装，不在这里合成一句。
     */
    public enum Problem {
        /** 类型不是 MCP（含内置源） */
        NOT_MCP,
        /** 没有基址 */
        MISSING_ADDRESS,
        /** 鉴权头密文解不开 */
        DECRYPT_FAILED
    }

    /**
     * 打开 MCP 源失败。不含调用方文案，原因用 {@link #problem()} 区分。
     */
    public static final class OpenException extends RuntimeException {

        private final Problem problem;

        private OpenException(Problem problem, RuntimeException cause) {
            super(cause);
            this.problem = problem;
        }

        /**
         * @return 失败原因
         */
        public Problem problem() {
            return problem;
        }
    }

    /**
     * 一次打开的结果。鉴权头可空；{@code toString} 不包含它。
     */
    public static final class Handle {

        private final String baseUrl;
        private final String authHeader;
        private final McpClient client;

        private Handle(String baseUrl, String authHeader, McpClient client) {
            this.baseUrl = baseUrl;
            this.authHeader = authHeader;
            this.client = client;
        }

        /**
         * @return 去掉首尾空白的基址
         */
        public String baseUrl() {
            return baseUrl;
        }

        /**
         * @return 明文鉴权头；未配置时为 null。禁止打日志或写入节点产出
         */
        public String authHeader() {
            return authHeader;
        }

        /**
         * @return 与传输对应的客户端
         */
        public McpClient client() {
            return client;
        }

        @Override
        public String toString() {
            return "Handle{baseUrl=" + baseUrl + ", authPresent=" + (authHeader != null && !authHeader.isBlank())
                    + "}";
        }
    }
}
