package com.agenthub.runtime.infra.agentscope;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 工作区读取工具面向模型的单次窗口。所属域：runtime 的 infra。
 * <p>
 * 对应配置 {@code agenthub.runtime.workspace-read}。窗口只约束「一次工具回执给模型多少正文」，
 * 不取消超限文件的 {@code start_line} 分段续读；两个阈值同时生效，先到先截断。
 * <p>
 * 默认值按「普通源码一次读完」设定：20~30KB、数百行的文件（例如游戏实现里的
 * {@code gomoku.html}）一次读取即返回全文，避免模型为同一文件反复续读把工具 / 轮次预算耗光。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "agenthub.runtime.workspace-read")
public class WorkspaceReadProperties {

    /** 单次读取默认字符窗口：32,768，覆盖 20~30KB 的普通源码 */
    public static final int DEFAULT_MAX_CHARS = 32_768;

    /** 单次读取默认行数窗口：2,000 行 */
    public static final int DEFAULT_MAX_LINES = 2_000;

    /** 单次读取面向模型返回的最大字符数（只计文件正文，行号前缀不占窗口） */
    private int maxChars = DEFAULT_MAX_CHARS;

    /** 单次读取面向模型返回的最大行数 */
    private int maxLines = DEFAULT_MAX_LINES;

    /**
     * 生效的字符窗口：配置缺失 / 非正数时回落默认，避免把窗口误配成 0 后读不出内容。
     *
     * @return 至少 1 的字符上限
     */
    public int effectiveMaxChars() {
        return maxChars > 0 ? maxChars : DEFAULT_MAX_CHARS;
    }

    /**
     * 生效的行数窗口：配置缺失 / 非正数时回落默认。
     *
     * @return 至少 1 的行数上限
     */
    public int effectiveMaxLines() {
        return maxLines > 0 ? maxLines : DEFAULT_MAX_LINES;
    }
}
