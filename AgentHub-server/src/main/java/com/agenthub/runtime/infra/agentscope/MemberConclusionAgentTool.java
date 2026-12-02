package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.model.MemberConclusion;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;
import com.agenthub.runtime.domain.service.InternalToolNames;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import reactor.core.publisher.Mono;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 方案成员的一句话结论工具（{@code agenthub_member_conclusion}）。
 * 所属域：runtime 的 infra。
 *
 * <p>结论必须在同一次模型调用里作为字段交出。平台只校验这个字段，不在交卷后再调一次模型写摘要，
 * 也不从正文截第一句。设计 / 实现写「做了什么」，点评 / 说明写一句总评；
 * 询问和需用户确认走 {@code agenthub_choice}，不要调用本工具。
 *
 * <p>只在本轮计划里的非闸门、非询问成员上临时注册。调用对用户不可见，不占工具配额、不进熔断。
 */
public final class MemberConclusionAgentTool implements AgentTool {

    /** 工具调用名；改名视为契约变更 */
    public static final String TOOL = InternalToolNames.MEMBER_CONCLUSION;

    private static final String ACK = "{\"ok\":true,\"message\":\"结论已记录。正文保持完整稿，不要把结论再抄成摘要。\"}";

    private static final Map<String, Object> PARAMETERS = schema();

    /** 本轮结论采集槽 */
    private final MemberConclusionCapture capture;

    /**
     * @param capture 本轮采集槽，非空
     */
    private MemberConclusionAgentTool(MemberConclusionCapture capture) {
        this.capture = capture;
    }

    /**
     * 把工具注册进本轮 Toolkit。
     *
     * @param toolkit 已装配工具集
     * @param capture 本轮采集槽；null 或 toolkit 为 null 时原样返回
     * @return 同一 toolkit
     */
    public static Toolkit install(Toolkit toolkit, MemberConclusionCapture capture) {
        if (toolkit == null || capture == null) {
            return toolkit;
        }
        if (toolkit.getTool(TOOL) != null) {
            return toolkit;
        }
        toolkit.registerAgentTool(new MemberConclusionAgentTool(capture));
        return toolkit;
    }

    /**
     * 成员系统提示里追加的一段说明。只在本轮计划里非闸门、非询问的成员上追加。
     *
     * <p>措辞不点名「设计 / 实现」：点评 / 说明这类排在检查之后的成员同样要交一句，
     * 只是它交的是总评而不是交付说明。
     *
     * @return 固定说明文案
     */
    public static String promptSection() {
        return "\n\n【交卷结论】你是本轮方案里要交一句话结论的成员。继续往下走之前，必须在同一次回答里调用工具 "
                + TOOL + "，用 conclusion 填一句话：设计 / 实现写你交付了什么，点评 / 说明写你的总评。"
                + "这一句是独立字段，平台只认这个字段；不要只在正文里先写一句总结来代替。"
                + "只能写一句、不要换行，也不要把正文或实现要点粘进这个字段；超长或含换行不会被截成前几行放行。"
                + "正文仍写完整稿。若要向用户确认，改调用 agenthub_choice 给出问题和选项，这时不要调用本工具。"
                + "不要自报角色，不要写「已完成」。";
    }

    /** {@inheritDoc} */
    @Override
    public String getName() {
        return TOOL;
    }

    /** {@inheritDoc} */
    @Override
    public String getDescription() {
        return "交卷时填写一句话结论（conclusion）：设计 / 实现写交付了什么，点评 / 说明写总评。"
                + "这是独立字段，不能用正文代替。向用户确认时不要调用。";
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> getParameters() {
        return PARAMETERS;
    }

    /** {@inheritDoc} */
    @Override
    public Boolean getStrict() {
        return Boolean.TRUE;
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> getOutputSchema() {
        return null;
    }

    /** {@inheritDoc} */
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
     * 收下一句话。空白不写入采集槽，让模型在同一次调用里补。
     *
     * @param param 引擎入参：conclusion
     * @return 成功回执或错误说明
     */
    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromCallable(() -> {
            Map<String, Object> input = param == null ? null : param.getInput();
            String reject = rejectReason(input);
            if (reject != null) {
                return ToolResultBlock.error(TOOL, reject);
            }
            MemberConclusion conclusion = read(input);
            if (conclusion == null) {
                return ToolResultBlock.error(TOOL, "conclusion 不能为空。请用一句话说明做了什么，然后重新调用。");
            }
            capture.accept(conclusion);
            return new ToolResultBlock(TOOL, TOOL,
                    List.of(TextBlock.builder().text(ACK).build()), null, ToolResultState.SUCCESS);
        });
    }

    /**
     * 不能收下时给模型看的原因。空白、超长、含换行分开说，避免模型以为截一段就能过。
     *
     * @param input 引擎给的对象参数，可空
     * @return 错误说明；可以收下时 null
     */
    private static String rejectReason(Map<String, Object> input) {
        String text = textOf(input);
        if (text.isEmpty()) {
            return "conclusion 不能为空。请用一句话说明做了什么，然后重新调用。";
        }
        if (!MemberConclusion.acceptable(text)) {
            return "conclusion 只能是一句、不能换行，也不能把正文粘进来。"
                    + "平台不会截取前几行放行。请改成一句话后重新调用。";
        }
        return null;
    }

    /**
     * @param input 引擎给的对象参数，可空
     * @return 合法结论；不合格时 null
     */
    private static MemberConclusion read(Map<String, Object> input) {
        return MemberConclusion.of(textOf(input));
    }

    /**
     * @param input 引擎给的对象参数，可空
     * @return 去空白后的 conclusion；没有时为空串
     */
    private static String textOf(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        Object raw = input.get("conclusion");
        return raw == null ? "" : (raw instanceof String value ? value.trim() : raw.toString().trim());
    }

    /**
     * @return 不可变 schema
     */
    private static Map<String, Object> schema() {
        Map<String, Object> conclusion = new LinkedHashMap<>();
        conclusion.put("type", "string");
        conclusion.put("description", "一句话说明这次做了什么；必填，不能用正文代替");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("conclusion", conclusion);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "object");
        root.put("properties", properties);
        root.put("required", List.of("conclusion"));
        return Collections.unmodifiableMap(root);
    }
}
