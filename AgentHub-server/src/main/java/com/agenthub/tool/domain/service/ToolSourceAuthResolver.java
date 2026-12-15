package com.agenthub.tool.domain.service;

import com.agenthub.spi.crypto.SecretContexts;
import com.agenthub.spi.crypto.SecretStore;

/**
 * 工具源鉴权头的解密入口。所属域：tool 的 domain。
 * <p>
 * 与模型凭证解密同一边界：只按源 id 绑定附加认证数据，不查库、不判断启停、不改写异常文案。
 * 鉴权头可以不配。密文空白表示没有头，返回 null，不调用解密。
 * 有密文时异常原样抛出，由同步、工作流节点、运行时装配各自包装。
 * 禁止在日志里打印明文或密文。
 */
public final class ToolSourceAuthResolver {

    private ToolSourceAuthResolver() {
    }

    /**
     * @param store      加解密实现
     * @param cipherText 库中密文，可空
     * @param sourceId   工具源 id，必须与加密时相同
     * @return 明文鉴权头；未配置时 null。只用于当次出站
     * @throws IllegalArgumentException 密文损坏、附加认证数据不匹配或主密钥都对不上
     */
    public static String decryptHeader(SecretStore store, String cipherText, Long sourceId) {
        if (cipherText == null || cipherText.isBlank()) {
            return null;
        }
        return store.decrypt(cipherText, SecretContexts.toolSource(sourceId));
    }
}
