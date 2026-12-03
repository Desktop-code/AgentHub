package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.GeneratedFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工作流节点文件范围：署名、沙箱会话、关闭后不再残留。
 */
class WorkflowAgentFileScopeTest {

    @AfterEach
    void close() {
        WorkflowAgentFileScope.close();
    }

    @Test
    void closedScopeKeepsRunIdAndDropsFiles() {
        assertEquals(88L, WorkflowAgentFileScope.sandboxSessionId(88L));
        assertNull(WorkflowAgentFileScope.fileProgress());
        WorkflowAgentFileScope.collect(List.of(new GeneratedFile("2048.py", 4)));
        assertTrue(WorkflowAgentFileScope.snapshot().isEmpty());
    }

    @Test
    void openScopeStampsOwnerAndUsesWorkbenchSession() {
        AtomicReference<GeneratedFile> live = new AtomicReference<>();
        TrialProgress upstream = new TrialProgress() {
            @Override
            public void phase(String phase) {
            }

            @Override
            public void route(String summary) {
            }

            @Override
            public void reasoning(String delta) {
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
            }

            @Override
            public void assistant(String delta) {
                throw new AssertionError("子专家正文不应转发");
            }

            @Override
            public void file(GeneratedFile file) {
                live.set(file);
            }
        };
        WorkflowAgentFileScope.open(upstream, "p-0-root-mini_game_dev", "小游戏研发", 12L);
        assertEquals(12L, WorkflowAgentFileScope.sandboxSessionId(99L));
        WorkflowAgentFileScope.fileProgress().file(new GeneratedFile("2048.py", 20));
        WorkflowAgentFileScope.fileProgress().assistant("不应出现");
        WorkflowAgentFileScope.collect(List.of(new GeneratedFile("2048.py", 20)));
        List<GeneratedFile> saved = new ArrayList<>(WorkflowAgentFileScope.snapshot());
        WorkflowAgentFileScope.close();

        assertEquals("p-0-root-mini_game_dev", live.get().participantId());
        assertEquals("小游戏研发", live.get().participantName());
        assertEquals(1, saved.size());
        assertEquals("2048.py", saved.get(0).fileName());
        assertEquals("p-0-root-mini_game_dev", saved.get(0).participantId());
        assertEquals(99L, WorkflowAgentFileScope.sandboxSessionId(99L));
    }

    /**
     * 节点正文按增量进卡片；中途说明被撤回时，节点投影也要收到同一条撤回，
     * 否则节点里会先冒出一段说明、完成时又被库里终答整段盖掉。
     */
    @Test
    void nodeStepsForwardAssistantAndRetraction() {
        List<String> seen = new ArrayList<>();
        WorkflowNodeStepSink sink = new WorkflowNodeStepSink() {
            @Override
            public void reasoning(String nodeCode, String delta) {
                seen.add("reasoning:" + delta);
            }

            @Override
            public void toolStart(String nodeCode, String name) {
            }

            @Override
            public void tool(String nodeCode, String name, String arguments, String result, boolean success) {
            }

            @Override
            public void assistant(String nodeCode, String delta) {
                seen.add("assistant:" + delta);
            }

            @Override
            public void retractAssistant(String nodeCode, String text) {
                seen.add("retract:" + text);
            }

            @Override
            public void file(String nodeCode, String fileName, long size) {
            }
        };
        WorkflowAgentFileScope.open(null, "p-0-root-wf", "流程", 0L, sink);
        TrialProgress progress = WorkflowAgentFileScope.nodeProgress("n1");
        progress.assistant("先看文件");
        progress.assistantRetracted("先看文件");
        progress.reasoning("先看文件");

        assertEquals(List.of("assistant:先看文件", "retract:先看文件", "reasoning:先看文件"), seen);
    }
}
