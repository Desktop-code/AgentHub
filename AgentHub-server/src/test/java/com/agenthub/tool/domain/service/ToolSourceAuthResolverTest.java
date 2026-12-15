package com.agenthub.tool.domain.service;

import com.agenthub.spi.crypto.SecretContexts;
import com.agenthub.spi.crypto.SecretStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工具源鉴权头：空白不解密，有密文按源 id 解密，异常原样抛出。
 */
class ToolSourceAuthResolverTest {

    @Test
    void blankCipherSkipsDecrypt() {
        SecretStore store = mock(SecretStore.class);
        assertNull(ToolSourceAuthResolver.decryptHeader(store, null, 3L));
        assertNull(ToolSourceAuthResolver.decryptHeader(store, "  ", 3L));
        verify(store, never()).decrypt(any(), any());
    }

    @Test
    void decryptsWithSourceContextAndPropagatesFailure() {
        SecretStore store = mock(SecretStore.class);
        when(store.decrypt("cipher", SecretContexts.toolSource(7L))).thenReturn("Bearer secret");
        assertEquals("Bearer secret", ToolSourceAuthResolver.decryptHeader(store, "cipher", 7L));

        when(store.decrypt("cipher", SecretContexts.toolSource(7L)))
                .thenThrow(new IllegalArgumentException("bad"));
        assertThrows(IllegalArgumentException.class,
                () -> ToolSourceAuthResolver.decryptHeader(store, "cipher", 7L));
    }
}
