package com.agenthub.runtime.domain.service;

import java.util.ArrayList;
import java.util.List;

/**
 * 从已渲染的方案会话前文里再截出各环节需要的短版。所属域：runtime。
 *
 * <p>判路由只要摘要加最近一轮；继承父历史的成员要摘要加最近一两轮；
 * 方案主规划优先看结构化事实，前文同样只留最近一轮。只改长度，不改段落标记，
 * 也不改【当前用户】。没有段标记的纯文本原样返回，避免把单 Agent 或降级原文误切。
 */
public final class SchemeHistoryTexts {

    /** 判路由 / 方案主规划保留的最近对话轮数 */
    public static final int JUDGE_ROUNDS = 1;
    /** 规划前文与判路由同一短口径：结构化事实另段给出 */
    public static final int PLANNER_ROUNDS = 1;
    /** 单意图且允许继承父历史的成员保留的最近对话轮数 */
    public static final int MEMBER_ROUNDS = 2;

    private SchemeHistoryTexts() {
    }

    /**
     * 判路由短版：摘要 + 最近一轮问与答 + 当前用户。
     *
     * @param modelUser 已拼好的用户侧前文
     * @return 短版前文；无法识别段落时原样返回
     */
    public static String forJudge(String modelUser) {
        return keepRecentRounds(modelUser, JUDGE_ROUNDS);
    }

    /**
     * 方案主规划短版：与判路由相同轮数，事实仍由规划装配器另段附上。
     *
     * @param modelUser 已拼好的用户侧前文
     * @return 短版前文
     */
    public static String forPlanner(String modelUser) {
        return keepRecentRounds(modelUser, PLANNER_ROUNDS);
    }

    /**
     * 继承父历史的成员：摘要 + 最近一两轮 + 当前用户。
     *
     * @param modelUser 已拼好的用户侧前文
     * @return 短版前文
     */
    public static String forInheritMember(String modelUser) {
        return keepRecentRounds(modelUser, MEMBER_ROUNDS);
    }

    /**
     * 保留摘要、最近若干对话轮和当前用户段。
     *
     * @param modelUser 已渲染前文
     * @param rounds    要保留的最近对话轮数（以用户问为界）
     * @return 缩短后的文本
     */
    public static String keepRecentRounds(String modelUser, int rounds) {
        if (modelUser == null || modelUser.isBlank()) {
            return modelUser == null ? "" : modelUser;
        }
        if (!hasSectionMark(modelUser)) {
            return modelUser;
        }
        int keepRounds = Math.max(rounds, 1);
        String summary = sectionBody(modelUser, UserPromptSections.SUMMARY_MARK,
                UserPromptSections.RECENT_MARK, UserPromptSections.SHORT_MARK, UserPromptSections.CURRENT_MARK);
        String recent = sectionBody(modelUser, UserPromptSections.RECENT_MARK,
                UserPromptSections.SHORT_MARK, UserPromptSections.CURRENT_MARK);
        String current = sectionBody(modelUser, UserPromptSections.CURRENT_MARK);
        List<Turn> turns = parseTurns(recent);
        List<Turn> kept = lastRounds(turns, keepRounds);
        StringBuilder text = new StringBuilder();
        if (!summary.isBlank()) {
            text.append(UserPromptSections.SUMMARY_MARK).append('\n').append(summary.trim()).append("\n\n");
        }
        if (!kept.isEmpty()) {
            text.append(UserPromptSections.RECENT_MARK).append('\n');
            for (Turn turn : kept) {
                text.append(turn.assistant ? "助手：" : "用户：").append(turn.text).append('\n');
            }
        }
        text.append(UserPromptSections.CURRENT_MARK).append('\n').append(current);
        return text.toString();
    }

    /**
     * 是否已经是带段标记的会话前文。没有标记时不能按轮切，否则会把本轮原文切坏。
     */
    static boolean hasSectionMark(String text) {
        return text.contains(UserPromptSections.SUMMARY_MARK)
                || text.contains(UserPromptSections.RECENT_MARK)
                || text.contains(UserPromptSections.CURRENT_MARK);
    }

    /**
     * 取某一段正文（不含段标记）。找不到该段时返回空串。
     */
    static String sectionBody(String text, String mark, String... nextMarks) {
        int at = text.indexOf(mark);
        if (at < 0) {
            return "";
        }
        int from = at + mark.length();
        if (from < text.length() && text.charAt(from) == '\n') {
            from++;
        }
        int to = text.length();
        for (String next : nextMarks) {
            int peer = text.indexOf(next, from);
            if (peer >= 0 && peer < to) {
                to = peer;
            }
        }
        return text.substring(from, to).trim();
    }

    /**
     * 按「用户： / 助手：」行首切近轮。正文里的换行跟在当前轮后面，不另起一轮。
     */
    static List<Turn> parseTurns(String recent) {
        List<Turn> turns = new ArrayList<>();
        if (recent == null || recent.isBlank()) {
            return turns;
        }
        Turn current = null;
        String[] lines = recent.split("\n", -1);
        for (String line : lines) {
            if (line.startsWith("用户：")) {
                if (current != null) {
                    turns.add(current);
                }
                current = new Turn(false, line.substring("用户：".length()));
                continue;
            }
            if (line.startsWith("助手：")) {
                if (current != null) {
                    turns.add(current);
                }
                current = new Turn(true, line.substring("助手：".length()));
                continue;
            }
            if (current == null) {
                continue;
            }
            current = current.append(line);
        }
        if (current != null) {
            turns.add(current);
        }
        return turns;
    }

    /**
     * 从最后一轮往前数，留够指定个数的用户问，以及这些问后面的答复。
     * 近轮里若只有助手答复、没有用户问，则整段留下，避免把必要答复裁掉。
     */
    static List<Turn> lastRounds(List<Turn> turns, int rounds) {
        if (turns == null || turns.isEmpty()) {
            return List.of();
        }
        int seenUsers = 0;
        int from = 0;
        boolean sawUser = false;
        for (int i = turns.size() - 1; i >= 0; i--) {
            if (!turns.get(i).assistant) {
                sawUser = true;
                seenUsers++;
                from = i;
                if (seenUsers >= rounds) {
                    break;
                }
            }
        }
        if (!sawUser) {
            return List.copyOf(turns);
        }
        return List.copyOf(turns.subList(from, turns.size()));
    }

    /**
     * 近轮里的一条。所属域：runtime。
     */
    static final class Turn {
        private final boolean assistant;
        private final String text;

        private Turn(boolean assistant, String text) {
            this.assistant = assistant;
            this.text = text == null ? "" : text;
        }

        private Turn append(String line) {
            String next = text.isEmpty() ? line : text + "\n" + line;
            return new Turn(assistant, next);
        }
    }
}
