package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.service.TrialProgress;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 判路由思考出口窄测。所属域：runtime（AgentScope 适配）。
 *
 * <p>用户手测要求网关入口「先思考（结束后可折叠）、再出交接正文」。判定调用的正文是
 * 给解析器读的 JSON，不能进消息流；但它的真实思考必须透传，且刷新后仍要由
 * {@code RouterJudge} 的旁路抄写落库。这里守住「只放行 reasoning」这条边界。
 */
class ReActTrialExecutorThinkingOnlyTest {

    /**
     * 思考增量与「思考中」阶段必须透传，正文 / 路由 / 工具不得进消息流。
     */
    @Test
    void forwardsOnlyReasoning() {
        TrialProgress delegate = mock(TrialProgress.class);
        TrialProgress sink = ReActTrialExecutor.thinkingOnly(delegate);

        sink.phase("reasoning");
        sink.phase("answering");
        sink.reasoning("用户要做五子棋，先判断交给游戏研发团队");
        sink.assistant("{\"route_key\":\"game_team\"}");
        sink.route("交给游戏研发团队");
        sink.tool("noop", "{}", "{}", true);

        verify(delegate).phase("reasoning");
        verify(delegate, never()).phase("answering");
        verify(delegate).reasoning("用户要做五子棋，先判断交给游戏研发团队");
        verify(delegate, never()).assistant(anyString());
        verify(delegate, never()).route(anyString());
        verify(delegate, never()).tool(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    /** 没有下游出口时返回 null，调用方无需额外判空。 */
    @Test
    void nullProgressStaysNull() {
        assertNull(ReActTrialExecutor.thinkingOnly(null));
    }
}
