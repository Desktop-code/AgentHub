package com.agenthub.spi.crypto;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 启动时把旧密文重加密到当前主密钥。所属域：spi.crypto，与 {@link SecretStore} 同一能力。
 * <p>
 * 本类不认识模型凭证或工具源。调用方列出本域的行，并给出取密文、升级动作和日志名称。
 * 附加认证数据由升级动作自己绑定，不在这里拼。
 * <p>
 * 单次最多处理 {@link #MAX_ROWS} 行；密文空白或 {@link SecretStore#needsUpgrade(String)} 为 false 的行跳过，
 * 且不计入上限。单行失败只记 id 和异常类型，继续下一行。列举或外层失败只记异常类型，不向外抛，避免挡住启动。
 * 日志不带明文和密文。
 */
public final class SecretReencryptor {

    private static final Logger log = LoggerFactory.getLogger(SecretReencryptor.class);

    /** 单次启动最多处理的行数。未进入升级的行不占这个名额，剩下的下次启动继续。 */
    public static final int MAX_ROWS = 500;

    private SecretReencryptor() {
    }

    /**
     * @param store    判断是否需要升级；解密与回写在 {@code upgrade} 里完成
     * @param rows     本域待扫描的行；在失败边界内调用，数据库不可用时不挡住启动
     * @param maxRows  单次上限，调用方传 {@link #MAX_ROWS}
     * @param idOf     失败日志里的行 id，不包含密文
     * @param cipherOf 当前密文
     * @param upgrade  解密、用当前主密钥加密并回写；抛出的运行时异常只影响这一行
     * @param label    日志里的业务名，用来区分凭证和工具源
     * @param idField  失败日志里的 id 字段名，保持各域原来的键
     */
    public static <T> void run(SecretStore store,
                               Supplier<? extends Iterable<T>> rows,
                               int maxRows,
                               Function<T, Long> idOf,
                               Function<T, String> cipherOf,
                               Consumer<T> upgrade,
                               String label,
                               String idField) {
        try {
            int rewritten = 0;
            int failed = 0;
            int handled = 0;
            for (T row : rows.get()) {
                if (handled >= maxRows) {
                    log.warn("{}密文升级达到单次上限 {}，剩余行下次启动继续", label, maxRows);
                    break;
                }
                String cipher = cipherOf.apply(row);
                // 空白表示这行没有密钥；已是当前格式的不重写。两种都不占单次名额
                if (cipher == null || cipher.isBlank() || !store.needsUpgrade(cipher)) {
                    continue;
                }
                handled++;
                try {
                    upgrade.accept(row);
                    rewritten++;
                } catch (RuntimeException ex) {
                    failed++;
                    log.warn("{}密文升级失败 {}={} type={}", label, idField, idOf.apply(row),
                            ex.getClass().getSimpleName());
                }
            }
            if (rewritten > 0 || failed > 0) {
                log.info("{}密文升级完成 keyId={} rewritten={} failed={}",
                        label, store.currentKeyId(), rewritten, failed);
            }
        } catch (RuntimeException ex) {
            log.warn("{}密文升级跳过 type={}", label, ex.getClass().getSimpleName());
        }
    }
}
