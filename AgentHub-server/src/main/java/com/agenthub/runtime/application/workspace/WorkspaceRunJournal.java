package com.agenthub.runtime.application.workspace;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceRunGuard;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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

    private static final Logger log = LoggerFactory.getLogger(WorkspaceRunJournal.class);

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
        if (record == null || record.aborted.get()) {
            return;
        }
        /*
         * 内层还在跑时，外层的成功先挂起，不写进「已结算」集合。
         * 否则界面 / 运行记录会先显示外层已成功，而真正干活的内层可能随后失败。
         * 最后一个内层 exitNested 时再统一落账，外层才按自身结果结算。
         */
        if (record.activeNested.get() > 0) {
            record.pendingSuccess.put(scope.chainKey(), scope);
            return;
        }
        record.success.put(scope.chainKey(), scope);
    }

    /**
     * 标记一条线路 / 成员失败。
     *
     * @param scope 成员所在作用域
     */
    public static void failure(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record == null || record.aborted.get()) {
            return;
        }
        // 失败线路立即关闭写入：晚到的工具回调不能再改这份沙箱
        WorkspaceRunGuard.close(scope.chainKey());
        /*
         * 与成功同一口径：内层未终态时先挂起失败，避免外层记录先收口；
         * 等最后一个内层到达终态再落账。
         */
        if (record.activeNested.get() > 0) {
            record.pendingFailure.add(scope.chainKey());
            return;
        }
        record.failed.add(scope.chainKey());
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
            // 取消后挂起的成功 / 失败都不再补记，避免取消结果又被翻成成功
            record.pendingSuccess.clear();
            record.pendingFailure.clear();
            // 超时 / 取消：整次运行（含所有线路与内层运行）都不再接受写入
            WorkspaceRunGuard.close(record.key);
        }
    }

    /**
     * 「先停在这里」：先收口内层，再对外层做部分上交。
     *
     * <p>它只标记语义，不等同于 {@link #abort(WorkspaceScope)}：已成功结算的线路仍可上交，
     * 仍在跑的内层由 {@link #awaitNestedTerminal(WorkspaceScope, long)} 等到终态；
     * 未成功的内层文件不会进入上交集合。
     *
     * @param scope 最外层作用域
     */
    public static void hold(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null && !record.aborted.get()) {
            record.held.set(true);
        }
    }

    /**
     * @param scope 最外层作用域
     * @return true 表示本轮走的是「先停在这里」
     */
    public static boolean held(WorkspaceScope scope) {
        Record record = recordOf(scope);
        return record != null && record.held.get();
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
     * 标记一层内层运行（方案里的目标方案、工作台委托的工作流）开始执行。
     *
     * <p>外层收口前必须先等这些计数归零；同一作用域（内层可能复用父线路）也能被统计到，
     * 因此按「最外层运行」记计数，而不是按链键去重。
     *
     * @param scope 内层运行所在作用域
     */
    public static void enterNested(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record != null) {
            record.activeNested.incrementAndGet();
        }
    }

    /**
     * 内层运行结束（成功、失败、超时、中断都算终态）。与 {@link #enterNested} 成对调用。
     *
     * @param scope 内层运行所在作用域
     */
    public static void exitNested(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record == null) {
            return;
        }
        // 防御性归零：异常路径重复 exit 不能把计数打成负数，导致外层永久等待
        record.activeNested.updateAndGet(value -> Math.max(0, value - 1));
        if (record.activeNested.get() == 0) {
            // 内层全部到终态：挂起的外层成功 / 失败在这里统一落账
            flushPending(record);
            if (record.ended) {
                finishRecord(record);
            }
        }
    }

    /**
     * 等待内层运行全部到达终态；短窗口只用于日志节流，不作为失败截止线。
     *
     * <p>与 {@link #awaitNested(WorkspaceScope, long)} 的区别：后者超时返回 false，供调用方
     * 保留临时目录并失败；本方法在内层合法长跑时继续等待，避免外层只因等待窗口超时就失败。
     * 只有取消 / 线程中断才提前返回 false。
     *
     * @param scope     最外层作用域
     * @param shortWaitMs 每个观察窗口的毫秒数；≤0 时按 25ms 处理
     * @return true 表示没有仍在跑的内层；false 表示被取消或线程中断
     */
    public static boolean awaitNestedTerminal(WorkspaceScope scope, long shortWaitMs) {
        Record record = recordOf(scope);
        if (record == null) {
            return true;
        }
        long windowMs = shortWaitMs > 0 ? shortWaitMs : 25L;
        long nextNotice = System.nanoTime() + windowMs * 1_000_000L;
        while (record.activeNested.get() > 0) {
            if (record.aborted.get()) {
                return false;
            }
            if (System.nanoTime() >= nextNotice) {
                log.warn("[Agent][workspace] 内层仍在运行，继续等待其终态后再收口 scope={} active={}",
                        scope.chainKey(), record.activeNested.get());
                nextNotice = System.nanoTime() + windowMs * 1_000_000L;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ex) {
                // 外层被用户停止：恢复中断标记，按「不再上交」处理
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * 有上限的内层等待。轮询间隔 25ms，超时返回 false。
     *
     * <p>上交收口改用 {@link #awaitNestedTerminal(WorkspaceScope, long)}：后者在合法长跑时
     * 继续等待，不把等待窗口当成外层失败截止线。本方法保留给仍需要「短等待兜底」的调用方。
     *
     * @param scope     最外层作用域
     * @param timeoutMs 最长等待毫秒数；≤0 表示不等待
     * @return true 表示没有仍在跑的内层运行
     */
    public static boolean awaitNested(WorkspaceScope scope, long timeoutMs) {
        Record record = recordOf(scope);
        if (record == null || timeoutMs <= 0) {
            return record == null || record.activeNested.get() == 0;
        }
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (record.activeNested.get() > 0) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ex) {
                // 外层被用户停止：恢复中断标记，按「没等到」处理
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * @param scope 最外层作用域
     * @return 仍在执行的内层运行层数
     */
    public static int activeNested(WorkspaceScope scope) {
        Record record = recordOf(scope);
        return record == null ? 0 : record.activeNested.get();
    }

    /**
     * 运行结束清理，避免下一次会话复用同一对象。
     *
     * @param scope 最外层作用域
     */
    public static void end(WorkspaceScope scope) {
        Record record = recordOf(scope);
        if (record == null) {
            return;
        }
        record.ended = true;
        /*
         * 内层还在跑：先保留记录。挂起的成功 / 失败还没落账，此时移除会让外层永远拿不到自身结果；
         * 等最后一个 exitNested 到达终态后再统一 flush 并清理。
         */
        if (record.activeNested.get() > 0) {
            log.warn("[Agent][workspace] 外层已收口但内层仍在运行，暂留结算记录 scope={} active={}",
                    scope.chainKey(), record.activeNested.get());
            return;
        }
        finishRecord(record);
    }

    /**
     * 真正移除记录并决定写入闸门是否保持关闭。
     *
     * @param record 已确认内层全部到终态的本轮记录
     */
    private static void finishRecord(Record record) {
        RUNS.remove(record.key, record);
        /*
         * 失败 / 取消的运行：保留写入关闭标记，晚到的工具回调与上交重试仍被拒绝。
         * 下一次同键运行开始会由 begin 重新放开；成功收口才在这里清掉标记。
         */
        boolean mustStayClosed = record.aborted.get() || !record.failed.isEmpty();
        if (!mustStayClosed) {
            WorkspaceRunGuard.clear(record.key);
        }
    }

    /**
     * 把内层未终态时挂起的成功 / 失败落到正式集合。
     *
     * @param record 本轮运行记录
     */
    private static void flushPending(Record record) {
        if (record.aborted.get()) {
            record.pendingSuccess.clear();
            record.pendingFailure.clear();
            return;
        }
        if (!record.pendingSuccess.isEmpty()) {
            record.success.putAll(record.pendingSuccess);
            record.pendingSuccess.clear();
        }
        if (!record.pendingFailure.isEmpty()) {
            for (String key : record.pendingFailure) {
                record.failed.add(key);
                // 失败沙箱保持关闭：晚到写入仍要拒绝
                WorkspaceRunGuard.close(key);
            }
            record.pendingFailure.clear();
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
        /** 内层未终态时挂起的成功 / 失败；最后一个 exitNested 再落账 */
        private final ConcurrentMap<String, WorkspaceScope> pendingSuccess = new ConcurrentHashMap<>();
        private final Set<String> pendingFailure = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean aborted = new AtomicBoolean(false);
        /** 「先停在这里」标记；不是取消，已成功部分仍可上交 */
        private final AtomicBoolean held = new AtomicBoolean(false);
        /** 外层已调用过 end；内层归零后再真正移除记录 */
        private volatile boolean ended;
        /** 仍在执行的内层层数；外层上交前必须等到 0 */
        private final AtomicInteger activeNested = new AtomicInteger(0);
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
