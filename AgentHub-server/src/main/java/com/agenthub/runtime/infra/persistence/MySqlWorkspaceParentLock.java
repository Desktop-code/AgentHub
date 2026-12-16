package com.agenthub.runtime.infra.persistence;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceAccessException;
import com.agenthub.runtime.domain.service.sandbox.WorkspaceParentLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;

/**
 * MySQL 命名锁实现的父级上交排队。所属域：runtime 的 infra。
 *
 * <p>为什么用 {@code GET_LOCK} 而不是单机 {@code synchronized}：工作区可以多实例部署，
 * 同一会话根的上交必须跨进程串行。锁名只放父级键的 SHA-256 摘要，不把会话标识或主机路径
 * 直接写进数据库锁名。
 *
 * <p>为什么持有一条<b>专用连接</b>：MySQL 命名锁属于连接，{@code RELEASE_LOCK} 必须在
 * 获取锁的同一条连接上执行。若借用事务绑定连接，事务完成后连接可能已归还连接池，
 * 释放会落到另一条连接上，锁只能等连接被回收才消失。这里由租约持有连接，
 * 事务提交 / 回滚后统一释放并关闭，保证后来者读到的是已提交清单。
 *
 * <p>本类只做排队，不做冲突裁决；超时直接拒绝本次上交，临时目录保留，交给后续重试。
 * 持锁进程崩溃时连接随之断开，MySQL 会回收该连接上的命名锁，不会永久卡住后来者。
 */
@Component
public class MySqlWorkspaceParentLock implements WorkspaceParentLock {

    private static final Logger log = LoggerFactory.getLogger(MySqlWorkspaceParentLock.class);

    /** 单次等待上限：上交本身只搬小文件，排队过久说明前面有异常，交给调用方稍后重试 */
    private static final int WAIT_SECONDS = 30;
    /** MySQL 5.7 命名锁名上限 64 字符；摘要 32 位足够避免业务键碰撞 */
    private static final int DIGEST_HEX_LENGTH = 32;
    /** 锁名前缀，便于 DBA 在 performance_schema 中识别平台锁 */
    private static final String LOCK_PREFIX = "ahws:";

    private final DataSource dataSource;

    /**
     * @param jdbc 与上交同一数据源；这里只取 DataSource 建立专用锁连接
     */
    public MySqlWorkspaceParentLock(JdbcTemplate jdbc) {
        this.dataSource = jdbc.getDataSource();
    }

    /**
     * {@inheritDoc}
     *
     * <p>先按稳定顺序排序再逐个获取，避免两个上交分别持有 A/B 后互相等待。
     * 已注册事务同步时由 {@link #registerRelease(Connection, List)} 在提交后释放；
     * 没有事务时由租约关闭释放。
     */
    @Override
    public Lease acquire(Collection<String> parentKeys) {
        List<String> names = parentKeys == null ? List.of() : parentKeys.stream()
                .filter(key -> key != null && !key.isBlank())
                .distinct()
                .sorted()
                .map(MySqlWorkspaceParentLock::lockName)
                .toList();
        if (names.isEmpty()) {
            return () -> {
                // 没有父级键：不需要锁，也不占用连接
            };
        }
        Connection connection = null;
        List<String> acquired = new ArrayList<>(names.size());
        try {
            connection = dataSource.getConnection();
            for (String name : names) {
                if (!tryLock(connection, name)) {
                    throw new WorkspaceAccessException("工作区上交排队超时，请稍后重试。");
                }
                acquired.add(name);
            }
        } catch (SQLException ex) {
            closeQuietly(connection);
            throw new WorkspaceAccessException("工作区上交排队失败，请稍后重试。");
        } catch (RuntimeException ex) {
            // 中途失败：把已拿到的锁在同一连接上还掉，不能让半组锁挂到事务结束
            releaseNow(connection, acquired);
            closeQuietly(connection);
            throw ex;
        }
        boolean managed = registerRelease(connection, acquired);
        return new NamedLease(connection, acquired, managed);
    }

    /**
     * 在指定连接上等待一把命名锁。
     *
     * @param connection 租约专用连接
     * @param name       摘要锁名
     * @return true 表示拿到锁；false 表示等待超时
     * @throws SQLException 数据库不可用
     */
    private static boolean tryLock(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            statement.setString(1, name);
            statement.setInt(2, WAIT_SECONDS);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getInt(1) == 1;
            }
        }
    }

    /**
     * 把释放动作挂到事务完成之后。
     *
     * @param connection 租约专用连接
     * @param names      已获取的锁名
     * @return true 表示交给事务同步释放；false 表示调用方需在租约关闭时释放
     */
    private boolean registerRelease(Connection connection, List<String> names) {
        if (names.isEmpty()) {
            closeQuietly(connection);
            return true;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return false;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                // 提交 / 回滚后再放行，后来者才能看到本次已提交的清单
                releaseNow(connection, names);
                closeQuietly(connection);
            }
        });
        return true;
    }

    /**
     * 在同一连接上释放命名锁并关闭连接。连接已断时返回 NULL，按已释放处理。
     *
     * @param connection 租约专用连接
     * @param names      锁名
     */
    private void releaseNow(Connection connection, List<String> names) {
        if (connection == null || names.isEmpty()) {
            return;
        }
        for (String name : names) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                statement.setString(1, name);
                statement.executeQuery();
            } catch (SQLException ex) {
                // 释放失败只影响排队效率；连接关闭时 MySQL 会自动回收命名锁
                log.warn("[Agent][workspace] 释放上交排队锁失败 lock={} cause={}",
                        name, ex.getClass().getSimpleName());
            }
        }
    }

    /**
     * 关闭连接，异常只记日志：排队失败不应覆盖真正的业务异常。
     *
     * @param connection 可能为空的连接
     */
    private static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ex) {
            log.warn("[Agent][workspace] 关闭上交排队连接失败 cause={}", ex.getClass().getSimpleName());
        }
    }

    /**
     * 父级键 → 不超过 64 字符的稳定锁名。
     *
     * @param parentKey 父级键（会话键或作用域链键）
     * @return 带前缀的摘要锁名
     */
    private static String lockName(String parentKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(parentKey.getBytes(StandardCharsets.UTF_8));
            return LOCK_PREFIX + HexFormat.of().formatHex(digest, 0, DIGEST_HEX_LENGTH / 2);
        } catch (NoSuchAlgorithmException ex) {
            // JDK 17 必带 SHA-256；真取不到时退回 hashCode，只影响锁名稳定性，不影响文件安全
            return LOCK_PREFIX + Integer.toHexString(parentKey.hashCode());
        }
    }

    /**
     * 命名锁租约。事务托管时关闭动作不提前释放，避免提交前放行后来者。
     */
    private final class NamedLease implements Lease {

        private final Connection connection;
        private final List<String> names;
        private final boolean managed;
        private boolean closed;

        private NamedLease(Connection connection, List<String> names, boolean managed) {
            this.connection = connection;
            this.names = List.copyOf(names);
            this.managed = managed;
        }

        /**
         * 事务外调用时立即释放；事务内由 afterCompletion 统一释放，重复关闭安全。
         */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (!managed) {
                releaseNow(connection, names);
                closeQuietly(connection);
            }
        }
    }
}
