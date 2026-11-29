package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.service.InternalToolNames;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 闸门角色（检查 / 验收 / 评审 / 测试）的结构化结论工具（{@code agenthub_gate_result}）。
 * 所属域：runtime 的 infra。
 *
 * <p>为什么必须新做一个工具而不是复用 {@code agenthub_choice}：选项工具表达的是「问用户」，
 * 而闸门结论是「过没过、缺什么」；若让方案主读检查正文再决定，就违反了「平台直接读结构化结果」
 * 的硬约束。本工具只收结论、未满足条件与原因，不携带打回对象 / 名单走向，不做第二套路由。
 *
 * <p>工具纪律：
 * <ul>
 *   <li>只在运行计划中的闸门角色时临时注册，其它成员看不到；</li>
 *   <li>FAIL 必须带至少一条未满足条件；PASS / FAIL / NEED_USER 的 reason 一律必填；</li>
 *   <li>调用对用户不可见（{@link InternalToolNames#isQuiet(String)}），不占工具配额、不进熔断。</li>
 * </ul>
 *
 * <p>线程安全：每次安装都是新实例，只持有本轮那个 {@link GateResultCapture} 引用。
 */
public final class GateResultAgentTool implements AgentTool {

    /** 工具调用名；改名视为契约变更 */
    public static final String TOOL = InternalToolNames.GATE_RESULT;

    /** 调用成功回执：不暴露平台如何交回，只要求模型一句话收尾 */
    private static final String ACK = "{\"ok\":true,\"message\":\"结论已记录。请用一句话向用户说明结果，"
            + "不要重复输出 JSON，也不要自行决定下一位由谁上场。\"}";

    private static final Map<String, Object> PARAMETERS = schema();

    /** 本轮闸门结论采集槽 */
    private final GateResultCapture capture;

    /**
     * @param capture 本轮采集槽，非空
     */
    private GateResultAgentTool(GateResultCapture capture) {
        this.capture = capture;
    }

    /**
     * 把工具注册进本轮 Toolkit。调用方：{@code ReActTrialExecutor} 在装配完业务工具之后。
     *
     * @param toolkit 已装配工具集
     * @param capture 本轮采集槽；null 或 toolkit 为 null 时原样返回
     * @return 同一 toolkit
     */
    public static Toolkit install(Toolkit toolkit, GateResultCapture capture) {
        if (toolkit == null || capture == null) {
            return toolkit;
        }
        // 同一 Toolkit 可能被 P&E 多步复用：已经注册过就不再挂第二个实例
        if (toolkit.getTool(TOOL) != null) {
            return toolkit;
        }
        toolkit.registerAgentTool(new GateResultAgentTool(capture));
        return toolkit;
    }

    /**
     * 闸门角色系统提示里追加的一段说明。只在闸门成员本轮追加，不改受保护前缀。
     *
     * @return 固定说明文案
     */
    public static String promptSection() {
        return "\n\n【检查结论】你是本轮方案的检查角色。完成检查后必须调用工具 " + TOOL
                + " 给出结构化结论：verdict 只能是 PASS（通过）、FAIL（不通过）或 NEED_USER（任务可能理解有误、需要问用户）；"
                + "reason 一律必填，通过也要写一句原因。FAIL 时 unmet 必须列出未满足的条件（逐条、具体、可核对）。"
                + "NEED_USER 时 reason 写清原因，并且必须再调用 agenthub_choice 给出问题和至少两个选项；"
                + "只给 NEED_USER、没有问题和选项，不算可执行结论。"
                + "有缺口必须给 FAIL，不要只在正文写「通过 / 走查结论记为通过」；你自己不改稿、不代替交付者补齐。"
                + "不要另写一篇散文结论，也不要自行决定下一位由谁上场。";
    }

    /** {@inheritDoc} */
    @Override
    public String getName() {
        return TOOL;
    }

    /** {@inheritDoc} */
    @Override
    public String getDescription() {
        return "检查角色给出结构化验收结论：verdict=PASS/FAIL/NEED_USER；reason 一律必填；"
                + "FAIL 时用 unmet 列出未满足条件。需用户确认时再调用 agenthub_choice 给出问题和选项。";
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> getParameters() {
        return PARAMETERS;
    }

    /** {@inheritDoc} 与内置工具同口径：参数必须严格符合 schema */
    @Override
    public Boolean getStrict() {
        return Boolean.TRUE;
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> getOutputSchema() {
        return null;
    }

    /** {@inheritDoc} 只收进本轮上下文，不产生副作用 */
    @Override
    public boolean isReadOnly() {
        return true;
    }

    /** {@inheritDoc} */
    @Override
    public boolean isReturnDirect() {
        return false;
    }

    /**
     * 收下一份闸门结论。参数不合法时返回错误结果（模型可见，可自己修正），不写入采集槽。
     *
     * @param param 引擎入参：verdict + unmet[] + reason
     * @return 成功回执或错误说明
     */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromCallable(() -> {
            Map<String, Object> input = param == null ? null : param.getInput();
            MaGateResult result = read(input);
            if (result == null) {
                return ToolResultBlock.error(TOOL,
                        "结论结构不合法：verdict 必须是 PASS / FAIL / NEED_USER；reason 一律必填；"
                                + "FAIL 还必须提供至少一条 unmet。请修正后重新调用。");
            }
            capture.accept(result);
            return new ToolResultBlock(TOOL, TOOL,
                    List.of(TextBlock.builder().text(ACK).build()), null, ToolResultState.SUCCESS);
        });
    }

    /**
     * 把工具入参映射成结论并校验必需字段。
     *
     * @param input 引擎给的对象参数，可空
     * @return 合法结论；任何一项不合格返回 null
     */
    private static MaGateResult read(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        String verdict = asText(input.get("verdict")).toUpperCase();
        if (!MaGateResult.PASS.equals(verdict)
                && !MaGateResult.FAIL.equals(verdict)
                && !MaGateResult.NEED_USER.equals(verdict)) {
            return null;
        }
        List<String> unmet = readUnmet(input.get("unmet"));
        String reason = asText(input.get("reason"));
        // 通过也要有一句原因，否则展示结论无处可来，也不能从正文补
        if (reason.isBlank()) {
            return null;
        }
        // FAIL 没有条件就无法「只补未满足条件」，宁可让模型重写一次
        if (MaGateResult.FAIL.equals(verdict) && unmet.isEmpty()) {
            return null;
        }
        return new MaGateResult(verdict, unmet, reason);
    }

    /**
     * @param raw 未满足条件的原始参数
     * @return 字符串列表；非数组时返回空表
     */
    private static List<String> readUnmet(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (Object item : list) {
            items.add(asText(item));
        }
        return items;
    }

    /**
     * @param value 参数值，可空
     * @return 去首尾空白后的字符串；非字符串按 toString 收下
     */
    private static String asText(Object value) {
        if (value == null) {
            return "";
        }
        return value instanceof String text ? text.trim() : value.toString().trim();
    }

    /**
     * 工具参数 schema。手写而不是注解生成：需要枚举 + 字符串数组。
     *
     * @return 不可变 schema
     */
    private static Map<String, Object> schema() {
        Map<String, Object> verdict = new LinkedHashMap<>();
        verdict.put("type", "string");
        verdict.put("enum", List.of(MaGateResult.PASS, MaGateResult.FAIL, MaGateResult.NEED_USER));
        verdict.put("description", "PASS=通过；FAIL=不通过；NEED_USER=任务可能理解有误，需要问用户");

        Map<String, Object> unmet = new LinkedHashMap<>();
        unmet.put("type", "array");
        unmet.put("description", "FAIL 时必填：逐条列出未满足的条件，每条都应是可核对的具体缺口");
        unmet.put("items", Map.of("type", "string"));

        Map<String, Object> reason = new LinkedHashMap<>();
        reason.put("type", "string");
        reason.put("description", "一律必填：通过、不通过或需用户确认的一句话原因");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("verdict", verdict);
        properties.put("unmet", unmet);
        properties.put("reason", reason);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        root.put("properties", properties);
        root.put("required", List.of("verdict", "reason"));
        return Collections.unmodifiableMap(root);
    }
}
