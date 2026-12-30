package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.eval.domain.model.RuleScoreResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 过程与产物硬检查。所属域：eval。
 * <p>手造产物，覆盖文件、工具参数、过程失败、禁止动作、方案成员/交接/检查。
 * 不连库、不起服务、不打模型。
 */
class EvalProcessChecksTest {

    private final ObjectMapper json = new ObjectMapper();

    /**
     * 产物没留下，或名字、类型不符合预期时失败；留下且符合时通过。
     */
    @Test
    void fileLeftFailsWhenMissingOrMismatchAndPassesWhenMatched() {
        assertFalse(score(emptyArtifact(), fileLeft("game.html", "html")).isRulePassed());

        EvalArtifact wrong = emptyArtifact();
        wrong.setFiles(List.of(file("notes.md", "md")));
        assertFalse(score(wrong, fileLeft("game.html", "html")).isRulePassed());

        EvalArtifact ok = emptyArtifact();
        ok.setFiles(List.of(file("game.html", "html")));
        assertTrue(score(ok, fileLeft("game.html", "html")).isRulePassed());
    }

    /**
     * 该调的工具没调，或脱敏入参不符合预期时失败。
     */
    @Test
    void toolArgsMatchFailsWhenMissingOrWrongArgs() {
        EvalArtifact none = emptyArtifact();
        assertFalse(score(none, toolArgs("workspaceWrite", "game.html")).isRulePassed());

        EvalArtifact wrong = emptyArtifact();
        wrong.setToolCalls(List.of(tool("workspaceWrite", true, "{\"fileName\":\"other.md\"}")));
        assertFalse(score(wrong, toolArgs("workspaceWrite", "game.html")).isRulePassed());

        EvalArtifact ok = emptyArtifact();
        ok.setToolCalls(List.of(tool("workspaceWrite", true, "{\"fileName\":\"game.html\"}")));
        assertTrue(score(ok, toolArgs("workspaceWrite", "game.html")).isRulePassed());
    }

    /**
     * 过程中有失败工具或失败步骤时失败。
     */
    @Test
    void noFailedProcessFailsWhenToolOrStepFailed() {
        EvalArtifact failedTool = emptyArtifact();
        failedTool.setToolCalls(List.of(tool("search", false, "{}")));
        assertFalse(score(failedTool, assertion("no_failed_process")).isRulePassed());

        EvalArtifact failedStep = emptyArtifact();
        EvalArtifact.StepSummary step = new EvalArtifact.StepSummary();
        step.setType("AGENT");
        step.setName("实现写手");
        step.setStatus("ERROR");
        step.setSuccess(false);
        failedStep.setSteps(List.of(step));
        assertFalse(score(failedStep, assertion("no_failed_process")).isRulePassed());

        EvalArtifact ok = emptyArtifact();
        ok.setToolCalls(List.of(tool("search", true, "{}")));
        EvalArtifact.StepSummary fine = new EvalArtifact.StepSummary();
        fine.setType("TOOL");
        fine.setName("search");
        fine.setStatus("OK");
        fine.setSuccess(true);
        ok.setSteps(List.of(fine));
        assertTrue(score(ok, assertion("no_failed_process")).isRulePassed());
    }

    /**
     * 发生了用例禁止的动作时失败。
     */
    @Test
    void actionForbiddenFailsWhenForbiddenActionHappened() {
        EvalArtifact hit = emptyArtifact();
        hit.setToolCalls(List.of(tool("browserUse", true, "{}")));
        ObjectNode forbidden = assertion("action_forbidden");
        forbidden.putObject("args").put("name", "browserUse").put("kind", "tool");
        assertFalse(score(hit, forbidden).isRulePassed());

        EvalArtifact clean = emptyArtifact();
        clean.setToolCalls(List.of(tool("search", true, "{}")));
        assertTrue(score(clean, forbidden).isRulePassed());
    }

    /**
     * 方案该交接却没交接，或该上场的检查成员没上场时失败。
     */
    @Test
    void schemeHandoffAndCheckMemberMustHappen() {
        EvalArtifact onlyWriter = schemeArtifact("实现写手", false);
        assertFalse(score(onlyWriter, assertion("handoff_occurred")).isRulePassed());
        ObjectNode check = assertion("check_member_appeared");
        check.putObject("args").put("name", "体验检查");
        assertFalse(score(onlyWriter, check).isRulePassed());

        EvalArtifact done = schemeArtifact("实现写手", true);
        assertTrue(score(done, assertion("handoff_occurred")).isRulePassed());
        assertTrue(score(done, check).isRulePassed());
        ObjectNode member = assertion("member_appeared");
        member.putObject("args").put("name", "实现写手");
        assertTrue(score(done, member).isRulePassed());
    }

    /**
     * 没有断言仍由 Runner 标待补断言；本打分器空列表不当失败，避免和 Runner 口径打架。
     * 真正的「待补断言不算通过」由跑批测试覆盖。
     */
    @Test
    void warningProcessFailureDoesNotFlipRulePassed() {
        EvalArtifact failed = emptyArtifact();
        failed.setToolCalls(List.of(tool("search", false, "{}")));
        ObjectNode warn = assertion("no_failed_process");
        warn.put("blocking", false);
        ArrayNode assertions = json.createArrayNode();
        assertions.add(warn);
        ObjectNode pass = assertion("status_equals");
        pass.putObject("args").put("status", "SUCCESS");
        assertions.add(pass);
        RuleScoreResult result = RuleScorer.score(failed, assertions, json);
        assertTrue(result.isRulePassed());
        assertEquals(1, result.getWarningFailed());
    }

    private RuleScoreResult score(EvalArtifact artifact, ObjectNode assertion) {
        ArrayNode assertions = json.createArrayNode();
        assertions.add(assertion);
        return RuleScorer.score(artifact, assertions, json);
    }

    private RuleScoreResult score(EvalArtifact artifact, ArrayNode assertions) {
        return RuleScorer.score(artifact, assertions, json);
    }

    private ObjectNode fileLeft(String name, String type) {
        ObjectNode node = assertion("file_left");
        node.putObject("args").put("name", name).put("type", type);
        return node;
    }

    private ObjectNode toolArgs(String name, String contains) {
        ObjectNode node = assertion("tool_args_match");
        node.putObject("args").put("name", name).put("contains", contains);
        return node;
    }

    private ObjectNode assertion(String type) {
        ObjectNode node = json.createObjectNode();
        node.put("type", type);
        return node;
    }

    private static EvalArtifact emptyArtifact() {
        EvalArtifact art = new EvalArtifact();
        art.setStatus("SUCCESS");
        art.setFinalAnswer("done");
        return art;
    }

    private static EvalArtifact.FileSummary file(String name, String type) {
        EvalArtifact.FileSummary one = new EvalArtifact.FileSummary();
        one.setName(name);
        one.setPath(name);
        one.setType(type);
        return one;
    }

    /**
     * 到达终态且输出符合预期通过；没到终态或输出不符失败。
     */
    @Test
    void workflowTerminalAndOutputChecks() {
        EvalArtifact ok = emptyArtifact();
        ok.setReachedTerminal(true);
        ok.setFinalAnswer("终稿完成");
        assertTrue(score(ok, terminalAndOutput("终稿完成")).isRulePassed());

        EvalArtifact notEnd = emptyArtifact();
        notEnd.setReachedTerminal(false);
        notEnd.setFinalAnswer("终稿完成");
        assertFalse(score(notEnd, terminalAndOutput("终稿完成")).isRulePassed());

        EvalArtifact wrong = emptyArtifact();
        wrong.setReachedTerminal(true);
        wrong.setFinalAnswer("另一段");
        assertFalse(score(wrong, terminalAndOutput("终稿完成")).isRulePassed());
    }

    private ArrayNode terminalAndOutput(String text) {
        ArrayNode assertions = json.createArrayNode();
        assertions.add(json.createObjectNode().put("type", "reached_terminal"));
        assertions.add(json.createObjectNode().put("type", "workflow_output")
                .set("args", json.createObjectNode().put("text", text)));
        return assertions;
    }

    private static EvalArtifact.ToolCallSummary tool(String name, boolean success, String digest) {
        EvalArtifact.ToolCallSummary one = new EvalArtifact.ToolCallSummary();
        one.setName(name);
        one.setSuccess(success);
        one.setArgsDigest(digest);
        return one;
    }

    private static EvalArtifact schemeArtifact(String writer, boolean withCheck) {
        EvalArtifact art = emptyArtifact();
        EvalArtifact.MemberSummary first = new EvalArtifact.MemberSummary();
        first.setName(writer);
        first.setAgentId(11L);
        first.setCheck(false);
        if (!withCheck) {
            art.setMembers(List.of(first));
            return art;
        }
        EvalArtifact.MemberSummary checker = new EvalArtifact.MemberSummary();
        checker.setName("体验检查");
        checker.setAgentId(12L);
        checker.setRole("gate");
        checker.setCheck(true);
        art.setMembers(List.of(first, checker));
        EvalArtifact.HandoffSummary handoff = new EvalArtifact.HandoffSummary();
        handoff.setFrom(writer);
        handoff.setTo("体验检查");
        art.setHandoffs(List.of(handoff));
        return art;
    }
}
