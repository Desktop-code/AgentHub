package com.agenthub.runtime.domain.service;

import com.agenthub.memory.domain.model.ContextTurn;
import com.agenthub.memory.domain.model.WindowState;
import com.agenthub.memory.domain.service.ContextWindowPlanner;

import java.util.ArrayList;
import java.util.List;

/**
 * 方案会话只读前文的窗口裁剪。所属域：runtime。
 *
 * <p>方案会话不写单 Agent 记忆窗口，因此不能走滚动摘要。这里只按现有记忆策略的
 * 轮数和字符上限丢掉过旧轮次；被丢掉的部分若没有已有摘要，由调用方用收口里的
 * 结构化结论代替，本类不调模型、不写 Redis。
 *
 * <p>裁完后必须保住「最近一轮」：上一轮用户问题和其后的必要答复。方案一轮会写下
 * 多条成员助手事件，若只按条数截尾巴，上一问可能整段消失。
 */
public final class SchemeHistoryWindow {

    private SchemeHistoryWindow() {
    }

    /**
     * 按策略上限裁窗口，不改摘要槽、不复制策略对象以外的状态。
     *
     * @param source   预览得到的窗口；空则返回空窗口
     * @param current  本轮用户话，用于识别窗口末尾尚未从近轮里拿掉的当前轮
     * @param maxTurns 策略轮数上限
     * @param maxChars 策略字符上限
     * @return 裁剪结果：窗口副本 + 是否丢掉了旧轮
     */
    public static Result cap(WindowState source, String current, int maxTurns, int maxChars) {
        WindowState capped = new WindowState();
        if (source == null) {
            return new Result(capped, false);
        }
        capped.setSummary(source.getSummary() == null ? "" : source.getSummary());
        List<ContextTurn> turns = copyTurns(source.getTurns());
        if (turns.isEmpty()) {
            capped.setTurns(turns);
            return new Result(capped, false);
        }
        int turnsCap = Math.max(maxTurns, 1);
        int charsCap = Math.max(maxChars, 1);
        ContextWindowPlanner.Decision decision = ContextWindowPlanner.decide(turns, turnsCap, charsCap);
        List<ContextTurn> kept = decision.overflow()
                ? new ArrayList<>(decision.tail())
                : new ArrayList<>(turns);
        // 条数裁完仍可能丢掉上一问：一轮里成员回复条数经常超过窗口上限
        kept = ensureLastHistoryRound(turns, kept, current);
        kept = trimCharsKeepingLastRound(kept, current, charsCap);
        boolean overflow = kept.size() < turns.size() || chars(kept) < chars(turns);
        capped.setTurns(kept);
        return new Result(capped, overflow);
    }

    /**
     * 若裁剪后的尾巴里已经没有上一轮用户问，就把那一问及其后的答复补回来。
     *
     * @param original 裁剪前全部轮次
     * @param kept     按上限留下的尾巴
     * @param current  本轮用户话
     * @return 仍含最近一轮问与答的列表
     */
    static List<ContextTurn> ensureLastHistoryRound(List<ContextTurn> original, List<ContextTurn> kept,
                                                    String current) {
        int lastUser = lastHistoryUserIndex(original, current);
        if (lastUser < 0) {
            return kept;
        }
        ContextTurn needle = original.get(lastUser);
        if (containsTurn(kept, needle)) {
            return kept;
        }
        // 尾巴从上一问开始重取：必要答复跟在这一问后面，不能只补一句用户话
        return new ArrayList<>(original.subList(lastUser, original.size()));
    }

    /**
     * 字符仍超上限时从最旧轮丢掉，但最近一轮问与答整段留下。
     *
     * @param kept     已按轮数裁过的列表
     * @param current  本轮用户话
     * @param maxChars 字符上限
     * @return 尽量压进上限、且保住最近一轮的列表
     */
    static List<ContextTurn> trimCharsKeepingLastRound(List<ContextTurn> kept, String current, int maxChars) {
        List<ContextTurn> turns = new ArrayList<>(kept);
        int lastUser = lastHistoryUserIndex(turns, current);
        int floor = lastUser < 0 ? Math.max(0, turns.size() - 1) : lastUser;
        while (turns.size() > 1 && chars(turns) > maxChars && floor > 0) {
            turns.remove(0);
            floor--;
        }
        return turns;
    }

    /**
     * 最近一轮的用户问下标：跳过窗口末尾与本轮原文相同的当前用户轮。
     *
     * @param turns   窗口轮次
     * @param current 本轮用户话
     * @return 下标；没有上一问时为 -1
     */
    static int lastHistoryUserIndex(List<ContextTurn> turns, String current) {
        if (turns == null || turns.isEmpty()) {
            return -1;
        }
        int end = turns.size();
        ContextTurn last = turns.get(end - 1);
        String spoken = current == null ? "" : current.trim();
        if (last != null && "user".equalsIgnoreCase(last.getRole()) && spoken.equals(trim(last.getText()))) {
            end = end - 1;
        }
        for (int i = end - 1; i >= 0; i--) {
            ContextTurn turn = turns.get(i);
            if (turn != null && "user".equalsIgnoreCase(turn.getRole())) {
                return i;
            }
        }
        return -1;
    }

    private static boolean containsTurn(List<ContextTurn> turns, ContextTurn needle) {
        if (turns == null || needle == null) {
            return false;
        }
        for (ContextTurn turn : turns) {
            if (turn == needle) {
                return true;
            }
            if (turn != null && sameTurn(turn, needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameTurn(ContextTurn left, ContextTurn right) {
        return role(left).equals(role(right)) && trim(left.getText()).equals(trim(right.getText()));
    }

    private static List<ContextTurn> copyTurns(List<ContextTurn> turns) {
        List<ContextTurn> copy = new ArrayList<>();
        if (turns == null) {
            return copy;
        }
        for (ContextTurn turn : turns) {
            if (turn == null) {
                continue;
            }
            copy.add(ContextTurn.of(turn.getRole(), turn.getText()));
        }
        return copy;
    }

    private static int chars(List<ContextTurn> turns) {
        int sum = 0;
        if (turns == null) {
            return 0;
        }
        for (ContextTurn turn : turns) {
            sum += turn == null || turn.getText() == null ? 0 : turn.getText().length();
        }
        return sum;
    }

    private static String role(ContextTurn turn) {
        return turn == null || turn.getRole() == null ? "" : turn.getRole();
    }

    private static String trim(String text) {
        return text == null ? "" : text.trim();
    }

    /**
     * 一次只读裁剪的结果。
     *
     * @param state    裁后的窗口副本
     * @param overflow 是否丢掉了旧轮
     */
    public record Result(WindowState state, boolean overflow) {
    }
}
