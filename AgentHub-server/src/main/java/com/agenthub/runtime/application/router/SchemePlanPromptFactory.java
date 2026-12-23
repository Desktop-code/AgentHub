package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentRuntimeConfig;
import com.agenthub.runtime.application.prompt.SystemPromptAssembler;
import com.agenthub.runtime.domain.model.MaRunSpec;
import com.agenthub.runtime.domain.service.SchemeHistoryTexts;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 方案主本轮计划的提示词装配。所属域：runtime（方案主规划）。
 *
 * <p>系统提示 = 平台前缀 / ROUTER 模板（{@link SystemPromptAssembler#assembleRouter}）
 * + 方案主职责 + 协调规划 Skill 正文 + 本轮候选目录 + JSON 契约。
 * 用户输入 = 本轮问题 + 已有会话上下文 + 结构化事实。
 *
 * <p>候选目录把子 Agent 当成「可调用工具」交给方案主：只给 key、展示名、职责简介与
 * 是否闸门，不给工具原始日志、思考过程或整段历史正文。体量有上限，超限截断并打日志。
 */
@Component
public class SchemePlanPromptFactory {

    /** 会话上下文最多带多少字符；超出截断，避免把整段历史塞进规划。 */
    static final int MAX_HISTORY_CHARS = 6000;

    /** 单条候选简介最多带多少字符。 */
    static final int MAX_DESCRIPTION_CHARS = 300;

    private final SystemPromptAssembler prompts;

    /**
     * @param prompts 平台提示词装配（负责平台前缀与 ROUTER 模板）
     */
    public SchemePlanPromptFactory(SystemPromptAssembler prompts) {
        this.prompts = prompts;
    }

    /**
     * 装配系统提示。
     *
     * @param spec       方案执行来源
     * @param runtime    方案运行配置
     * @param candidates 本轮可用候选
     * @param skillText  协调规划 Skill 正文
     * @param cap        平台人数上限
     * @return 完整系统提示
     */
    public String systemPrompt(MaRunSpec spec, AgentRuntimeConfig runtime, List<Candidate> candidates,
                               String skillText, int cap) {
        StringBuilder prompt = new StringBuilder();
        // 复用方案自己的 ROUTER 模板与平台前缀；方案主不是另起一套模型人设
        SystemPromptAssembler.Assembled assembled = prompts.assembleRouter(
                spec == null ? null : spec.name(), runtime, "本轮由方案主规划子 Agent 计划");
        if (assembled != null && assembled.text() != null && !assembled.text().isBlank()) {
            prompt.append(assembled.text()).append("\n\n");
        }
        prompt.append("你是本业务方案的方案主（协调者）。你只决定本轮请哪些子 Agent、先后顺序与依赖，"
                + "不直接完成子任务，也不替子专家作答。\n");
        prompt.append("子 Agent 对你就像工具：只能从【本轮可用候选】里选择，key 必须原样使用候选的 route_key；"
                + "不得发明候选之外的人，也不得选择未启用的成员。\n\n");
        prompt.append("【协调规划 Skill】\n").append(skillText == null ? "" : skillText.trim()).append("\n\n");
        prompt.append("【本轮可用候选】（route_key｜展示名｜角色｜职责简介）\n");
        for (Candidate candidate : candidates) {
            if (candidate == null || candidate.route() == null) {
                continue;
            }
            String key = candidate.route().getRouteKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            prompt.append("- ").append(key.trim()).append('｜')
                    .append(RouterTexts.childLabel(candidate.agent())).append('｜')
                    .append(SchemePlanRoster.isGate(candidate) ? "闸门" : "执行").append('｜')
                    .append(clip(RouterTexts.descriptionOf(candidate.agent()), MAX_DESCRIPTION_CHARS))
                    .append('\n');
        }
        prompt.append("\n【输出契约】\n");
        prompt.append("只输出一个 JSON 对象，不要 Markdown 代码块以外的解释：\n");
        prompt.append("{\"members\":[{\"key\":\"候选 route_key\",\"task\":\"这一位本轮的一句话子任务\","
                + "\"dependsOn\":[\"前置成员 key\"]}]}\n");
        prompt.append("计划数组顺序只是名单排列，不决定执行顺序；执行顺序严格看 dependsOn："
                + "互不依赖的成员会同时并行开跑，不要把某人放到数组末尾当成「等所有人做完」。"
                + "依赖只能指向名单中已出现的成员（按从前到后声明，避免成环）；没有依赖写空数组。\n");
        prompt.append("本轮最多 ").append(Math.max(1, cap)).append(" 位成员。\n");
        prompt.append("方案里显式标记为闸门的候选必须进计划，并放在它所检查的交付之后。\n");
        prompt.append("已经能从上下文或结构化事实里得到的答案不要再问；用户这轮明确改了的，以新选择为准。\n");
        prompt.append("不要输出工具原始日志、思考过程或长篇解释。\n");
        return prompt.toString();
    }

    /**
     * 装配用户输入。
     *
     * @param userText  本轮用户原文
     * @param modelUser 已注入记忆 / 近轮的上下文；可空
     * @param facts     结构化事实；可空
     * @return 规划调用的用户输入
     */
    public String userPayload(String userText, String modelUser, List<String> facts) {
        StringBuilder payload = new StringBuilder();
        payload.append("本轮用户问题：\n").append(userText == null ? "" : userText.trim()).append("\n\n");
        String history = modelUser == null ? "" : modelUser.trim();
        if (!history.isEmpty() && !history.equals(userText == null ? "" : userText.trim())) {
            // 规划优先看下方结构化事实；前文只留摘要和最近一轮，再受既有 6000 字上限约束
            String shortened = SchemeHistoryTexts.forPlanner(history);
            payload.append("同一会话已有上下文（可能含记忆与近轮）：\n")
                    .append(clipKeepingTail(shortened, MAX_HISTORY_CHARS)).append("\n\n");
        }
        payload.append("【结构化事实】\n");
        if (facts == null || facts.isEmpty()) {
            payload.append("（暂无已落库的询问答复或成员结论）\n");
        } else {
            for (String fact : facts) {
                if (fact != null && !fact.isBlank()) {
                    payload.append("- ").append(fact.trim()).append('\n');
                }
            }
        }
        payload.append("\n请据此生成本轮计划。");
        return payload.toString();
    }

    /**
     * 截断长文本；保留前缀并加省略号。候选简介仍用这一口径，避免把职责开头裁掉。
     *
     * @param text  原文
     * @param limit 上限
     * @return 不超过上限的文本
     */
    private static String clip(String text, int limit) {
        if (text == null) {
            return "";
        }
        String value = text.trim();
        if (value.length() <= limit) {
            return value;
        }
        return value.substring(0, Math.max(0, limit - 1)) + "…";
    }

    /**
     * 会话前文超 6000 字时保留结尾。最近一轮问与答在段尾，裁前缀会把承接裁掉。
     *
     * @param text  已缩短的前文
     * @param limit 既有上限，不得放宽
     * @return 不超过上限的文本
     */
    private static String clipKeepingTail(String text, int limit) {
        if (text == null) {
            return "";
        }
        String value = text.trim();
        if (value.length() <= limit) {
            return value;
        }
        int keep = Math.max(0, limit - 1);
        return "…" + value.substring(value.length() - keep);
    }
}
