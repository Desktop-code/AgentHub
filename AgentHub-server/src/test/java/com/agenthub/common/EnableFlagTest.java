package com.agenthub.common;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 启停只接受 0 和 1。缺省与拒绝文案由调用方决定，这里只锁住两个入口。
 */
class EnableFlagTest {

    @Test
    void missingBecomesEnabledAndIllegalKeepsCallerMessage() {
        assertEquals(1, EnableFlag.initial(null, "状态只能是 1 正常或 0 停用"));
        assertEquals(0, EnableFlag.initial(0, "状态只能是 1 正常或 0 停用"));
        BizException illegal = assertThrows(BizException.class,
                () -> EnableFlag.initial(2, "状态只能是 1 启用或 0 停用"));
        assertEquals(ErrorCode.BAD_REQUEST, illegal.getErrorCode());
        assertEquals("状态只能是 1 启用或 0 停用", illegal.getMessage());
    }

    @Test
    void exactRejectsMissing() {
        assertEquals(1, EnableFlag.exact(1, "状态只能是 0 或 1"));
        BizException missing = assertThrows(BizException.class,
                () -> EnableFlag.exact(null, "用例启用状态只能是 1 或 0"));
        assertEquals("用例启用状态只能是 1 或 0", missing.getMessage());
        BizException illegal = assertThrows(BizException.class,
                () -> EnableFlag.exact(3, "启用状态只能是 1 或 0"));
        assertEquals("启用状态只能是 1 或 0", illegal.getMessage());
    }
}
