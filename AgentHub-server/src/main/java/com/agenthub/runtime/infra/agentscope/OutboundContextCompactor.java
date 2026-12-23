package com.agenthub.runtime.infra.agentscope;

import com.agenthub.runtime.domain.service.InternalToolNames;
import com.agenthub.runtime.domain.service.limit.ToolResultOffloadPolicy;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 方案成员出站上下文压缩。所属域：runtime 的 infra。
 *
 * <p>只改送给模型的消息副本：读文件、闸门判定、交结论这些步骤本身仍发生，
 * 直播 / 回放仍按工具事件与时间线记录，不在这里删步骤。
 *
 * <p>两条互不替代的规则：
 * <ul>
 *   <li>同一份落盘产物未改动时，后续读文件回执不再重复附上全文；上文必须仍保留第一次拿到的当前全文。</li>
 *   <li>闸门判定、交结论这类只产出一句话的后续调用，不再带上这一步用不到的产物全文、上一稿全文和旧工具结果。
 *       真正做检查、需要看内容的那一次（上一跳刚拿到读文件结果）仍送当前全文。</li>
 * </ul>
 *
 * <p>单 Agent / 工作流不会装闸门结论或成员结论工具，本类直接放行，避免改到那些链路的出站。
 */
public final class OutboundContextCompactor {

    /** 超过该长度的工具结果 / 上一稿，在一句话调用里视为「这一步用不到的全文」。 */
    static final int BULKY_CHARS = 400;

    private OutboundContextCompactor() {
    }

    /**
     * 按本轮工具集压缩出站消息。
     *
     * @param messages 已做过通用截断的消息；可空
     * @param tools    本轮工具 schema；没有闸门 / 成员结论工具时原样返回
     * @return 送给模型的消息副本；无需改写时返回原列表
     */
    public static List<Msg> compact(List<Msg> messages, List<ToolSchema> tools) {
        if (messages == null || messages.isEmpty() || !maMemberTools(tools)) {
            return messages;
        }
        // 先去掉未改动文件的重复全文，再判断这一跳是不是只交一句话
        List<Msg> deduped = dedupeUnchangedReads(messages);
        if (oneSentenceCall(deduped, tools)) {
            return compactOneSentence(deduped);
        }
        return deduped;
    }

    /**
     * 本轮是否是方案计划里要交闸门结论或成员结论的成员。
     *
     * @param tools 本轮工具；可空
     * @return true 表示可以做出站压缩
     */
    static boolean maMemberTools(List<ToolSchema> tools) {
        if (tools == null || tools.isEmpty()) {
            return false;
        }
        for (ToolSchema tool : tools) {
            if (tool == null || tool.getName() == null) {
                continue;
            }
            String name = tool.getName().trim();
            if (InternalToolNames.GATE_RESULT.equals(name)
                    || InternalToolNames.MEMBER_CONCLUSION.equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 未改动的落盘产物：同一份读文件全文只在第一次出现时送给模型。
     *
     * <p>后续相同回执改成短说明，但必须确认第一次全文仍留在本轮出站消息里，
     * 避免只告诉模型「没变」、却把已经拿到的全文从它能看到的内容里拿掉。
     *
     * @param messages 当前出站消息
     * @return 去重后的消息；没有重复时返回原列表
     */
    static List<Msg> dedupeUnchangedReads(List<Msg> messages) {
        Map<String, String> firstFullByBody = new LinkedHashMap<>();
        boolean changed = false;
        List<Msg> out = new ArrayList<>(messages.size());
        for (Msg msg : messages) {
            Msg next = dedupeOneRead(msg, firstFullByBody);
            if (next != msg) {
                changed = true;
            }
            out.add(next);
        }
        return changed ? out : messages;
    }

    /**
     * 上一跳已经写出正文、且没有再调业务工具时，这一跳只需要交闸门判定或一句话结论。
     *
     * <p>上一跳若刚拿到读文件结果，这一跳仍是「看内容做检查 / 写稿」，必须保留当前全文。
     *
     * @param messages 当前出站消息
     * @param tools    本轮工具
     * @return true 表示按一句话调用压缩
     */
    static boolean oneSentenceCall(List<Msg> messages, List<ToolSchema> tools) {
        if (!maMemberTools(tools) || messages == null || messages.isEmpty()) {
            return false;
        }
        Msg last = lastNonSystem(messages);
        if (last == null || last.getRole() != MsgRole.ASSISTANT) {
            return false;
        }
        // 还在调读文件 / 写文件等业务工具：这一跳之后仍可能要看全文，不能提前抽走
        if (hasBusinessToolUse(last)) {
            return false;
        }
        return !assistantText(last).isBlank();
    }

    /**
     * 一句话调用：产物全文、上一稿全文、旧工具结果改成短说明，原始任务消息保持不动。
     *
     * @param messages 已做读文件去重的消息
     * @return 压缩后的消息
     */
    static List<Msg> compactOneSentence(List<Msg> messages) {
        boolean changed = false;
        List<Msg> out = new ArrayList<>(messages.size());
        for (Msg msg : messages) {
            Msg next = compactOneSentenceMsg(msg);
            if (next != msg) {
                changed = true;
            }
            out.add(next);
        }
        return changed ? out : messages;
    }

    /**
     * 单条读文件回执：第一次保留全文，后面相同正文改成短说明。
     *
     * @param msg            当前消息
     * @param firstFullByBody 已送给模型的读文件全文 → 占位（正文本身）
     * @return 可能改写后的消息
     */
    private static Msg dedupeOneRead(Msg msg, Map<String, String> firstFullByBody) {
        if (msg == null || msg.getContent() == null || msg.getContent().isEmpty()) {
            return msg;
        }
        boolean changed = false;
        List<ContentBlock> blocks = new ArrayList<>(msg.getContent().size());
        for (ContentBlock block : msg.getContent()) {
            if (block instanceof ToolResultBlock result
                    && ToolResultOffloadPolicy.READ_FILE_TOOL.equals(result.getName())) {
                String body = resultText(result);
                if (isFullReadBody(body) && firstFullByBody.containsKey(body)) {
                    // 上文已有同一份当前全文：这一次读文件仍发生，只是不再把全文再送一遍
                    blocks.add(replaceResultText(result, unchangedReadNote(body)));
                    changed = true;
                    continue;
                }
                if (isFullReadBody(body)) {
                    firstFullByBody.put(body, body);
                }
            }
            blocks.add(block);
        }
        return changed ? msg.withContent(blocks) : msg;
    }

    /**
     * 一句话调用里压缩单条消息：用户任务不动，长工具结果和上一稿换成短说明。
     *
     * @param msg 当前消息
     * @return 可能改写后的消息
     */
    private static Msg compactOneSentenceMsg(Msg msg) {
        if (msg == null || msg.getRole() == MsgRole.SYSTEM || msg.getRole() == MsgRole.USER) {
            return msg;
        }
        if (msg.getContent() == null || msg.getContent().isEmpty()) {
            return msg;
        }
        boolean changed = false;
        List<ContentBlock> blocks = new ArrayList<>(msg.getContent().size());
        for (ContentBlock block : msg.getContent()) {
            if (block instanceof ToolResultBlock result) {
                String body = resultText(result);
                if (shouldStripToolResult(result.getName(), body)) {
                    blocks.add(replaceResultText(result, strippedToolNote(result.getName())));
                    changed = true;
                    continue;
                }
            } else if (block instanceof TextBlock textBlock && msg.getRole() == MsgRole.ASSISTANT) {
                String text = textBlock.getText();
                if (text != null && text.length() > BULKY_CHARS) {
                    blocks.add(TextBlock.builder().text(strippedDraftNote()).build());
                    changed = true;
                    continue;
                }
            }
            blocks.add(block);
        }
        return changed ? msg.withContent(blocks) : msg;
    }

    /**
     * 旧工具结果是否属于这一步用不到的全文。短回执留下，避免把「写成功」也抹掉。
     *
     * @param toolName 工具名
     * @param body     结果正文
     * @return true 表示应换成短说明
     */
    private static boolean shouldStripToolResult(String toolName, String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        if (ToolResultOffloadPolicy.READ_FILE_TOOL.equals(toolName) && isFullReadBody(body)) {
            return true;
        }
        return body.length() > BULKY_CHARS;
    }

    /**
     * 读文件成功回执才带全文；失败短句不去重、也不当产物全文。
     *
     * @param body 工具结果
     * @return true 表示这是一份可读的文件正文
     */
    private static boolean isFullReadBody(String body) {
        return body != null && body.contains("的内容（行号 | 正文）");
    }

    /**
     * @param body 第一次送给模型的读文件全文
     * @return 后续重复读取时的短说明；点名文件，但不重复全文
     */
    private static String unchangedReadNote(String body) {
        String file = fileLabel(body);
        return "文件 " + file + " 的当前全文已在上文给出，文件此后没有改过。"
                + "本次读取步骤已执行，不再重复附上同一份全文。请直接使用上文中的当前全文。";
    }

    /**
     * @param toolName 工具名
     * @return 一句话调用里替换旧工具全文的短说明
     */
    private static String strippedToolNote(String toolName) {
        String name = toolName == null || toolName.isBlank() ? "工具" : toolName.trim();
        return "（" + name + " 的完整结果已在此前步骤使用，本次只需给出结论，不再重复附上全文。）";
    }

    /** @return 一句话调用里替换上一稿全文的短说明 */
    private static String strippedDraftNote() {
        return "（上一稿全文已在此前步骤写出，本次只需给出一句话结论，不再重复附上全文。）";
    }

    /**
     * 从读文件回执里取出展示用文件名。
     *
     * @param body 读文件全文
     * @return 文件名；解析不到时给占位
     */
    private static String fileLabel(String body) {
        if (body == null) {
            return "产物";
        }
        int start = body.indexOf("文件 ");
        int end = body.indexOf(" 的内容");
        if (start >= 0 && end > start + 3) {
            return body.substring(start + 3, end).trim();
        }
        return "产物";
    }

    /**
     * @param messages 出站消息
     * @return 最后一条非系统消息；没有时 null
     */
    private static Msg lastNonSystem(List<Msg> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg != null && msg.getRole() != MsgRole.SYSTEM) {
                return msg;
            }
        }
        return null;
    }

    /**
     * 助手消息是否还在调业务工具。内部结论工具不算「还要看全文」。
     *
     * @param assistant 助手消息
     * @return true 表示仍在执行业务步骤
     */
    private static boolean hasBusinessToolUse(Msg assistant) {
        if (assistant == null || assistant.getContent() == null) {
            return false;
        }
        for (ContentBlock block : assistant.getContent()) {
            if (block instanceof ToolUseBlock use) {
                String name = use.getName();
                if (name != null && !name.isBlank() && !InternalToolNames.isQuiet(name.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * @param assistant 助手消息
     * @return 拼接后的正文；没有时为空串
     */
    private static String assistantText(Msg assistant) {
        if (assistant == null || assistant.getContent() == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : assistant.getContent()) {
            if (block instanceof TextBlock textBlock && textBlock.getText() != null) {
                text.append(textBlock.getText());
            }
        }
        return text.toString().trim();
    }

    /**
     * @param result 工具结果块
     * @return 拼起来的文本；没有时为空串
     */
    private static String resultText(ToolResultBlock result) {
        if (result == null || result.getOutput() == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : result.getOutput()) {
            if (block instanceof TextBlock textBlock && textBlock.getText() != null) {
                text.append(textBlock.getText());
            }
        }
        return text.toString();
    }

    /**
     * 只改正文，保留调用 id / 工具名，时间线仍能对上原来那一次工具步骤。
     *
     * @param result 原结果
     * @param text   送给模型的短说明
     * @return 新结果块
     */
    private static ToolResultBlock replaceResultText(ToolResultBlock result, String text) {
        return new ToolResultBlock(result.getId(), result.getName(),
                List.of(TextBlock.builder().text(text).build()), result.getMetadata(), result.getState());
    }
}
