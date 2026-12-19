package com.agenthub.workflow.domain.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.regex.Pattern;

/**
 * JSONLogic {@code wordIn} 的整词包含判断。所属域：workflow 的 domain。
 *
 * <p>给「是否已选语言」这类条件用：问句里真正把某个词当作独立用语写出来才算命中。
 * 文件名、路径、扩展名里即使夹着同样的字母，也不算命中。
 *
 * <p>不改共用 {@code in}：{@code in} 仍按子串包含判断，检查结论等条件继续认原文片段。
 *
 * <p>纯函数、无状态、线程安全。不读库、不出站。
 */
public final class JsonLogicWordMatch {

    /**
     * 网址、盘符路径、以斜杠开头的路径，以及「名字.扩展名」文件名。
     * 先整段换成空格，再做整词查找，避免把扩展名当成指定用语。
     * 路径必须出现在开头、空白或汉字之后，避免把 {@code HTML/CSS/JavaScript} 里的 {@code /CSS/...} 当成路径。
     */
    private static final Pattern FILE_OR_PATH = Pattern.compile(
            "(?i)(?:^|(?<=\\s)|(?<=[\\u4e00-\\u9fff]))(?:"
                    + "https?://\\S+"
                    + "|[a-z]:[\\\\/][^\\s]+"
                    + "|/[^\\s]+"
                    + "|[\\w-]+(?:\\.[\\w-]+)*\\.[A-Za-z][A-Za-z0-9]{0,9}"
                    + ")");

    private JsonLogicWordMatch() {
    }

    /**
     * 判断 needle 是否作为整词出现在 haystack 中。
     *
     * <p>数组仍按成员相等判断，与 {@code in} 的数组口径一致。
     * 文本先去掉文件名和路径，再要求左右不是字母、数字、下划线，也不是点号。
     *
     * @param needle   要找的词；空词按未命中
     * @param haystack 文本或数组；空值按未命中
     * @return 命中为 true
     */
    public static boolean contains(JsonNode needle, JsonNode haystack) {
        if (haystack == null || haystack.isNull() || haystack.isMissingNode()) {
            return false;
        }
        if (haystack.isArray()) {
            for (JsonNode item : haystack) {
                if (equalsLoose(needle, item)) {
                    return true;
                }
            }
            return false;
        }
        if (!haystack.isTextual()) {
            return false;
        }
        String word = textOrEmpty(needle);
        if (word.isEmpty()) {
            return false;
        }
        // 文件名和路径先拿掉，剩下的正文才参与整词判断
        String text = FILE_OR_PATH.matcher(haystack.asText()).replaceAll(" ");
        return containsWholeWord(text, word);
    }

    /**
     * 在已去掉文件名的正文里查找整词。
     *
     * @param text 正文
     * @param word 要找的词
     * @return 至少一处左右都是边界时为 true
     */
    private static boolean containsWholeWord(String text, String word) {
        int from = 0;
        while (from <= text.length() - word.length()) {
            int index = text.indexOf(word, from);
            if (index < 0) {
                return false;
            }
            if (bounded(text, index, word.length())) {
                return true;
            }
            from = index + 1;
        }
        return false;
    }

    /**
     * 命中位置左右必须是边界：中文、空白、标点、斜杠可以；字母数字、下划线和点号不行。
     * 斜杠要放行，因为「HTML/CSS/JavaScript」这种写法里斜杠是用语分隔，文件名已在前面整段拿掉。
     *
     * @param text   正文
     * @param index  命中起点
     * @param length 词长
     * @return 左右都是边界时为 true
     */
    private static boolean bounded(String text, int index, int length) {
        if (index > 0 && !boundary(text.charAt(index - 1))) {
            return false;
        }
        int end = index + length;
        return end >= text.length() || boundary(text.charAt(end));
    }

    /**
     * 非整词内部字符才算边界。点号视为扩展名的一部分，所以 {@code .html} 里的 html 仍不算独立用语。
     *
     * @param ch 待判断字符
     * @return 可作为整词边界时为 true
     */
    private static boolean boundary(char ch) {
        if (ch == '.' || ch == '_') {
            return false;
        }
        return !isAsciiWordChar(ch);
    }

    /**
     * ASCII 标识符字符：语言名嵌在更长英文词里时不算独立指定。
     *
     * @param ch 待判断字符
     * @return 字母、数字时为 true
     */
    private static boolean isAsciiWordChar(char ch) {
        return (ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9');
    }

    /**
     * 数组元素的宽松相等：数字按数值比，其余按节点相等。
     *
     * @param left  左值
     * @param right 右值
     * @return 相等为 true
     */
    private static boolean equalsLoose(JsonNode left, JsonNode right) {
        if (left == null || left.isNull()) {
            return right == null || right.isNull();
        }
        if (left.isNumber() && right != null && right.isNumber()) {
            return left.decimalValue().compareTo(right.decimalValue()) == 0;
        }
        return left.equals(right);
    }

    /**
     * 节点转文本；空节点当空串。
     *
     * @param node JSON 节点
     * @return 文本
     */
    private static String textOrEmpty(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "";
        }
        return node.isTextual() ? node.asText() : node.asText("");
    }
}
