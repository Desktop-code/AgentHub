package com.agenthub.common;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;

/**
 * 启停只接受 0 和 1。所属域：common。
 * <p>
 * 不依赖 admin 的状态枚举：比较的就是这两个整数。拒绝文案由调用方传入，
 * 各域原来的句子保持原样，不收成同一句。
 * 非启用值直接收成 0、不拒绝的接口不要走这里。
 */
public final class EnableFlag {

    /** 启用 */
    public static final int ENABLED = 1;
    /** 停用 */
    public static final int DISABLED = 0;

    private EnableFlag() {
    }

    /**
     * 未传按启用。已传的值必须是 0 或 1。
     *
     * @param raw            请求里的状态，可空
     * @param invalidMessage 不是 0 或 1 时使用的原句
     * @return 1 或 0
     * @throws BizException 不是 0 或 1
     */
    public static int initial(Integer raw, String invalidMessage) {
        if (raw == null) {
            return ENABLED;
        }
        return exact(raw, invalidMessage);
    }

    /**
     * 未传也拒绝。只接受 0 和 1。
     *
     * @param raw            目标状态
     * @param invalidMessage 调用方原来的拒绝文案
     * @return 1 或 0
     * @throws BizException null 或不是 0/1
     */
    public static int exact(Integer raw, String invalidMessage) {
        if (raw == null || (raw != ENABLED && raw != DISABLED)) {
            throw new BizException(ErrorCode.BAD_REQUEST, invalidMessage);
        }
        return raw;
    }
}
