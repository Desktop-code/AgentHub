package com.agenthub.runtime.domain.service.modelreply;

import com.agenthub.runtime.domain.model.PlanStep;
import com.agenthub.runtime.domain.service.modelreply.ModelReplyJson;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 解析计划模型输出。所属域：runtime，纯逻辑，不依赖引擎与 Spring。
 *
 * 约定模型输出有序 JSON 数组：{@code [{"seq":1,"title":"...","detail":"..."}, ...]}。
 * 容错：允许 markdown 代码块包裹、单对象、seq 缺失或重复（按出现顺序重排）、
 * 以及「只有 title 字段」的退化写法；超出 maxSteps 的部分直接丢弃。
 * 解析不出任何有效步骤时返回空列表，由调用方决定降级（退化为单步 ReAct）。
 */
public final class PlanOutputParser {

    /** 单步标题上限，超出截断，避免模型把整段正文塞进标题 */
    private static final int TITLE_MAX = 120;

    /** 单步说明上限 */
    private static final int DETAIL_MAX = 600;

    private PlanOutputParser() {
    }

    /**
     * @param reply    模型原文
     * @param maxSteps 步数硬顶；小于 1 时按 1
     * @return 按 seq 从 1 连续编号的步骤；无效或为空时返回空列表
     */
    public static List<PlanStep> parse(String reply, int maxSteps) {
        int cap = Math.max(1, maxSteps);
        Optional<JsonNode> root = ModelReplyJson.firstValue(reply);
        if (root.isEmpty()) {
            return List.of();
        }
        JsonNode node = root.get();
        List<JsonNode> elements = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(elements::add);
        } else if (node.isObject()) {
            elements.add(node);
        } else {
            return List.of();
        }
        List<PlanStep> steps = new ArrayList<>();
        // seq 一律按出现顺序重排：模型给出的序号重复或跳号都不能影响串行执行顺序
        int seq = 1;
        for (JsonNode element : elements) {
            if (steps.size() >= cap) {
                break;
            }
            if (element == null || !element.isObject()) {
                continue;
            }
            String title = clip(textOf(element, "title"), TITLE_MAX);
            if (title.isEmpty()) {
                // 兼容 "step" / "name" 两种写法；都没有就跳过该元素
                title = clip(textOf(element, "step"), TITLE_MAX);
            }
            if (title.isEmpty()) {
                title = clip(textOf(element, "name"), TITLE_MAX);
            }
            if (title.isEmpty()) {
                continue;
            }
            String detail = clip(textOf(element, "detail"), DETAIL_MAX);
            if (detail.isEmpty()) {
                detail = clip(textOf(element, "description"), DETAIL_MAX);
            }
            steps.add(new PlanStep(seq++, title, detail));
        }
        return steps;
    }

    private static String textOf(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return "";
        }
        String text = child.asText();
        return text == null ? "" : text.trim();
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.length() <= max) {
            return normalized;
        }
        return normalized.substring(0, max - 1) + "…";
    }
}
