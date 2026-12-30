package com.agenthub.eval.domain.service;

import com.agenthub.eval.domain.model.AssertionResult;
import com.agenthub.eval.domain.model.EvalArtifact;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 过程与产物硬检查。所属域：eval 的 domain。
 * <p>只读 {@link EvalArtifact} 里已经留下的文件、工具入参摘要、步骤成败、成员与交接，
 * 不看终答里有没有某一句写死的文字。缺字段按失败处理，不编造成功。
 * 线程：无状态。
 */
public final class EvalProcessChecks {

    /** 名称里能认出检查成员的标记，与方案闸门口径对齐 */
    private static final List<String> CHECK_NAME_MARKERS = List.of(
            "检查", "验收", "评审", "测试", "审查", "复核", "质检", "走查");

    private EvalProcessChecks() {
    }

    /**
     * 工作区是否留下符合预期的产物文件。
     *
     * @param art      产物
     * @param args     断言参数：name / type 至少给一个；都不给则只要留下任意文件
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult fileLeft(EvalArtifact art, JsonNode args, boolean blocking) {
        String name = textArg(args, "name", "file");
        String type = textArg(args, "type", "ext");
        List<EvalArtifact.FileSummary> files = art.getFiles() == null ? List.of() : art.getFiles();
        if (files.isEmpty()) {
            return AssertionResult.of("file_left", blocking, false, "工作区没有留下产物文件",
                    describeFileExpect(name, type), "files=0");
        }
        if (name == null && type == null) {
            return AssertionResult.of("file_left", blocking, true, "工作区已留下产物文件",
                    "任意文件", "files=" + files.size());
        }
        for (EvalArtifact.FileSummary one : files) {
            if (one == null) {
                continue;
            }
            if (name != null && !nameMatches(one, name)) {
                continue;
            }
            if (type != null && !typeMatches(one, type)) {
                continue;
            }
            return AssertionResult.of("file_left", blocking, true, "产物文件符合预期",
                    describeFileExpect(name, type), describeFile(one));
        }
        return AssertionResult.of("file_left", blocking, false, "产物文件名字或类型不符合预期",
                describeFileExpect(name, type), summarizeFiles(files));
    }

    /**
     * 指定工具是否调用，且脱敏入参摘要是否符合预期。
     *
     * @param art      产物
     * @param args     须有 name，以及 contains / text / args
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult toolArgsMatch(EvalArtifact art, JsonNode args, boolean blocking) {
        String name = textArg(args, "name", "tool");
        if (name == null) {
            return AssertionResult.of("tool_args_match", blocking, false, "缺少 args.name");
        }
        List<String> needles = argNeedles(args);
        if (needles.isEmpty()) {
            return AssertionResult.of("tool_args_match", blocking, false, "缺少 args.contains / args");
        }
        List<EvalArtifact.ToolCallSummary> tools = art.getToolCalls() == null ? List.of() : art.getToolCalls();
        boolean called = false;
        for (EvalArtifact.ToolCallSummary one : tools) {
            if (one == null || one.getName() == null || !name.equals(one.getName())) {
                continue;
            }
            called = true;
            String digest = one.getArgsDigest() == null ? "" : one.getArgsDigest();
            if (containsAll(digest, needles)) {
                return AssertionResult.of("tool_args_match", blocking, true, "工具参数符合预期",
                        needles.toString(), digest);
            }
        }
        if (!called) {
            return AssertionResult.of("tool_args_match", blocking, false, "该调的工具没调",
                    name, "calls=" + tools.size());
        }
        return AssertionResult.of("tool_args_match", blocking, false, "工具参数不符合预期",
                needles.toString(), summarizeDigests(tools, name));
    }

    /**
     * 过程中是否出现失败的工具或步骤。
     *
     * @param art      产物
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult noFailedProcess(EvalArtifact art, boolean blocking) {
        List<String> failed = new ArrayList<>();
        if (art.getToolCalls() != null) {
            for (EvalArtifact.ToolCallSummary one : art.getToolCalls()) {
                if (one != null && Boolean.FALSE.equals(one.getSuccess())) {
                    failed.add("tool:" + nullToEmpty(one.getName()));
                }
            }
        }
        if (art.getSteps() != null) {
            for (EvalArtifact.StepSummary one : art.getSteps()) {
                if (one == null) {
                    continue;
                }
                if (Boolean.FALSE.equals(one.getSuccess()) || isFailedStatus(one.getStatus())) {
                    failed.add(nullToEmpty(one.getType()) + ":" + nullToEmpty(one.getName()));
                }
            }
        }
        boolean ok = failed.isEmpty();
        return AssertionResult.of("no_failed_process", blocking, ok,
                ok ? "过程中没有失败的工具或步骤" : "过程中有出错的工具或步骤",
                "无失败", ok ? "ok" : failed.toString());
    }

    /**
     * 是否发生了用例禁止的动作（工具、文件或成员上场）。
     *
     * @param art      产物
     * @param args     须有 name；kind 可限定 tool / file / member
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult actionForbidden(EvalArtifact art, JsonNode args, boolean blocking) {
        String name = textArg(args, "name", "action");
        if (name == null) {
            return AssertionResult.of("action_forbidden", blocking, false, "缺少 args.name");
        }
        String kind = textArg(args, "kind", "type");
        boolean hit = false;
        String where = "";
        if (kind == null || "tool".equalsIgnoreCase(kind)) {
            if (toolCalled(art, name)) {
                hit = true;
                where = "tool";
            }
        }
        if (!hit && (kind == null || "file".equalsIgnoreCase(kind))) {
            if (filePresent(art, name)) {
                hit = true;
                where = "file";
            }
        }
        if (!hit && (kind == null || "member".equalsIgnoreCase(kind))) {
            if (memberAppeared(art, name, null)) {
                hit = true;
                where = "member";
            }
        }
        return AssertionResult.of("action_forbidden", blocking, !hit,
                hit ? "发生了禁止的动作" : "未发生禁止的动作",
                name, hit ? where : "none");
    }

    /**
     * 方案里应上场的成员是否出现。
     *
     * @param art      产物
     * @param args     name 或 agent_id
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult memberAppeared(EvalArtifact art, JsonNode args, boolean blocking) {
        String name = textArg(args, "name", "member");
        Long agentId = longArg(args, "agent_id", "agentId");
        if (name == null && agentId == null) {
            return AssertionResult.of("member_appeared", blocking, false, "缺少 args.name 或 args.agent_id");
        }
        boolean ok = memberAppeared(art, name, agentId);
        return AssertionResult.of("member_appeared", blocking, ok,
                ok ? "成员已上场" : "应上场的成员没上场",
                name != null ? name : String.valueOf(agentId), summarizeMembers(art));
    }

    /**
     * 方案是否发生交接。
     *
     * @param art      产物
     * @param args     可选 from / to
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult handoffOccurred(EvalArtifact art, JsonNode args, boolean blocking) {
        String from = textArg(args, "from", "from_member");
        String to = textArg(args, "to", "to_member");
        List<EvalArtifact.HandoffSummary> handoffs = art.getHandoffs() == null ? List.of() : art.getHandoffs();
        boolean ok;
        if (from == null && to == null) {
            ok = !handoffs.isEmpty();
        } else {
            ok = false;
            for (EvalArtifact.HandoffSummary one : handoffs) {
                if (one == null) {
                    continue;
                }
                if (from != null && !from.equals(one.getFrom())) {
                    continue;
                }
                if (to != null && !to.equals(one.getTo())) {
                    continue;
                }
                ok = true;
                break;
            }
        }
        return AssertionResult.of("handoff_occurred", blocking, ok,
                ok ? "交接已发生" : "该交接却没交接",
                (from == null ? "*" : from) + "->" + (to == null ? "*" : to),
                summarizeHandoffs(handoffs));
    }

    /**
     * 该上场的检查成员是否上场。
     *
     * @param art      产物
     * @param args     可选 name / agent_id；都不给则要求至少一位检查成员上场
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult checkMemberAppeared(EvalArtifact art, JsonNode args, boolean blocking) {
        String name = textArg(args, "name", "member");
        Long agentId = longArg(args, "agent_id", "agentId");
        List<EvalArtifact.MemberSummary> members = art.getMembers() == null ? List.of() : art.getMembers();
        boolean ok = false;
        for (EvalArtifact.MemberSummary one : members) {
            if (one == null || !isCheckMember(one)) {
                continue;
            }
            if (name != null && (one.getName() == null || !name.equals(one.getName()))) {
                continue;
            }
            if (agentId != null && !agentId.equals(one.getAgentId())) {
                continue;
            }
            ok = true;
            break;
        }
        return AssertionResult.of("check_member_appeared", blocking, ok,
                ok ? "检查成员已上场" : "该上场的检查成员没上场",
                name != null ? name : (agentId == null ? "任一检查成员" : String.valueOf(agentId)),
                summarizeMembers(art));
    }

    /**
     * 工作流是否到达终态。没到终态失败。
     *
     * @param art      产物
     * @param args     可选 expected，缺省 true
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult reachedTerminal(EvalArtifact art, JsonNode args, boolean blocking) {
        boolean expected = true;
        if (args != null && args.has("expected") && args.get("expected").isBoolean()) {
            expected = args.get("expected").asBoolean();
        }
        boolean actual = Boolean.TRUE.equals(art.getReachedTerminal());
        boolean ok = actual == expected;
        return AssertionResult.of("reached_terminal", blocking, ok,
                ok ? "工作流终态符合预期" : "工作流没到终态",
                String.valueOf(expected), String.valueOf(actual));
    }

    /**
     * 工作流最终输出是否符合用例预期。按终答文本包含关系判断，不把某句写死成唯一正确答案。
     *
     * @param art      产物
     * @param args     text / contains
     * @param blocking 是否硬门禁
     * @return 判定
     */
    public static AssertionResult workflowOutput(EvalArtifact art, JsonNode args, boolean blocking) {
        String text = textArg(args, "text", "contains");
        if (text == null) {
            text = textArg(args, "value", "output");
        }
        if (text == null) {
            return AssertionResult.of("workflow_output", blocking, false, "缺少 args.text");
        }
        String answer = art.getFinalAnswer() == null ? "" : art.getFinalAnswer();
        boolean ok = answer.contains(text);
        return AssertionResult.of("workflow_output", blocking, ok,
                ok ? "最终输出符合预期" : "最终输出不符合预期",
                text, answer.length() > 120 ? answer.substring(0, 120) : answer);
    }

    /**
     * 根据角色或名称判断是否检查成员。角色优先认 critic / gate / check。
     *
     * @param member 成员
     * @return true 表示检查成员
     */
    public static boolean isCheckMember(EvalArtifact.MemberSummary member) {
        if (member == null) {
            return false;
        }
        if (Boolean.TRUE.equals(member.getCheck())) {
            return true;
        }
        String role = member.getRole() == null ? "" : member.getRole().trim().toLowerCase(Locale.ROOT);
        if ("critic".equals(role) || "gate".equals(role) || "check".equals(role)) {
            return true;
        }
        return nameLooksLikeCheck(member.getName());
    }

    /**
     * 名称是否带检查类标记。
     *
     * @param name 成员名
     * @return true 表示名称像检查成员
     */
    public static boolean nameLooksLikeCheck(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        for (String marker : CHECK_NAME_MARKERS) {
            if (name.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static boolean nameMatches(EvalArtifact.FileSummary file, String expected) {
        if (expected.equals(file.getName()) || expected.equals(file.getPath())) {
            return true;
        }
        String path = file.getPath();
        return path != null && (path.endsWith("/" + expected) || path.endsWith("\\" + expected));
    }

    private static boolean typeMatches(EvalArtifact.FileSummary file, String expected) {
        String want = expected.trim().toLowerCase(Locale.ROOT);
        if (want.startsWith(".")) {
            want = want.substring(1);
        }
        String actual = file.getType() == null ? "" : file.getType().trim().toLowerCase(Locale.ROOT);
        if (want.equals(actual)) {
            return true;
        }
        String name = file.getName() == null ? "" : file.getName().toLowerCase(Locale.ROOT);
        return name.endsWith("." + want);
    }

    private static boolean toolCalled(EvalArtifact art, String name) {
        if (art.getToolCalls() == null) {
            return false;
        }
        for (EvalArtifact.ToolCallSummary one : art.getToolCalls()) {
            if (one != null && name.equals(one.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean filePresent(EvalArtifact art, String name) {
        if (art.getFiles() == null) {
            return false;
        }
        for (EvalArtifact.FileSummary one : art.getFiles()) {
            if (one != null && nameMatches(one, name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean memberAppeared(EvalArtifact art, String name, Long agentId) {
        if (art.getMembers() == null) {
            return false;
        }
        for (EvalArtifact.MemberSummary one : art.getMembers()) {
            if (one == null) {
                continue;
            }
            if (name != null && (one.getName() == null || !name.equals(one.getName()))) {
                continue;
            }
            if (agentId != null && !agentId.equals(one.getAgentId())) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean isFailedStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        String raw = status.trim().toUpperCase(Locale.ROOT);
        return "ERROR".equals(raw) || "FAILED".equals(raw) || "CANCELLED".equals(raw);
    }

    private static List<String> argNeedles(JsonNode args) {
        List<String> needles = new ArrayList<>();
        String contains = textArg(args, "contains", "text");
        if (contains != null) {
            needles.add(contains);
        }
        if (args == null) {
            return needles;
        }
        JsonNode node = args.get("args");
        if (node == null) {
            node = args.get("params");
        }
        if (node == null) {
            return needles;
        }
        if (node.isTextual() && !node.asText().isBlank()) {
            needles.add(node.asText());
        } else if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                if (entry.getKey() != null && !entry.getKey().isBlank()) {
                    needles.add(entry.getKey());
                }
                if (entry.getValue() != null && entry.getValue().isValueNode()
                        && !entry.getValue().asText().isBlank()) {
                    needles.add(entry.getValue().asText());
                }
            });
        }
        return needles;
    }

    private static boolean containsAll(String hay, List<String> needles) {
        for (String needle : needles) {
            if (needle == null || needle.isBlank()) {
                continue;
            }
            if (!hay.contains(needle)) {
                return false;
            }
        }
        return true;
    }

    private static String textArg(JsonNode args, String primary, String alias) {
        if (args == null) {
            return null;
        }
        JsonNode node = args.get(primary);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            node = args.get(alias);
        }
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.asText();
        }
        if (!node.isTextual() || node.asText().isBlank()) {
            return null;
        }
        return node.asText().trim();
    }

    private static Long longArg(JsonNode args, String primary, String alias) {
        if (args == null) {
            return null;
        }
        JsonNode node = args.get(primary);
        if (node == null || !node.isNumber()) {
            node = args.get(alias);
        }
        if (node == null || !node.isNumber()) {
            return null;
        }
        return node.asLong();
    }

    private static String describeFileExpect(String name, String type) {
        if (name == null && type == null) {
            return "任意文件";
        }
        return "name=" + name + ",type=" + type;
    }

    private static String describeFile(EvalArtifact.FileSummary file) {
        return nullToEmpty(file.getName()) + "/" + nullToEmpty(file.getType());
    }

    private static String summarizeFiles(List<EvalArtifact.FileSummary> files) {
        List<String> list = new ArrayList<>();
        for (EvalArtifact.FileSummary one : files) {
            if (one != null) {
                list.add(describeFile(one));
            }
        }
        return list.toString();
    }

    private static String summarizeDigests(List<EvalArtifact.ToolCallSummary> tools, String name) {
        List<String> list = new ArrayList<>();
        for (EvalArtifact.ToolCallSummary one : tools) {
            if (one != null && name.equals(one.getName())) {
                list.add(one.getArgsDigest() == null ? "" : one.getArgsDigest());
            }
        }
        return list.toString();
    }

    private static String summarizeMembers(EvalArtifact art) {
        List<String> list = new ArrayList<>();
        if (art.getMembers() != null) {
            for (EvalArtifact.MemberSummary one : art.getMembers()) {
                if (one != null && one.getName() != null) {
                    list.add(one.getName());
                }
            }
        }
        return list.toString();
    }

    private static String summarizeHandoffs(List<EvalArtifact.HandoffSummary> handoffs) {
        List<String> list = new ArrayList<>();
        for (EvalArtifact.HandoffSummary one : handoffs) {
            if (one != null) {
                list.add(nullToEmpty(one.getFrom()) + "->" + nullToEmpty(one.getTo()));
            }
        }
        return list.toString();
    }

    private static String nullToEmpty(String raw) {
        return raw == null ? "" : raw;
    }
}
