package com.agenthub.model.domain.service;

import com.agenthub.model.domain.model.ModelInstance;
import com.agenthub.model.domain.model.ModelProtocol;
import com.agenthub.model.domain.model.ModelProvider;
import com.agenthub.model.domain.repository.ModelCredentialRepository;
import com.agenthub.model.domain.repository.ModelInstanceRepository;
import com.agenthub.model.domain.repository.ModelProviderRepository;
import com.agenthub.spi.crypto.SecretStore;
import org.springframework.stereotype.Component;

/**
 * 嵌入与重排共用的非对话出站材料。所属域：model 的 domain，与 {@link ModelCredentialResolver} 相邻。
 *
 * <p>一次准备查未删除实例、供应商、协议和明文 Key。用途矩阵仍由调用方用
 * {@code ModelOutboundFactory} 判断。本类只提供事实，不抛嵌入或重排的中文句子，
 * 也不看启停：这两处现在不因停用而拒绝。
 *
 * <p>明文 Key 在调用方读到 {@link Material#plaintextKey()} 时才解密，避免协议或用途
 * 已经失败时提前碰密钥。解密附加认证数据用实例上的 {@code providerId}，不用凭证上的。
 * 运行、语音、评测打分的启停和基址规则不同，不走这里。
 */
@Component
public class NonChatOutboundMaterials {

    private final ModelInstanceRepository instances;
    private final ModelProviderRepository providers;
    private final ModelCredentialRepository credentials;
    private final SecretStore secretStore;

    /**
     * @param instances   未删除实例
     * @param providers   供应商（地址与协议）
     * @param credentials 凭证密文
     * @param secretStore 解密
     */
    public NonChatOutboundMaterials(ModelInstanceRepository instances, ModelProviderRepository providers,
                                    ModelCredentialRepository credentials, SecretStore secretStore) {
        this.instances = instances;
        this.providers = providers;
        this.credentials = credentials;
        this.secretStore = secretStore;
    }

    /**
     * 按实例 id 装出站材料。id 为空或实例已删除时仍返回材料，由调用方决定句子。
     *
     * @param instanceId 模型实例 id，可空
     * @return 事实对象；不含业务异常文案
     */
    public Material load(Long instanceId) {
        if (instanceId == null) {
            return new Material(null, null, null, null, false, false, credentials, secretStore);
        }
        ModelInstance instance = instances.findById(instanceId).orElse(null);
        if (instance == null) {
            return new Material(null, null, null, null, false, false, credentials, secretStore);
        }
        ModelProvider provider = providers.findById(instance.getProviderId()).orElse(null);
        if (provider == null) {
            return new Material(instance, null, null, null, false, false, credentials, secretStore);
        }
        String protocolText = provider.getProtocol();
        if (protocolText == null || protocolText.isBlank()) {
            return new Material(instance, provider, null, protocolText, true, false, credentials, secretStore);
        }
        try {
            ModelProtocol protocol = ModelProtocols.parse(protocolText);
            return new Material(instance, provider, protocol, protocolText, false, false, credentials, secretStore);
        } catch (IllegalArgumentException ex) {
            return new Material(instance, provider, null, protocolText, false, true, credentials, secretStore);
        }
    }

    /**
     * 一次出站要用的实例、供应商和协议。明文 Key 单独延迟到 {@link #plaintextKey()}。
     */
    public static final class Material {

        private final ModelInstance instance;
        private final ModelProvider provider;
        private final ModelProtocol protocol;
        private final String protocolText;
        private final boolean protocolBlank;
        private final boolean protocolIllegal;
        private final ModelCredentialRepository credentials;
        private final SecretStore secretStore;
        private boolean keyResolved;
        private KeyFacts keyFacts;

        private Material(ModelInstance instance, ModelProvider provider, ModelProtocol protocol,
                         String protocolText, boolean protocolBlank, boolean protocolIllegal,
                         ModelCredentialRepository credentials, SecretStore secretStore) {
            this.instance = instance;
            this.provider = provider;
            this.protocol = protocol;
            this.protocolText = protocolText;
            this.protocolBlank = protocolBlank;
            this.protocolIllegal = protocolIllegal;
            this.credentials = credentials;
            this.secretStore = secretStore;
        }

        /**
         * @return 未删除实例；id 为空或已删除时为 null
         */
        public ModelInstance instance() {
            return instance;
        }

        /**
         * @return 供应商；实例不存在或供应商不存在时为 null
         */
        public ModelProvider provider() {
            return provider;
        }

        /**
         * @return 已解析协议；空白或非法时为 null
         */
        public ModelProtocol protocol() {
            return protocol;
        }

        /**
         * @return 供应商上的协议原文，供调用方拼「协议非法」句子；没有供应商时为 null
         */
        public String protocolText() {
            return protocolText;
        }

        /**
         * @return 协议原文为 null 或空白
         */
        public boolean protocolBlank() {
            return protocolBlank;
        }

        /**
         * @return 协议原文非空白但 {@link ModelProtocols} 无法解析
         */
        public boolean protocolIllegal() {
            return protocolIllegal;
        }

        /**
         * 供应商地址是否为空。供应商本身不存在时返回 false，让调用方先报「供应商不存在」。
         *
         * @return true 表示有供应商但 baseUrl 为空白
         */
        public boolean missingBaseUrl() {
            if (provider == null) {
                return false;
            }
            String baseUrl = provider.getBaseUrl();
            return baseUrl == null || baseUrl.isBlank();
        }

        /**
         * 解密这一条实例的 Key。同一材料只解一次。
         *
         * @return 明文或缺失原因；不包含中文业务句子
         */
        public KeyFacts plaintextKey() {
            if (!keyResolved) {
                keyFacts = resolveKey();
                keyResolved = true;
            }
            return keyFacts;
        }

        /**
         * 凭证缺失、密文空白、解密失败分开标记，调用方各自包句子。
         * 附加认证数据绑定实例的供应商 id，与加密时一致。
         */
        private KeyFacts resolveKey() {
            if (instance == null) {
                return new KeyFacts(null, true, false, false);
            }
            var credential = credentials.findById(instance.getCredentialId()).orElse(null);
            if (credential == null) {
                return new KeyFacts(null, true, false, false);
            }
            String cipher = credential.getApiKeyCipher();
            if (cipher == null || cipher.isBlank()) {
                return new KeyFacts(null, false, true, false);
            }
            try {
                String apiKey = ModelCredentialResolver.decryptKey(secretStore, cipher, instance.getProviderId());
                return new KeyFacts(apiKey, false, false, false);
            } catch (RuntimeException ex) {
                return new KeyFacts(null, false, false, true);
            }
        }
    }

    /**
     * 明文 Key 或缺失原因。{@code toString} 不带明文，避免被日志框架打出来。
     *
     * @param apiKey            明文；缺失时为 null。只用于当次出站
     * @param credentialMissing 凭证行不存在
     * @param cipherBlank       密文为空
     * @param decryptFailed     解密抛错
     */
    public record KeyFacts(String apiKey, boolean credentialMissing, boolean cipherBlank, boolean decryptFailed) {

        @Override
        public String toString() {
            return "KeyFacts{present=" + (apiKey != null && !apiKey.isBlank())
                    + ", credentialMissing=" + credentialMissing
                    + ", cipherBlank=" + cipherBlank
                    + ", decryptFailed=" + decryptFailed + "}";
        }
    }
}
