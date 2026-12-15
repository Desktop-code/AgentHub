package com.agenthub.model.domain.service;

import com.agenthub.model.domain.model.ModelCredential;
import com.agenthub.model.domain.model.ModelInstance;
import com.agenthub.model.domain.model.ModelProtocol;
import com.agenthub.model.domain.model.ModelProvider;
import com.agenthub.model.domain.repository.ModelCredentialRepository;
import com.agenthub.model.domain.repository.ModelInstanceRepository;
import com.agenthub.model.domain.repository.ModelProviderRepository;
import com.agenthub.spi.crypto.SecretContexts;
import com.agenthub.spi.crypto.SecretStore;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 嵌入与重排出站材料。停用不能拒绝，解密必须绑实例上的供应商 id。
 */
class NonChatOutboundMaterialsTest {

    /**
     * 实例已停用仍给出协议和明文。附加认证数据用实例的 providerId，不用凭证上的。
     */
    @Test
    void disabledInstanceStillDecryptsWithInstanceProvider() {
        ModelInstanceRepository instances = mock(ModelInstanceRepository.class);
        ModelProviderRepository providers = mock(ModelProviderRepository.class);
        ModelCredentialRepository credentials = mock(ModelCredentialRepository.class);
        SecretStore store = mock(SecretStore.class);
        ModelInstance instance = new ModelInstance();
        instance.setId(9L);
        instance.setProviderId(7L);
        instance.setCredentialId(3L);
        instance.setStatus(0);
        when(instances.findById(9L)).thenReturn(Optional.of(instance));
        ModelProvider provider = new ModelProvider();
        provider.setId(7L);
        provider.setProtocol("openai_compat");
        provider.setBaseUrl("http://127.0.0.1/v1");
        when(providers.findById(7L)).thenReturn(Optional.of(provider));
        ModelCredential credential = new ModelCredential();
        credential.setId(3L);
        credential.setProviderId(99L);
        credential.setApiKeyCipher("cipher");
        credential.setStatus(0);
        when(credentials.findById(3L)).thenReturn(Optional.of(credential));
        when(store.decrypt("cipher", SecretContexts.modelCredential(7L))).thenReturn("sk-plain");

        NonChatOutboundMaterials.Material material = new NonChatOutboundMaterials(
                instances, providers, credentials, store).load(9L);
        verify(store, never()).decrypt(anyString(), anyString());
        NonChatOutboundMaterials.KeyFacts key = material.plaintextKey();

        assertEquals(ModelProtocol.OPENAI_COMPAT, material.protocol());
        assertEquals("sk-plain", key.apiKey());
        assertFalse(key.toString().contains("sk-plain"));
        verify(store).decrypt("cipher", "model_credential:7");
    }

    /**
     * 空白协议和非法协议分开标记，句子留给调用方。
     */
    @Test
    void blankProtocolIsNotIllegal() {
        ModelInstanceRepository instances = mock(ModelInstanceRepository.class);
        ModelProviderRepository providers = mock(ModelProviderRepository.class);
        ModelInstance instance = new ModelInstance();
        instance.setId(1L);
        instance.setProviderId(2L);
        when(instances.findById(1L)).thenReturn(Optional.of(instance));
        ModelProvider blank = new ModelProvider();
        blank.setProtocol("  ");
        when(providers.findById(2L)).thenReturn(Optional.of(blank));
        NonChatOutboundMaterials materials = new NonChatOutboundMaterials(
                instances, providers, mock(ModelCredentialRepository.class), mock(SecretStore.class));

        NonChatOutboundMaterials.Material blankMaterial = materials.load(1L);
        assertTrue(blankMaterial.protocolBlank());
        assertFalse(blankMaterial.protocolIllegal());
        assertNull(blankMaterial.protocol());

        blank.setProtocol("NOT_A_PROTOCOL");
        NonChatOutboundMaterials.Material illegal = materials.load(1L);
        assertFalse(illegal.protocolBlank());
        assertTrue(illegal.protocolIllegal());
        assertEquals("NOT_A_PROTOCOL", illegal.protocolText());
    }
}
