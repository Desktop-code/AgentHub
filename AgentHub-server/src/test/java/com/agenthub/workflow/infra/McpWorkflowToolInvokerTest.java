package com.agenthub.workflow.infra;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import com.agenthub.tool.domain.model.ToolItem;
import com.agenthub.tool.domain.model.ToolSource;
import com.agenthub.tool.domain.repository.ToolItemRepository;
import com.agenthub.tool.domain.repository.ToolSourceRepository;
import com.agenthub.tool.domain.service.McpSourceOpener;
import com.agenthub.tool.infra.mcp.McpClientFactory;
import com.agenthub.spi.crypto.SecretStore;
import com.agenthub.workflow.domain.WorkflowNodeFailure;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工作流工具节点打开 MCP 源后，停用、内置和非法传输仍是原来的三种结果。
 */
class McpWorkflowToolInvokerTest {

    /**
     * 停用是节点自己的句子；内置源仍提示改用 AGENT 节点；非法传输仍是 BizException。
     */
    @Test
    void keepsDistinctFailures() {
        ToolItemRepository items = mock(ToolItemRepository.class);
        ToolSourceRepository sources = mock(ToolSourceRepository.class);
        McpClientFactory clients = mock(McpClientFactory.class);
        McpWorkflowToolInvoker invoker = new McpWorkflowToolInvoker(
                items, sources, new McpSourceOpener(clients, mock(SecretStore.class)));
        ToolItem item = new ToolItem();
        item.setId(4L);
        item.setName("lookup");
        item.setSourceId(8L);
        item.setStatus(1);
        when(items.findById(4L)).thenReturn(Optional.of(item));

        ToolSource disabled = source();
        disabled.setStatus(0);
        when(sources.findById(8L)).thenReturn(Optional.of(disabled));
        WorkflowNodeFailure stopped = assertThrows(WorkflowNodeFailure.class, () -> invoker.invoke(4L, null));
        assertEquals("工具源「demo」已停用", stopped.getMessage());
        verify(clients, never()).require(org.mockito.ArgumentMatchers.any());

        ToolSource builtin = source();
        builtin.setType("BUILTIN");
        when(sources.findById(8L)).thenReturn(Optional.of(builtin));
        WorkflowNodeFailure notMcp = assertThrows(WorkflowNodeFailure.class, () -> invoker.invoke(4L, null));
        assertTrue(notMcp.getMessage().contains("属于 BUILTIN 源"));
        assertTrue(notMcp.getMessage().contains("请改用 AGENT 节点"));

        ToolSource bad = source();
        bad.setTransport("WEBSOCKET");
        when(sources.findById(8L)).thenReturn(Optional.of(bad));
        when(clients.require("WEBSOCKET")).thenThrow(
                new BizException(ErrorCode.BAD_REQUEST, "传输仅支持 SSE 或 HTTP"));
        BizException transport = assertThrows(BizException.class, () -> invoker.invoke(4L, null));
        assertEquals("传输仅支持 SSE 或 HTTP", transport.getMessage());
    }

    private static ToolSource source() {
        ToolSource source = new ToolSource();
        source.setId(8L);
        source.setName("demo");
        source.setType("MCP");
        source.setTransport("SSE");
        source.setBaseUrl("http://127.0.0.1/sse");
        source.setStatus(1);
        return source;
    }
}
