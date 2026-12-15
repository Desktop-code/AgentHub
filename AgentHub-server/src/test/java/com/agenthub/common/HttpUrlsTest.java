package com.agenthub.common;

import com.agenthub.common.error.BizException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * http/https 基址：超长在解析前拒绝，解析失败与协议不对用不同文案。
 */
class HttpUrlsTest {

    @Test
    void rejectsBlankAndTrims() {
        BizException blank = assertThrows(BizException.class, () -> HttpUrls.httpUrl("  ", 512, "baseUrl"));
        assertEquals("baseUrl 不能为空", blank.getMessage());
        assertEquals("https://example.com/v1", HttpUrls.httpUrl(" https://example.com/v1 ", 512, "baseUrl"));
    }

    @Test
    void rejectsTooLongBeforeParsing() {
        String tooLong = "https://example.com/" + "a".repeat(500);
        BizException ex = assertThrows(BizException.class, () -> HttpUrls.httpUrl(tooLong, 512, "baseUrl"));
        assertEquals("baseUrl 最长 512", ex.getMessage());
    }

    @Test
    void rejectsUnparseableAndNonHttp() {
        BizException broken = assertThrows(BizException.class, () -> HttpUrls.httpUrl("http://[", 512, "baseUrl"));
        assertEquals("baseUrl 不合法", broken.getMessage());
        BizException ftp = assertThrows(BizException.class, () -> HttpUrls.httpUrl("ftp://example.com", 512, "baseUrl"));
        assertEquals("baseUrl 必须以 http 或 https 开头", ftp.getMessage());
        BizException noHost = assertThrows(BizException.class, () -> HttpUrls.httpUrl("http:///no-host", 512, "baseUrl"));
        assertEquals("baseUrl 必须以 http 或 https 开头", noHost.getMessage());
    }
}
