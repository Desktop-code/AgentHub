package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.service.limit.ToolResultOffloadPolicy;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallMarker;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallProbe;
import com.agenthub.runtime.domain.service.sandbox.SandboxCallSignals;
import com.agenthub.runtime.domain.service.sandbox.SandboxMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceExecResult;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceFileEntry;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceSandboxFacade;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteMode;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceWriteResult;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 单次工具调用容器标记的单测。所属域：runtime 的 infra 测试。
 *
 * <p>只验证展示信号的产生与传递，不启动 Spring、不连库、不创建容器：
 * <ol>
 *   <li>标记写入 / 扫描 / 剔除是纯字符串行为；</li>
 *   <li>工具包装层按 toolCallId 记信号，并把标记从回灌正文里剔除；</li>
 *   <li>探针只在前后的模式都为 CONTAINER 时认容器，降级或目录模式不认；</li>
 *   <li>没有信号时既不加标记，也不臆造容器。</li>
 * </ol>
 */
class SandboxCallMarkerTest {

    /** 工具返回值里的容器标记必须被剔除，模型上下文里不能留下机械字符。 */
    @Test
    void wrapperRecordsSignalAndStripsMarker() {
        SandboxCallSignals signals = new SandboxCallSignals();
        AgentTool tool = new FileMarkerAgentTool(
                new FakeTool("workspaceReadFile", SandboxCallMarker.mark("正文")),
                null, null, 0, null, ToolResultOffloadPolicy.READ_FILE_TOOL, signals);

        ToolResultBlock result = tool.callAsync(param("call-1")).block();
        assertEquals("正文", firstText(result));
        assertTrue(signals.takeContainer("call-1"), "这次调用应记下容器信号");
        // 读取即删除：同一个 id 不会被第二次消费
        assertFalse(signals.takeContainer("call-1"));
    }

    /** 目录调用没有标记；包装层不能凭空造出容器信号。 */
    @Test
    void wrapperDoesNotRecordWhenNoMarker() {
        SandboxCallSignals signals = new SandboxCallSignals();
        AgentTool tool = new FileMarkerAgentTool(
                new FakeTool("workspaceReadFile", "正文"),
                null, null, 0, null, ToolResultOffloadPolicy.READ_FILE_TOOL, signals);

        ToolResultBlock result = tool.callAsync(param("call-2")).block();
        assertEquals("正文", firstText(result));
        assertFalse(signals.takeContainer("call-2"));
        assertEquals(0, signals.pendingCount());
    }

    /** 没有信号表时仍要剔除标记，避免它漏进模型上下文。 */
    @Test
    void markerIsStrippedEvenWithoutSignalTable() {
        AgentTool tool = new FileMarkerAgentTool(
                new FakeTool("workspaceReadFile", SandboxCallMarker.mark("正文")),
                null, null, 0, null, ToolResultOffloadPolicy.READ_FILE_TOOL, null);

        ToolResultBlock result = tool.callAsync(param("call-3")).block();
        assertEquals("正文", firstText(result));
    }

    /** 调用前后都是容器才算容器；中途降级为目录时不得标。 */
    @Test
    void probeRequiresContainerBeforeAndAfter() {
        FakeFacade facade = new FakeFacade(SandboxMode.CONTAINER);
        SandboxCallProbe container = SandboxCallProbe.beginForRawSession(facade, "trial-1");
        assertTrue(container != null && container.usedContainer());

        SandboxCallProbe downgraded = SandboxCallProbe.beginForRawSession(facade, "trial-1");
        facade.mode = SandboxMode.DIRECTORY;
        assertFalse(downgraded != null && downgraded.usedContainer(), "中途降级后不得再标容器");

        SandboxCallProbe directory = SandboxCallProbe.beginForRawSession(facade, "trial-1");
        assertFalse(directory != null && directory.usedContainer());
        assertNull(SandboxCallProbe.beginForRawSession(null, "trial-1"));
    }

    // ---------------- 夹具 ----------------

    private static ToolCallParam param(String callId) {
        return ToolCallParam.builder()
                .toolUseBlock(ToolUseBlock.builder()
                        .id(callId)
                        .name("workspaceReadFile")
                        .input(Map.of())
                        .build())
                .input(Map.of())
                .runtimeContext(RuntimeContext.builder().sessionId("trial-1-agent-1-1").build())
                .build();
    }

    private static String firstText(ToolResultBlock result) {
        return ((TextBlock) result.getOutput().get(0)).getText();
    }

    /** 固定返回正文的工具替身。 */
    private static final class FakeTool implements AgentTool {
        private final String name;
        private final String body;

        private FakeTool(String name, String body) {
            this.name = name;
            this.body = body;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getDescription() {
            return "测试工具";
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.just(ToolResultBlock.text(body));
        }
    }

    /** 只实现模式读取的门面替身；其余方法不应被本测试调用。 */
    private static final class FakeFacade implements WorkspaceSandboxFacade {
        private SandboxMode mode;

        private FakeFacade(SandboxMode mode) {
            this.mode = mode;
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public SandboxMode activeMode() {
            return mode;
        }

        @Override
        public SandboxMode modeOf(String normalizedSessionKey) {
            return mode;
        }

        @Override
        public String sessionKey(String rawSessionId) {
            return rawSessionId;
        }

        @Override
        public WorkspaceWriteResult write(String rawSessionId, String fileName, byte[] content,
                                          WorkspaceWriteMode mode, long maxBytes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public byte[] read(String rawSessionId, String fileName, long maxBytes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean exists(String rawSessionId, String fileName) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<WorkspaceFileEntry> list(String rawSessionId, int maxDepth, int maxEntries) {
            throw new UnsupportedOperationException();
        }

        @Override
        public WorkspaceExecResult exec(String rawSessionId, List<String> command, Duration timeout) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Path resolveHostPath(String rawSessionId, String fileName) throws WorkspaceAccessException {
            throw new UnsupportedOperationException();
        }

        @Override
        public Path resolveInsideSandbox(String rawSessionId, String fileName) throws WorkspaceAccessException {
            throw new UnsupportedOperationException();
        }

        @Override
        public Path sandboxRoot(String rawSessionId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Path longTermSessionRoot(String rawSessionId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Path resolveStoredPath(String rawSessionId, String storagePath) {
            throw new UnsupportedOperationException();
        }
    }
}
