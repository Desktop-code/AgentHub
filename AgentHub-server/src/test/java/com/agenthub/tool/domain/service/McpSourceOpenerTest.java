package com.agenthub.tool.domain.service;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.spi.crypto.SecretContexts;
import com.agenthub.spi.crypto.SecretStore;
import com.agenthub.tool.domain.model.ToolSource;
import com.agenthub.tool.infra.mcp.McpClient;
import com.agenthub.tool.infra.mcp.McpClientFactory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 打开 MCP 源：空传输仍交给工厂，停用与失败文案不在这里收口。
 */
class McpSourceOpenerTest {

    /**
     * 空传输原样交给工厂（工厂按 SSE）。停用源也能打开，启停由调用方决定。
     */
    @Test
    void blankTransportAndDisabledSourceStillOpen() {
        McpClientFactory clients = mock(McpClientFactory.class);
        SecretStore store = mock(SecretStore.class);
        McpClient client = mock(McpClient.class);
        when(clients.require(null)).thenReturn(client);
        ToolSource source = source();
        source.setTransport(null);
        source.setStatus(0);
        source.setAuthHeaderCipher(null);

        McpSourceOpener.Handle handle = new McpSourceOpener(clients, store).open(source);

        assertEquals("http://127.0.0.1/sse", handle.baseUrl());
        assertNull(handle.authHeader());
        assertEquals(client, handle.client());
        verify(clients).require(null);
    }

    /**
     * 内置源不选客户端。非法传输仍是工厂的 BizException，不包一层。
     */
    @Test
    void builtinAndBadTransportKeepTheirOwnFailures() {
        McpClientFactory clients = mock(McpClientFactory.class);
        SecretStore store = mock(SecretStore.class);
        McpSourceOpener opener = new McpSourceOpener(clients, store);
        ToolSource builtin = source();
        builtin.setType("BUILTIN");

        McpSourceOpener.OpenException notMcp = assertThrows(McpSourceOpener.OpenException.class,
                () -> opener.open(builtin));
        assertEquals(McpSourceOpener.Problem.NOT_MCP, notMcp.problem());
        verify(clients, never()).require(org.mockito.ArgumentMatchers.any());

        ToolSource bad = source();
        bad.setTransport("WEBSOCKET");
        when(clients.require("WEBSOCKET")).thenThrow(
                new BizException(ErrorCode.BAD_REQUEST, "传输仅支持 SSE 或 HTTP"));
        BizException transport = assertThrows(BizException.class, () -> opener.open(bad));
        assertEquals("传输仅支持 SSE 或 HTTP", transport.getMessage());
    }

    /**
     * 解密走工具源鉴权头入口，句柄文本不带明文。
     */
    @Test
    void decryptsBySourceIdAndHidesHeader() {
        McpClientFactory clients = mock(McpClientFactory.class);
        SecretStore store = mock(SecretStore.class);
        when(clients.require("SSE")).thenReturn(mock(McpClient.class));
        when(store.decrypt("cipher", SecretContexts.toolSource(8L))).thenReturn("Authorization: Bearer secret");
        ToolSource source = source();
        source.setAuthHeaderCipher("cipher");

        McpSourceOpener.Handle handle = new McpSourceOpener(clients, store).open(source);

        assertEquals("Authorization: Bearer secret", handle.authHeader());
        assertFalse(handle.toString().contains("secret"));
        verify(store).decrypt("cipher", "tool_source:8");
    }

    private static ToolSource source() {
        ToolSource source = new ToolSource();
        source.setId(8L);
        source.setName("demo");
        source.setType("mcp");
        source.setTransport("SSE");
        source.setBaseUrl(" http://127.0.0.1/sse ");
        source.setStatus(1);
        return source;
    }
}
