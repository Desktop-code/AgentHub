package com.agenthub.spi.crypto;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重加密循环：空白与已是当前格式的行跳过，单行失败继续，列举失败不向外抛。
 */
class SecretReencryptorTest {

    @Test
    void skipsBlankAndCurrentThenContinuesAfterFailure() {
        SecretStore store = mock(SecretStore.class);
        when(store.needsUpgrade("new")).thenReturn(false);
        when(store.needsUpgrade("old")).thenReturn(true);
        when(store.currentKeyId()).thenReturn("k1");
        List<Long> upgraded = new ArrayList<>();
        List<Row> rows = List.of(
                new Row(1L, "  "),
                new Row(2L, "new"),
                new Row(3L, "old"),
                new Row(4L, "old"));

        SecretReencryptor.run(store, () -> rows, SecretReencryptor.MAX_ROWS,
                Row::id, Row::cipher, row -> {
                    if (row.id == 3L) {
                        throw new IllegalStateException("plain-secret");
                    }
                    upgraded.add(row.id);
                }, "凭证", "credentialId");

        assertEquals(List.of(4L), upgraded);
        verify(store, never()).needsUpgrade("  ");
    }

    @Test
    void capIgnoresRowsThatDoNotNeedUpgrade() {
        SecretStore store = mock(SecretStore.class);
        when(store.needsUpgrade("old")).thenReturn(true);
        when(store.currentKeyId()).thenReturn("k1");
        AtomicInteger calls = new AtomicInteger();
        List<Row> rows = List.of(new Row(1L, null), new Row(2L, "old"), new Row(3L, "old"));

        SecretReencryptor.run(store, () -> rows, 1, Row::id, Row::cipher,
                row -> calls.incrementAndGet(), "工具源", "sourceId");

        assertEquals(1, calls.get());
    }

    @Test
    void listingFailureDoesNotEscape() {
        SecretStore store = mock(SecretStore.class);
        assertDoesNotThrow(() -> SecretReencryptor.run(store,
                () -> {
                    throw new IllegalStateException("db");
                },
                SecretReencryptor.MAX_ROWS, row -> 1L, row -> "x", row -> {
                }, "工具源", "sourceId"));
    }

    private record Row(Long id, String cipher) {
    }
}
