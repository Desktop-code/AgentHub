package com.agenthub.runtime.domain.service.sandbox;

import java.util.Collection;

/**
 * 同一父级上交的排队锁。所属域：runtime 的 domain。
 *
 * <p>锁键是「父级」而不是「运行」：同一会话根（通常）或同一内层父沙箱在同一时刻
 * 只允许一个运行完成上交；后来者等待前一个事务提交后再读取清单并合并。这样不会出现
 * 两个运行同时改正式文件、半新半旧或互相覆盖。
 *
 * <p>实现必须是数据库锁（跨进程有效），不能只在单机内存里加锁；锁在事务提交后释放，
 * 确保等待者能看到前一个上交已提交的清单。等待有上限，进程持锁崩溃时连接断开由 MySQL
 * 自动回收命名锁；崩溃留下的半截暂存由上交目标根的 {@code .ah-handover-*} 对账收尾。
 */
public interface WorkspaceParentLock {

    /**
     * 按父级键排队获取锁。多个键按稳定顺序获取，避免交叉等待。
     *
     * @param parentKeys 父级键；空集合表示不需要排队
     * @return 锁租约；关闭时若无事务托管则立即释放
     * @throws WorkspaceAccessException 等待超时或锁服务不可用
     */
    Lease acquire(Collection<String> parentKeys);

    /**
     * 不排队的空实现，供不需要数据库的单元测试与旧装配使用。
     *
     * @return 空锁
     */
    static WorkspaceParentLock noop() {
        return parentKeys -> () -> {
            // 空锁：不占用任何资源
        };
    }

    /**
     * 已获取的锁。生产实现由事务同步在提交 / 回滚后释放，避免提前放行后来者。
     */
    @FunctionalInterface
    interface Lease extends AutoCloseable {

        /**
         * 释放锁。重复调用应安全。
         */
        @Override
        void close();
    }
}
