package com.agenthub.workflow.infra;

import com.agenthub.admin.domain.enums.RecordStatus;
import com.agenthub.tool.domain.model.ToolItem;
import com.agenthub.tool.domain.model.ToolSource;
import com.agenthub.tool.domain.repository.ToolItemRepository;
import com.agenthub.tool.domain.repository.ToolSourceRepository;
import com.agenthub.tool.domain.service.McpSourceOpener;
import com.agenthub.tool.infra.mcp.McpClient;
import com.agenthub.workflow.domain.WorkflowNodeFailure;
import com.agenthub.workflow.domain.service.WorkflowToolInvoker;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * TOOL 节点执行实现。所属域：workflow 的 infra。
 * <p>只接 MCP 工具源（复用现网 {@link McpClient#callTool}）；BUILTIN 工具需要绕过模型
 * 反射调用 {@code @Tool} 方法，明确报中文失败。传输、地址和解密交给 {@link McpSourceOpener}，
 * 停用仍按本节点自己的句子拒绝。
 * <p>密钥边界：鉴权头只随句柄出站，不写日志、不进节点 output。
 */
@Component
public class McpWorkflowToolInvoker implements WorkflowToolInvoker {

    private static final Logger log = LoggerFactory.getLogger(McpWorkflowToolInvoker.class);

    private final ToolItemRepository items;
    private final ToolSourceRepository sources;
    private final McpSourceOpener sourcesOpen;

    /**
     * @param items       工具项目
     * @param sources     工具源
     * @param sourcesOpen 打开 MCP 源（地址、传输、鉴权头、客户端）
     */
    public McpWorkflowToolInvoker(ToolItemRepository items, ToolSourceRepository sources,
                                  McpSourceOpener sourcesOpen) {
        this.items = items;
        this.sources = sources;
        this.sourcesOpen = sourcesOpen;
    }

    /** {@inheritDoc} */
    @Override
    public String invoke(Long toolId, JsonNode args) {
        ToolItem item = items.findById(toolId)
                .orElseThrow(() -> new WorkflowNodeFailure("绑定的工具项不存在或已删除"));
        if (!RecordStatus.isEnabled(item.getStatus())) {
            throw new WorkflowNodeFailure("绑定的工具「" + item.getName() + "」已停用");
        }
        ToolSource source = sources.findById(item.getSourceId())
                .orElseThrow(() -> new WorkflowNodeFailure("工具源不存在，无法调用工具「" + item.getName() + "」"));
        if (!RecordStatus.isEnabled(source.getStatus())) {
            throw new WorkflowNodeFailure("工具源「" + source.getName() + "」已停用");
        }
        // 非法传输仍是工厂的 BizException，交给引擎按原来的方式收口，不包成节点失败
        McpSourceOpener.Handle handle;
        try {
            handle = sourcesOpen.open(source);
        } catch (McpSourceOpener.OpenException ex) {
            throw new WorkflowNodeFailure(failureOf(item, source, ex));
        }
        String arguments = args == null || args.isNull() || args.isEmpty() ? "{}" : args.toString();
        try {
            String result = handle.client().callTool(handle.baseUrl(), handle.authHeader(), item.getName(), arguments);
            if (result == null || result.isBlank()) {
                throw new WorkflowNodeFailure("工具「" + item.getName() + "」返回为空");
            }
            return result;
        } catch (WorkflowNodeFailure ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("工作流 TOOL 节点调用失败 toolId={} sourceId={} type={}",
                    toolId, source.getId(), ex.getClass().getSimpleName());
            throw new WorkflowNodeFailure("工具「" + item.getName() + "」调用失败："
                    + (ex.getMessage() == null ? "未知错误" : ex.getMessage()), ex);
        }
    }

    /**
     * 打开失败仍用本节点原来的句子。停用那句不从这里出，同步文案也不能拿来替换。
     *
     * @param item   工具项，BUILTIN 句子要带工具名
     * @param source 工具源
     * @param ex     打开失败
     * @return 节点失败文案
     */
    private String failureOf(ToolItem item, ToolSource source, McpSourceOpener.OpenException ex) {
        return switch (ex.problem()) {
            case NOT_MCP -> "工具「" + item.getName() + "」属于 BUILTIN 源，"
                    + "TOOL 节点直调本刀未接线；请改用 AGENT 节点";
            case MISSING_ADDRESS -> "MCP 源「" + source.getName() + "」未配置地址";
            case DECRYPT_FAILED -> {
                RuntimeException cause = ex.getCause() instanceof RuntimeException runtime ? runtime : ex;
                // 只记录类型，不打印密文 / 明文
                log.warn("工作流 TOOL 节点鉴权头解密失败 sourceId={} type={}",
                        source.getId(), cause.getClass().getSimpleName());
                yield "MCP 源「" + source.getName() + "」鉴权头解密失败";
            }
        };
    }
}
