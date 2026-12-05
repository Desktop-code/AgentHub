package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 方案主结构化计划的平台校验。所属域：runtime（方案主规划）。
 *
 * <p>平台只校验、不改名单：不合法就把失败原因交回方案主重写，绝不在这里补人、删步骤、
 * 重排序或退回 {@code SchemePlanRoster.compose} 的代码组名单。
 *
 * <p>校验项：
 * <ul>
 *   <li>成员 key 必须是本方案启用候选，不能为空、不能重复；</li>
 *   <li>计划不能为空，人数不超过平台上限；</li>
 *   <li>依赖必须指向计划内成员，且只能指向<b>更早出现</b>的成员（计划顺序即拓扑序，不能成环）；</li>
 *   <li>方案里显式标记的闸门候选必须全部出现在计划中，并且前面至少有一位可交回的交付者；</li>
 *   <li>每位成员必须有非空 {@code task}。</li>
 * </ul>
 */
@Component
public class SchemePlanValidator {

    private static final Logger log = LoggerFactory.getLogger(SchemePlanValidator.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单个 task 的最大字符数：计划卡只承载一句话，不写长文。 */
    static final int MAX_TASK_CHARS = 500;

    /**
     * 校验结果。
     *
     * @param members          合法计划成员（数组顺序只是名单排列，执行顺序看 dependsOn）；不合法时为空
     * @param gateReworkTargets 闸门 key → 交回的交付者 key；不合法时为空
     * @param errors           失败原因；空表示合法
     */
    public record PlanResult(List<MaPlanMember> members, Map<String, String> gateReworkTargets,
                             List<String> errors) {

        /** @return true 表示计划合法。 */
        public boolean ok() {
            return errors == null || errors.isEmpty();
        }
    }

    /**
     * 解析并校验模型输出。
     *
     * @param raw        模型正文（可带 Markdown 代码围栏）
     * @param candidates 本轮可用候选
     * @param cap        平台人数上限（{@code maxRouteChildren}）
     * @return 校验结果；失败时 errors 非空
     */
    public PlanResult validate(String raw, List<Candidate> candidates, int cap) {
        List<String> errors = new ArrayList<>();
        if (candidates == null || candidates.isEmpty()) {
            return new PlanResult(List.of(), Map.of(), List.of("本轮没有可用候选，方案主无法规划"));
        }
        if (cap < 1) {
            return new PlanResult(List.of(), Map.of(), List.of("平台人数上限小于 1，方案主无法规划"));
        }
        JsonNode root = readJson(raw, errors);
        if (root == null) {
            return new PlanResult(List.of(), Map.of(), errors);
        }
        JsonNode memberArray = root.isArray() ? root : root.path("members");
        if (!memberArray.isArray() || memberArray.isEmpty()) {
            return new PlanResult(List.of(), Map.of(), List.of("计划不能为空，必须输出 members 数组"));
        }
        // 候选按 route_key 建索引；大小写不敏感，保留候选原始写法回填计划
        Map<String, Candidate> candidateByKey = new LinkedHashMap<>();
        for (Candidate candidate : candidates) {
            String key = keyOf(candidate);
            if (!key.isEmpty()) {
                candidateByKey.putIfAbsent(key.toLowerCase(Locale.ROOT), candidate);
            }
        }
        Map<String, String> canonicalKeyByLower = new LinkedHashMap<>();
        for (Candidate candidate : candidateByKey.values()) {
            canonicalKeyByLower.put(keyOf(candidate).toLowerCase(Locale.ROOT), keyOf(candidate));
        }
        List<MaPlanMember> members = new ArrayList<>();
        Map<String, Integer> indexByKey = new HashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < memberArray.size(); i++) {
            JsonNode one = memberArray.get(i);
            if (one == null || !one.isObject()) {
                errors.add("第 " + (i + 1) + " 位成员不是对象");
                continue;
            }
            String rawKey = one.path("key").asText("").trim();
            if (rawKey.isEmpty()) {
                errors.add("第 " + (i + 1) + " 位成员缺少 key");
                continue;
            }
            Candidate candidate = candidateByKey.get(rawKey.toLowerCase(Locale.ROOT));
            if (candidate == null) {
                errors.add("成员「" + rawKey + "」不在本轮启用候选内，不能发明候选之外的人");
                continue;
            }
            String key = keyOf(candidate);
            String lower = key.toLowerCase(Locale.ROOT);
            if (!seen.add(lower)) {
                errors.add("成员「" + key + "」重复出现，同一候选只能进计划一次");
                continue;
            }
            String task = one.path("task").asText("").trim();
            if (task.isEmpty()) {
                errors.add("成员「" + key + "」缺少 task，必须写清这一位本轮要做什么");
            } else if (task.length() > MAX_TASK_CHARS) {
                task = task.substring(0, MAX_TASK_CHARS);
                log.info("方案主 task 超长已截断 candidate={} chars={}", key, task.length());
            }
            List<String> rawDeps = readDeps(one.path("dependsOn"));
            List<String> deps = new ArrayList<>(rawDeps.size());
            for (String dep : rawDeps) {
                // 依赖写法大小写可能和候选不一致：先归一到候选原始 key，执行期才能匹配 done 集合
                deps.add(canonicalKeyByLower.getOrDefault(dep.toLowerCase(Locale.ROOT), dep));
            }
            // 依赖自身会被成员模型归一化时抹掉；这里先按原文拦住，避免「自己等自己」偷偷变成无依赖
            for (String dep : deps) {
                if (dep.equalsIgnoreCase(key)) {
                    errors.add("成员「" + key + "」的依赖不能指向自己，不能成环");
                }
            }
            members.add(new MaPlanMember(key, RouterTexts.childLabel(candidate.agent()),
                    SchemePlanRoster.isGate(candidate) ? MaPlanMember.ROLE_GATE : MaPlanMember.ROLE_WORK,
                    task, deps,
                    // 询问 / 闸门 / 委托目标一次只派一位；前端开场交接据此不把屏障和普通成员说成同时开跑
                    SchemePlanRoster.isAskOnly(candidate) || SchemePlanRoster.isGate(candidate)
                            || candidate.delegatedTarget()));
            indexByKey.put(lower, members.size());
        }
        if (members.isEmpty()) {
            errors.add("计划里没有一位可用成员");
            return new PlanResult(List.of(), Map.of(), errors);
        }
        if (members.size() > cap) {
            errors.add("计划人数 " + members.size() + " 超过平台上限 " + cap
                    + "，请减少成员后重写；平台不会静默丢掉中间的人");
        }
        // 依赖只能指向更早成员：这样顺序本身就是拓扑序，并行与续跑都按同一份计划恢复
        for (int i = 0; i < members.size(); i++) {
            MaPlanMember member = members.get(i);
            for (String dep : member.dependsOn()) {
                Integer depIndex = indexByKey.get(dep.toLowerCase(Locale.ROOT));
                if (depIndex == null) {
                    errors.add("成员「" + member.key() + "」的依赖「" + dep + "」不在计划内，不能指向计划外的人");
                } else if (depIndex >= i + 1) {
                    errors.add("成员「" + member.key() + "」的依赖「" + dep
                            + "」必须指向计划中更早出现的成员，不能成环");
                }
            }
        }
        // 显式闸门候选必须进计划，且前面要有可交回的交付者；不能靠代码事后补上
        Map<String, String> gateTargets = new LinkedHashMap<>();
        for (Candidate candidate : candidates) {
            if (!SchemePlanRoster.isGate(candidate)) {
                continue;
            }
            String gateKey = keyOf(candidate);
            if (gateKey.isEmpty()) {
                continue;
            }
            Integer gateAt = indexByKey.get(gateKey.toLowerCase(Locale.ROOT));
            if (gateAt == null) {
                errors.add("方案已显式标记闸门「" + gateKey + "」，计划里不能省略");
                continue;
            }
            String deliverer = nearestDeliverer(members, gateAt - 1, candidateByKey, members.get(gateAt - 1));
            if (deliverer.isEmpty()) {
                errors.add("闸门「" + gateKey + "」前没有可交回的交付者，必须安排在交付之后");
            } else {
                gateTargets.put(gateKey, deliverer);
            }
        }
        if (!errors.isEmpty()) {
            return new PlanResult(List.of(), Map.of(), errors);
        }
        return new PlanResult(List.copyOf(members), Map.copyOf(gateTargets), List.of());
    }

    /**
     * 解析 JSON；模型偶尔包 Markdown 围栏，先剥掉再读。
     *
     * @param raw    模型正文
     * @param errors 失败原因出口
     * @return JSON 根；失败时 null
     */
    private static JsonNode readJson(String raw, List<String> errors) {
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("```")) {
            int firstLine = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstLine >= 0 && lastFence > firstLine) {
                text = text.substring(firstLine + 1, lastFence).trim();
            }
        }
        if (text.isEmpty()) {
            errors.add("方案主没有输出计划 JSON");
            return null;
        }
        try {
            JsonNode root = JSON.readTree(text);
            if (root == null || (!root.isObject() && !root.isArray())) {
                errors.add("计划 JSON 不是对象或数组");
                return null;
            }
            return root;
        } catch (Exception ex) {
            errors.add("计划 JSON 解析失败：" + ex.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 读依赖数组；缺失 / 非数组按无依赖处理。
     *
     * @param node JSON 节点
     * @return 依赖 key 列表
     */
    private static List<String> readDeps(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> deps = new ArrayList<>();
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText("").isBlank()) {
                deps.add(item.asText("").trim());
            }
        }
        return List.copyOf(deps);
    }

    /**
     * 闸门可交回的交付者：优先取闸门 {@code dependsOn} 里的直接交付者。
     *
     * <p>按依赖派工后数组顺序不是执行顺序，闸门后面可能还夹着另一路的交付者；
     * 只按「前面最近一位」找会把别的路当成回修对象。没有依赖声明的旧计划仍按原口径
     * 向前找最近一位非闸门、非询问型成员。
     *
     * @param members          计划成员
     * @param from             从该下标开始向前找（旧计划兜底）
     * @param candidateByKey   候选索引（小写 key → 候选）
     * @param gate             闸门成员
     * @return 交付者 key；没有时为空串
     */
    private static String nearestDeliverer(List<MaPlanMember> members, int from,
                                           Map<String, Candidate> candidateByKey, MaPlanMember gate) {
        // 1) 新计划：闸门等谁就交回谁，避免回修串到另一路
        for (String dep : gate.dependsOn()) {
            for (int i = 0; i <= from; i++) {
                MaPlanMember member = members.get(i);
                if (!member.key().equalsIgnoreCase(dep)) {
                    continue;
                }
                Candidate candidate = candidateByKey.get(member.key().toLowerCase(Locale.ROOT));
                if (candidate != null && !SchemePlanRoster.isGate(candidate)
                        && !SchemePlanRoster.isAskOnly(candidate)) {
                    return member.key();
                }
            }
        }
        // 2) 旧计划没有依赖声明：退回「闸门前最近一位交付者」的原口径
        for (int i = from; i >= 0; i--) {
            MaPlanMember member = members.get(i);
            Candidate candidate = candidateByKey.get(member.key().toLowerCase(Locale.ROOT));
            if (!MaPlanMember.ROLE_GATE.equals(member.role())
                    && (candidate == null || !SchemePlanRoster.isAskOnly(candidate))) {
                return member.key();
            }
        }
        return "";
    }

    /**
     * @param candidate 候选
     * @return 去空白后的 route_key；缺失时为空串
     */
    private static String keyOf(Candidate candidate) {
        if (candidate == null || candidate.route() == null || candidate.route().getRouteKey() == null) {
            return "";
        }
        return candidate.route().getRouteKey().trim();
    }
}
