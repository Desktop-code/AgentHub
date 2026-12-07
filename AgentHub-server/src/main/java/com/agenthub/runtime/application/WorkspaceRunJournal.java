package com.agenthub.runtime.application;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceRunGuard;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一次运行内的线路结算记录。所属域：runtime 的 application。
 *
 * <p>为什么单独记：上交必须等整次运行到达终态后再做，且只交成功结算的线路。
 * 并行线程各自收口，不能靠一个线程的局部变量汇总；用按「最外层运行键」分组的并发表，
 * 运行开始清空、结束移除，不跨会话残留。
 *
 * <p>只记运行坐标与播种基线，不存文件正文、不含主机路径；进程重启后未收口的临时目录交给
 * 现有会话关闭清理，不回填成成功。
 */
public final class WorkspaceRunJournal {

    /** 最外层运行键 → 本轮结算记录 */
    private static final ConcurrentMap<String, Record> RUNS = new ConcurrentHashMap<>();

    private WorkspaceRunJournal() {
    }

    /**
     * 开始一次运行，清掉同键的旧记录，并为本次运行生成新的并发波键。
     *
     * <p>一次运行（含其全部并列方案 / 线路 / 内层成员）共用一个波键：同波交来同名
     * 不同内容按冲突保留两份；下一次运行结算重新生成本键，视为新的一轮，可覆盖并解除冲突。
     *
     * @param root 最外层运行作用域
     */
    public static void begin(WorkspaceScope root) {
        begin(root, newWave(root));
    }

    /**
     * 按指定波键开始运行。只给测试与需要显式合并多个根运行的调用方使用；
     * 业务代码默认走 {@link #begin(WorkspaceScope)}，不要把它当策略开关乱传。
     *
     * @param root    最外层运行作用域
     * @param waveKey 并发波稳定键；空值时自动生成
     */
    public static void begin(WorkspaceScope root, String waveKey) {
        if (root != null && !root.chain().isEmpty()) {
            String key = root.runKey();
            RUNS.put(key, new Record(key, normalizeWave(waveKey, key)));
            // 同名运行键可能是上一轮失败残留；新运行开始必须重新开放写入
            WorkspaceRunGuard.open(key);
        }
    }

    /**
     * 本次运行的上交波键。没有结算记录（旧调用 / 直连单测）时退回运行键的稳定值。
     *
     * @param scope 任意层作用域
     * @return 并发波键；空作用域为空串
     */
    public static String wave(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null) {
            return record.wave;
        }
        return scope == null || scope.chain().isEmpty() ? "" : scope.runKey() + "#legacy";
    }

    /**
     * 标记一条线路 / 成员成功结算。
     *
     * @param scope 成员所在作用域
     */
    public static void success(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null) {
            record.success.put(scope.chainKey(), scope);
        }
    }

    /**
     * 标记一条线路 / 成员失败。
     *
     * @param scope 成员所在作用域
     */
    public static void failure(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null) {
            record.failed.add(scope.chainKey());
            // 失败线路立即关闭写入：晚到的工具回调不能再改这份沙箱
            WorkspaceRunGuard.close(scope.chainKey());
        }
    }

    /**
     * 整次运行出现超时 / 取消：本次任何线路都不再上交。
     *
     * @param scope 任意层作用域
     */
    public static void abort(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null) {
            record.aborted.set(true);
            // 超时 / 取消：整次运行（含所有线路与内层运行）都不再接受写入
            WorkspaceRunGuard.close(record.key);
        }
    }

    /**
     * @param scope 任意层作用域
     * @return true 表示本次运行已被判定为不可上交
     */
    public static boolean aborted(WorkspaceScope scope) {
        Record record = recordOf(scope);
        return record != null && record.aborted.get();
    }

    /**
     * @param scope 最外层作用域
     * @return 成功结算的作用域；没有时为空表
     */
    public static Set<WorkspaceScope> successes(WorkspaceScope scope) {
        Record record = recordOf(scope);
        return record == null ? Set.of() : Set.copyOf(record.success.values());
    }

    /**
     * @param scope 最外层作用域
     * @return true 表示本次运行有线路失败；此时保留临时目录供会话关闭清理
     */
    public static boolean hasFailure(WorkspaceScope scope) {
        Record record = recordOf(scope);
        return record != null && !record.failed.isEmpty();
    }

    /**
     * 记录播种基线：逻辑路径 → 内容哈希。上交时同哈希视为「未改动的播种文件」，不再交回。
     *
     * @param scope 最外层作用域
     * @param baseline 基线；空表表示没有任何播种文件
     */
    public static void baseline(WorkspaceScope scope, Map<String, String> baseline) {
        Record record = recordOf(scope);
        if (record != null) {
            record.baselines.put(scope.chainKey(), new ConcurrentHashMap<>(baseline));
        }
    }

    /**
     * 线路自己的播种基线。没有单独记过时回落到最外层运行基线，兼容单路运行与旧调用。
     *
     * @param scope 任意层作用域
     * @return 播种基线；没有时为空表
     */
    public static Map<String, String> baseline(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record == null) {
            return Map.of();
        }
        Map<String, String> own = record.baselines.get(scope.chainKey());
        if (own != null) {
            return Map.copyOf(own);
        }
        Map<String, String> root = record.baselines.get(record.key);
        return root == null ? Map.of() : Map.copyOf(root);
    }

    /**
     * 把若干条播种记录并入指定线路的基线（线路从父级拷来的输入同样不该回交）。
     *
     * @param scope 线路作用域
     * @param entries 逻辑路径 → 内容哈希
     */
    public static void mergeBaseline(WorkspaceScope scope, Map<String, String> entries) {
        Record record = recordOf(scope);
        if (record == null || entries == null || entries.isEmpty()) {
            return;
        }
        record.baselines.computeIfAbsent(scope.chainKey(), key -> new ConcurrentHashMap<>())
                .putAll(entries);
    }

    /**
     * 标记某个作用域已经播过种。续跑 / 打回不再从会话根重新灌一次；
     * 按作用域记（而不是只记最外层），并行线路才能各自播种一次。
     *
     * @param scope 当前作用域
     */
    public static void markSeeded(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null) {
            record.seeded.add(scope.chainKey());
        }
    }

    /**
     * @param scope 当前作用域
     * @return true 表示这个作用域已经播过种
     */
    public static boolean seeded(WorkspaceScope scope) {
        Record record = recordOf(scope);
        return record != null && record.seeded.contains(scope.chainKey());
    }

    /**
     * 运行结束清理，避免下一次会话复用同一对象。
     *
     * @param scope 最外层作用域
     */
    public static void end(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null) {
            RUNS.remove(record.key);
            WorkspaceRunGuard.clear(record.key);
        }
    }

    /**
     * 生成新的并发波键：运行键 + 随机后缀，保证下一次运行不会误判为同一波。
     */
    private static String newWave(WorkspaceScope root) {
        if (root == null || root.chain().isEmpty()) {
            return "";
        }
        return root.runKey() + "#" + UUID.randomUUID();
    }

    /**
     * 波键归一：显式传入空值时按运行键生成，避免把空串当成「同波」。
     */
    private static String normalizeWave(String waveKey, String runKey) {
        return waveKey == null || waveKey.isBlank() ? runKey + "#" + UUID.randomUUID() : waveKey.trim();
    }

    /**
     * 任意层作用域都归到最外层运行键；没有链时返回 null。
     */
    private static Record recordOf(WorkspaceScope scope) {
        if (scope == null || scope.chain().isEmpty()) {
            return null;
        }
        return RUNS.get(scope.runKey());
    }

    /** 一次运行的可变记录。只在本次运行存活期间使用。 */
    private static final class Record {
        private final String key;
        /** 本次运行的并发波键；上交冲突判断用 */
        private final String wave;
        private final ConcurrentMap<String, WorkspaceScope> success = new ConcurrentHashMap<>();
        private final Set<String> failed = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean aborted = new AtomicBoolean(false);
        /** 已播种的作用域链键；线路各记各的，续跑同一条线不会重播 */
        private final Set<String> seeded = ConcurrentHashMap.newKeySet();
        /** 作用域链键 → 该作用域从会话根 / 父级拷入的播种基线 */
        private final ConcurrentMap<String, Map<String, String>> baselines = new ConcurrentHashMap<>();

        private Record(String key, String wave) {
            this.key = key;
            this.wave = wave;
        }
    }
}
