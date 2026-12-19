package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.WorkflowRunView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 落库骨架必须尽量保留节点思考步。所属域：runtime 的 domain。
 *
 * <p>钉住的症状：多节点、长正文的收口卡带上过程步后会刚好比 16K 上限多几十个字。
 * 旧压缩顺序先整卡剥掉 steps，直播收口后落库的骨架就再也没有 REASONING，
 * 节点里的「思考与工具执行过程」在本轮结束和刷新后一起消失。
 *
 * <p>边界：纯序列化，不连库、不写事件。
 */
class WorkflowRunJsonStepsTest {

    /**
     * 长正文 + 多节点思考：骨架仍须留下 REASONING，不能因为略超上限就整卡剥步。
     */
    @Test
    @DisplayName("骨架略超上限时仍保留节点思考步")
    void compactKeepsReasoningWhenSlightlyOverLimit() {
        String stored = WorkflowRunJson.compact(longCard());

        assertTrue(stored.length() <= WorkflowRunJson.STORAGE_LIMIT,
                "骨架不能超过落库上限：" + stored.length());
        assertTrue(stored.contains("\"REASONING\""), "思考步必须留在骨架里：" + stored);
        assertTrue(stored.contains("先把目标和验收标准写清楚"), stored);
        assertTrue(stored.contains("猜数字.html"), "文件行也不能被挤掉：" + stored);
        assertFalse(stored.contains("\"output\""), "节点正文仍不进骨架");
    }

    /**
     * 没有过程步的节点：压缩后也不补空 steps，前端才不会画出空折叠。
     */
    @Test
    @DisplayName("没有思考的节点压缩后仍不带空过程")
    void compactDoesNotInventEmptySteps() {
        WorkflowRunView.Node silent = new WorkflowRunView.Node(
                "play_design", "玩法设计", "AGENT", "SUCCESS", "已完成",
                "规则已定稿", List.of(), List.of(), "", 1);
        WorkflowRunView view = new WorkflowRunView("小游戏研发", "mini_game_dev", "SUCCESS",
                "规则已定稿", List.of(silent), null, null, 30L);

        String stored = WorkflowRunJson.compact(view);

        assertFalse(stored.contains("\"steps\""), stored);
        assertFalse(stored.contains("REASONING"), stored);
    }

    /**
     * 造一张接近真实收口体积的卡：长正文、多个带思考和文件的 AGENT 节点。
     *
     * @return 直播收口同形的视图
     */
    private static WorkflowRunView longCard() {
        List<WorkflowRunView.Node> nodes = new ArrayList<>();
        nodes.add(agent("play_design", "玩法设计", "先把目标和验收标准写清楚。" + "思".repeat(380),
                List.of()));
        for (int round = 1; round <= 3; round += 1) {
            nodes.add(agent("impl_r" + round, "游戏实现",
                    "按规则写出可运行页面。" + "思".repeat(380),
                    List.of(new WorkflowRunView.NodeFile("猜数字.html", 12000 + round))));
            nodes.add(agent("check_r" + round, "体验检查",
                    "对照验收标准检查页面。" + "思".repeat(380),
                    List.of()));
        }
        nodes.add(agent("play_review", "游戏点评", "从可玩性和完整性点评。" + "思".repeat(380),
                List.of()));
        String answer = "已明确实现语言是 HTML。".repeat(500);
        return new WorkflowRunView("小游戏研发", "mini_game_dev", "PAUSED_HUMAN",
                answer, nodes, null, null, 30L);
    }

    /**
     * 造一个带思考步的 AGENT 节点。
     *
     * @param code     节点编码
     * @param name     展示名
     * @param thinking 思考正文
     * @param files    文件行
     * @return 节点视图
     */
    private static WorkflowRunView.Node agent(String code, String name, String thinking,
                                              List<WorkflowRunView.NodeFile> files) {
        List<WorkflowRunView.Step> steps = List.of(
                new WorkflowRunView.Step("REASONING", "", thinking, ""),
                new WorkflowRunView.Step("TOOL", "workspaceWriteFile", "已写入文件", "DONE"));
        return new WorkflowRunView.Node(code, name, "AGENT", "SUCCESS", "已完成",
                "节点正文", steps, files, "", 1);
    }
}
