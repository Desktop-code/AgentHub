package com.agenthub.rag.application;

import com.agenthub.common.EnableFlag;

/**
 * 绑定启停取值。所属域：rag。
 * <p>
 * 0 和 1 的拒绝在 {@link EnableFlag}。这里只保留本域原来的文案，不依赖 agent。
 */
final class RagBindChecks {

    /** 1 启用，与全站 status 语义一致 */
    private static final int ENABLED = 1;

    private RagBindChecks() {
    }

    /**
     * 新建时未传状态按启用。
     *
     * @param raw 请求里的状态，可空
     * @return 1 或 0
     * @throws BizException 非法值
     */
    static int initialStatus(Integer raw) {
        return EnableFlag.initial(raw, "状态只能是 1 启用或 0 停用");
    }

    /**
     * 状态只接受 1 / 0。
     *
     * @param raw 目标状态
     * @return 1 或 0
     * @throws BizException 非法值
     */
    static int exactStatus(Integer raw) {
        return EnableFlag.exact(raw, "状态只能是 1 启用或 0 停用");
    }

    /**
     * @param status 库里的状态
     * @return true 表示启用
     */
    static boolean isEnabled(Integer status) {
        return status != null && status == ENABLED;
    }
}
