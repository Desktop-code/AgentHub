package com.agenthub.model.application;

import com.agenthub.model.domain.model.ModelCredential;
import com.agenthub.model.domain.repository.ModelCredentialRepository;
import com.agenthub.spi.crypto.SecretContexts;
import com.agenthub.spi.crypto.SecretReencryptor;
import com.agenthub.spi.crypto.SecretStore;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 把模型凭证的旧密文重加密到当前主密钥与 v2 格式。所属域：model 的 application。
 * <p>触发时机：进程启动后执行一次。它是「主密钥轮换 + 老格式升级」的落地手段：
 * 配好新的 {@code agenthub.crypto.secret-key}、把旧值放进 {@code agenthub.crypto.previous-keys}，
 * 启动后本任务用新主密钥重写全部凭证密文，之后即可移除历史密钥。
 * <p>幂等：只处理 {@link SecretStore#needsUpgrade(String)} 为 true 的行。
 * 单行失败不影响其他行，也不阻止启动；日志只记 id 与异常类型，不含明文与密文。
 */
@Component
public class CredentialReencryptRunner implements ApplicationRunner {

    private final ModelCredentialRepository credentials;
    private final SecretStore secretStore;

    /**
     * @param credentials 凭证仓储，按行读取密文再回写
     * @param secretStore 加解密组件，提供 needsUpgrade / decrypt / encrypt / mask
     */
    public CredentialReencryptRunner(ModelCredentialRepository credentials, SecretStore secretStore) {
        this.credentials = credentials;
        this.secretStore = secretStore;
    }

    /**
     * 启动后执行迁移。异常一律吞掉并记日志，确保不挡进程启动。
     */
    @Override
    public void run(ApplicationArguments args) {
        SecretReencryptor.run(secretStore, credentials::listAll, SecretReencryptor.MAX_ROWS,
                ModelCredential::getId, ModelCredential::getApiKeyCipher, this::upgrade,
                "凭证", "credentialId");
    }

    /**
     * 用供应商 id 作为附加认证数据，解密后再按当前主密钥写回。
     * 明文只留在这次调用栈上，不进日志。
     *
     * @param credential 需要升级的凭证行
     */
    private void upgrade(ModelCredential credential) {
        String context = SecretContexts.modelCredential(credential.getProviderId());
        String plain = secretStore.decrypt(credential.getApiKeyCipher(), context);
        credentials.rewriteCipher(credential.getId(),
                secretStore.encrypt(plain, context), secretStore.mask(plain));
    }
}
