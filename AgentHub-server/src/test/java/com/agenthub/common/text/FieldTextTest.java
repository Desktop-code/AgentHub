package com.agenthub.common.text;

import com.agenthub.common.error.BizException;
import com.agenthub.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 必填与可选文本：空白、去首尾空白、按 Java char 计长度。
 */
class FieldTextTest {

    @Test
    void requiredRejectsBlankAndTrims() {
        assertEquals("名称", FieldText.requiredText(" 名称 ", 8, "名称"));
        BizException blank = assertThrows(BizException.class, () -> FieldText.requiredText("  ", 8, "名称"));
        assertEquals(ErrorCode.BAD_REQUEST, blank.getErrorCode());
        assertEquals("名称不能为空", blank.getMessage());
    }

    @Test
    void lengthCountsJavaChars() {
        BizException tooLong = assertThrows(BizException.class, () -> FieldText.requiredText("abcd", 3, "名称"));
        assertEquals("名称最长 3", tooLong.getMessage());
        // 一个表情是两个 UTF-16 码元，按 char 计不能当成 1
        String emoji = "\uD83D\uDE00";
        assertEquals(emoji, FieldText.requiredText(emoji, 2, "名称"));
        assertThrows(BizException.class, () -> FieldText.requiredText(emoji, 1, "名称"));
    }

    @Test
    void optionalBlankBecomesNull() {
        assertNull(FieldText.optionalText(null, 3, "描述"));
        assertNull(FieldText.optionalText(" \n ", 3, "描述"));
        assertEquals("ab", FieldText.optionalText(" ab ", 3, "描述"));
        BizException tooLong = assertThrows(BizException.class, () -> FieldText.optionalText("abcd", 3, "描述"));
        assertEquals("描述最长 3", tooLong.getMessage());
    }
}
