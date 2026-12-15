package com.agenthub.tool.application;

import com.agenthub.spi.crypto.SecretContexts;
import com.agenthub.spi.crypto.SecretReencryptor;
import com.agenthub.spi.crypto.SecretStore;
import com.agenthub.tool.domain.model.ToolSource;
import com.agenthub.tool.domain.repository.ToolSourceRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 把工具源鉴权头的旧密文重加密到当前主密钥与 v2 格式。所属域：tool 的 application。
 * <p>与模型凭证的迁移任务同规则：启动后执行一次、幂等、单行失败不阻断。
 * 历史密钥通过 {@code agenthub.crypto.previous-keys} 提供，迁移完成后即可移除。
 * <p>只处理有鉴权头的源；日志只记 sourceId 与异常类型，不含明文与密文。
 */
@Component
public class ToolSourceReencryptRunner implements ApplicationRunner {

    private final ToolSourceRepository sources;
    private final SecretStore secretStore;

    /**
     * @param sources     工具源仓储
     * @param secretStore 加解密组件
     */
    public ToolSourceReencryptRunner(ToolSourceRepository sources, SecretStore secretStore) {
        this.sources = sources;
        this.secretStore = secretStore;
    }

    /**
     * 启动后执行迁移。异常一律吞掉并记日志，确保不挡进程启动。
     */
    @Override
    public void run(ApplicationArguments args) {
        SecretReencryptor.run(secretStore, sources::listAll, SecretReencryptor.MAX_ROWS,
                ToolSource::getId, ToolSource::getAuthHeaderCipher, this::upgrade,
                "工具源", "sourceId");
    }

    /**
     * 用工具源 id 作为附加认证数据，解密后再按当前主密钥写回。
     * 明文只留在这次调用栈上，不进日志。
     *
     * @param source 需要升级的工具源
     */
    private void upgrade(ToolSource source) {
        String context = SecretContexts.toolSource(source.getId());
        String plain = secretStore.decrypt(source.getAuthHeaderCipher(), context);
        sources.rewriteCipher(source.getId(),
                secretStore.encrypt(plain, context), secretStore.mask(plain));
    }
}
