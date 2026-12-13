package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.model.acl.UnifiedChatRequest;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 引擎思考开关 → ACL 扩展位 的桥接窄测。所属域：runtime（infra）。
 *
 * <p>锁住两件事：引擎只在非机械交接的调用里设思考预算，桥接层把它翻成统一层扩展位（不写厂商字段名）；
 * 没有预算的普通调用不带任何思考扩展位，出站与改前一致。
 */
class AcpRequestMapperThinkingTest {

    private final AcpRequestMapper mapper = new AcpRequestMapper(new com.fasterxml.jackson.databind.ObjectMapper());

    /**
     * 引擎给了思考预算：统一请求带 runtime.thinking 与预算两个扩展位。
     */
    @Test
    void carriesThinkingBudgetIntoExtensions() {
        GenerateOptions options = GenerateOptions.builder().thinkingBudget(2048).build();

        UnifiedChatRequest request = mapper.toRequest(messages(), null, options, true);

        assertTrue(request.wantsThinking());
        assertEquals(2048, request.thinkingBudget());
    }

    /**
     * 普通调用（无预算 / 无参数）：不带思考扩展位，Adapter 不会因此多塞字段。
     */
    @Test
    void leavesExtensionsEmptyWithoutThinking() {
        UnifiedChatRequest noBudget = mapper.toRequest(messages(), null,
                GenerateOptions.builder().build(), true);
        assertFalse(noBudget.wantsThinking());

        UnifiedChatRequest noOptions = mapper.toRequest(messages(), null, null, true);
        assertFalse(noOptions.wantsThinking());
    }

    /**
     * @return 一条最小的用户消息，够映射即可
     */
    private static List<Msg> messages() {
        Msg msg = Msg.builderForRole(MsgRole.USER)
                .content(List.of(TextBlock.builder().text("判定这次交卷是否偏离").build()))
                .build();
        return List.of(msg);
    }
}
