package com.agenthub.runtime.domain.service.sandbox;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工作区错误文案脱敏。所属域：runtime 的 domain。
 *
 * <p>工具回执、接口错误与服务日志只允许出现短文件名 / {@code /workspace/...} 虚拟路径；
 * 宿主机绝对路径、{@code .run} 下的真实运行目录都属于内部实现，不能让模型或前端看到。
 *
 * <p>为什么单独一份：门面、命令工具、上交与冲突裁决都会把底层异常拼进文案，
 * 如果各处各写一个 {@code replace}，迟早有一处漏掉 Windows 盘符或反斜杠形式。
 *
 * <p>线程安全：纯函数。
 */
public final class WorkspaceErrorTexts {

    /** 虚拟前缀原样保留，它不是主机路径 */
    private static final String VIRTUAL_PREFIX = "/workspace/";

    /** Windows 盘符路径：D:\a\b、C:/a/b */
    private static final Pattern WINDOWS_PATH =
            Pattern.compile("[A-Za-z]:[\\\\/][^\\s，。；;：:、）)\\]】\"'<>|]*");

    /** Unix 绝对路径：/tmp/a/b；前面不能再是单词字符，避免把 a/b 这类相对路径误伤 */
    private static final Pattern UNIX_PATH =
            Pattern.compile("(?<![A-Za-z0-9_.-])/(?:[^\\s，。；;：:、）)\\]】\"'<>|/]+/)*"
                    + "[^\\s，。；;：:、）)\\]】\"'<>|/]*");

    /** {@code .run} 连续片段：连同前后路径段一起隐藏，避免暴露运行临时目录实路径 */
    private static final Pattern RUN_DIR =
            Pattern.compile("[^\\s，。；;：:、）)\\]】\"'<>|]*\\.run[^\\s，。；;：:、）)\\]】\"'<>|]*");

    private static final String HIDDEN = "<主机路径已隐藏>";

    private WorkspaceErrorTexts() {
    }

    /**
     * 去掉消息里的主机绝对路径与运行临时目录实路径，保留可行动的中文说明。
     *
     * @param message 原始消息，可空
     * @return 脱敏后的消息；空入参返回空串
     */
    public static String scrub(String message) {
        if (message == null || message.isBlank()) {
            return "";
        }
        String text = WINDOWS_PATH.matcher(message).replaceAll(HIDDEN);
        text = RUN_DIR.matcher(text).replaceAll("<运行临时目录>");
        text = scrubUnix(text);
        return text;
    }

    /**
     * 只处理 Unix 绝对路径，并放行 {@code /workspace/} 虚拟前缀。
     *
     * <p>用逐段替换而不是一次性正则替换，是为了不把包含 {@code /workspace/} 的合法回执一起抹掉。
     */
    private static String scrubUnix(String text) {
        Matcher matcher = UNIX_PATH.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        int last = 0;
        while (matcher.find()) {
            String hit = matcher.group();
            out.append(text, last, matcher.start());
            if (hit.startsWith(VIRTUAL_PREFIX)) {
                out.append(hit);
            } else {
                out.append(HIDDEN);
            }
            last = matcher.end();
        }
        out.append(text, last, text.length());
        return out.toString();
    }
}
