package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.service.MemberConclusionJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 方案主规划用的会话结构化事实。所属域：runtime。
 *
 * <p>只从已落库的事件摘要组装三类短事实：已答复询问、成员结论、闸门通过 / 不通过。
 * 不读工具原始日志、思考过程和整段成员正文——那些既超出规划需要，也会把提示词撑爆。
 *
 * <p>为什么优先复用已有事件：询问答复在 {@code CHOICE + USER}，成员结论在
 * {@code ASSISTANT.summary} 的 {@code memberConclusion} 字段，闸门结果也由成员结论承载。
 * 不新建会话事实表；只有这些字段不足以判断时才考虑落一份会话级事实。
 *
 * <p>体积：最多 {@value #MAX_ITEMS} 条，单条 {@value #MAX_ITEM_CHARS} 字，合计
 * {@value #MAX_TOTAL_CHARS} 字；超限截断并打日志，不无上限拼接。
 */
@Component
public class SchemeSessionFacts {

    private static final Logger log = LoggerFactory.getLogger(SchemeSessionFacts.class);

    /** 规划上下文里最多带多少条事实。 */
    static final int MAX_ITEMS = 12;
    /** 单条事实最大字符数。 */
    static final int MAX_ITEM_CHARS = 200;
    /** 全部事实合计最大字符数。 */
    static final int MAX_TOTAL_CHARS = 4000;

    private final RunEventRepository events;

    /**
     * @param events 试跑事件仓储（只读摘要列）
     */
    public SchemeSessionFacts(RunEventRepository events) {
        this.events = events;
    }

    /**
     * 组装本会话的结构化事实。
     *
     * @param sessionId 会话主键；空则返回空列表
     * @return 去重后的短事实；没有时为空列表
     */
    public List<String> collect(Long sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        List<RunEvent> rows;
        try {
            rows = events.listSummariesBySessionId(sessionId);
        } catch (RuntimeException ex) {
            // 事实只是规划增强，读失败不能把主链拖死；空事实仍可凭对话历史规划
            log.warn("读取方案会话事实失败，本轮按空事实规划 sessionId={} type={}",
                    sessionId, ex.getClass().getSimpleName());
            return List.of();
        }
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Set<String> facts = new LinkedHashSet<>();
        String pendingQuestion = null;
        for (RunEvent row : rows) {
            if (row == null) {
                continue;
            }
            String type = row.getEventType() == null ? "" : row.getEventType().trim();
            String summary = row.getSummary() == null ? "" : row.getSummary().trim();
            if (EventType.CHOICE.code().equalsIgnoreCase(type)) {
                // 询问题面在摘要里；下一条用户事件才是答复
                pendingQuestion = summary.isBlank() ? null : summary;
                continue;
            }
            if (EventType.USER.code().equalsIgnoreCase(type)) {
                if (pendingQuestion != null && !summary.isBlank()) {
                    add(facts, "已答复询问：" + pendingQuestion + " → " + summary);
                    pendingQuestion = null;
                }
                continue;
            }
            if (EventType.ASSISTANT.code().equalsIgnoreCase(type)) {
                // 成员结论 / 闸门通过与否都写在 assistant 摘要的 memberConclusion 字段
                String conclusion = MemberConclusionJson.read(summary);
                if (!conclusion.isBlank()) {
                    add(facts, "成员结论：" + conclusion);
                }
            }
        }
        if (facts.isEmpty()) {
            return List.of();
        }
        List<String> limited = new ArrayList<>(Math.min(facts.size(), MAX_ITEMS));
        int total = 0;
        for (String fact : facts) {
            if (limited.size() >= MAX_ITEMS) {
                log.info("方案会话事实超过条数上限，已截断 sessionId={} total={} kept={}",
                        sessionId, facts.size(), limited.size());
                break;
            }
            String clipped = clip(fact);
            if (total + clipped.length() > MAX_TOTAL_CHARS) {
                log.info("方案会话事实超过总字数上限，已截断 sessionId={} totalChars={}",
                        sessionId, total);
                break;
            }
            limited.add(clipped);
            total += clipped.length();
        }
        return List.copyOf(limited);
    }

    /**
     * 追加一条事实；空值与重复项跳过。
     *
     * @param facts 目标集合
     * @param fact  事实文本
     */
    private static void add(Set<String> facts, String fact) {
        if (fact != null && !fact.isBlank()) {
            facts.add(fact.trim());
        }
    }

    /**
     * 单条截断，保留前缀并加省略号。
     *
     * @param fact 原文
     * @return 不超过 {@link #MAX_ITEM_CHARS} 字的文本
     */
    private static String clip(String fact) {
        if (fact.length() <= MAX_ITEM_CHARS) {
            return fact;
        }
        return fact.substring(0, MAX_ITEM_CHARS - 1) + "…";
    }
}
