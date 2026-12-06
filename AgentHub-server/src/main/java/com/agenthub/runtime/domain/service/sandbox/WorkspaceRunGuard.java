package com.agenthub.runtime.domain.service.sandbox;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行 / 线路沙箱的写入关闭标记。所属域：runtime 的 domain。
 *
 * <p>为什么单独一份：门面只拿得到编码后的 sessionId，失败 / 超时 / 中断的结论在
 * application 域；domain 放这张进程内标记表，application 负责关，infra 门面负责查，
 * 不让 infra 反向依赖 application。
 *
 * <p>只挡写。读、列目录、下载在运行结束后仍允许（文件可能已上交或留给用户排查）。
 */
public final class WorkspaceRunGuard {

    /** 已关闭的作用域链键；父级关闭时其内层运行一并视为关闭 */
    private static final Set<String> CLOSED = ConcurrentHashMap.newKeySet();

    private WorkspaceRunGuard() {
    }

    /**
     * 新运行开始：清掉同一外层运行下上次残留的关闭标记。
     *
     * @param rootChainKey 最外层作用域链键
     */
    public static void open(String rootChainKey) {
        if (rootChainKey == null || rootChainKey.isBlank()) {
            return;
        }
        CLOSED.removeIf(key -> key.equals(rootChainKey) || key.startsWith(rootChainKey + ","));
    }

    /**
     * 运行收尾：清掉本运行的所有关闭标记，避免下一轮误挡。
     *
     * @param rootChainKey 最外层作用域链键
     */
    public static void clear(String rootChainKey) {
        open(rootChainKey);
    }

    /**
     * 关闭某个作用域的写入。父级关闭会覆盖其内层运行，由 {@link #rejects(String)} 逐段判断。
     *
     * @param chainKey 作用域链键
     */
    public static void close(String chainKey) {
        if (chainKey != null && !chainKey.isBlank()) {
            CLOSED.add(chainKey);
        }
    }

    /**
     * 当前作用域是否已被禁止写入。
     *
     * @param chainKey 当前作用域链键
     * @return true 表示本作用域或任一父作用域已失败 / 中断
     */
    public static boolean rejects(String chainKey) {
        if (chainKey == null || chainKey.isBlank()) {
            return false;
        }
        int at = 0;
        while (true) {
            int next = chainKey.indexOf(',', at);
            String prefix = next < 0 ? chainKey : chainKey.substring(0, next);
            if (CLOSED.contains(prefix)) {
                return true;
            }
            if (next < 0) {
                return false;
            }
            at = next + 1;
        }
    }
}
