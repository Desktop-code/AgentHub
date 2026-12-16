package com.agenthub.runtime.application.workspace;

/**
 * 冲突候选来源的成员显示名解析口。所属域：runtime 的 application。
 *
 * <p>清单里只落 {@code source_run_code}（方案 / Agent 主键）与 {@code source_member}
 * （方案内路由键，例如 {@code wa_xs_jt}）。这两个都是内部编码，不能直接给用户看。
 * 本口按运行类型把内部键翻译成成员展示名（例如「家庭类文案写手」）；取不到时返回
 * {@code null}，由上层退回不含编码的中性来源文案。
 *
 * <p>实现方应为只读查询、无副作用；调用方在冲突列表与「各自更名」两处复用同一份结果，
 * 保证选项文案与实际落盘文件名使用同一个显示名。
 */
@FunctionalInterface
public interface WorkspaceMemberNames {

    /**
     * 不连数据库的兼容实现：一律取不到显示名。
     */
    WorkspaceMemberNames NONE = (runKind, runCode, memberKey) -> null;

    /**
     * 解析成员显示名。
     *
     * @param runKind   清单里的运行类型：{@code PLAN} / {@code AGENT} / {@code WORKFLOW} 等
     * @param runCode   运行编码：方案主键或 Agent 主键
     * @param memberKey 方案内路由键；单 Agent 运行为空
     * @return 可展示的成员名；解析不到时返回 {@code null}
     */
    String displayName(String runKind, String runCode, String memberKey);
}
