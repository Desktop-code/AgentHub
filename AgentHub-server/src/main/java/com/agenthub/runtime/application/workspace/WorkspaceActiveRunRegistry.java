package com.agenthub.runtime.application.workspace;

import com.agenthub.runtime.domain.service.sandbox.WorkspaceScope;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行中会话 → 当前沙箱作用域。所属域：runtime 的 application。
 *
 * <p>只在运行进行中用：下载 / 产物列表在文件尚未上交时要从当前线路沙箱取。
 * 身份仍由服务端运行上下文写入，前端与模型都不能传运行 id、线路号或主机路径。
 *
 * <p>进程内、按会话主键；运行结束必须清理，不跨轮残留。
 */
public final class WorkspaceActiveRunRegistry {

    /** 会话主键 → 该会话本次运行登记过的所有作用域（运行根 + 各条线路） */
    private static final Map<Long, Map<String, WorkspaceScope>> ACTIVE = new ConcurrentHashMap<>();

    private WorkspaceActiveRunRegistry() {
    }

    /**
     * 登记本轮运行作用域。同一会话可登记运行根与多条线路；同一作用域重复登记幂等。
     *
     * @param sessionId 会话主键
     * @param scope     当前作用域；空表示清理该会话全部登记
     */
    public static void bind(long sessionId, WorkspaceScope scope) {
        if (sessionId <= 0) {
            return;
        }
        if (scope == null || scope.chain().isEmpty()) {
            ACTIVE.remove(sessionId);
            return;
        }
        ACTIVE.computeIfAbsent(sessionId, key -> new ConcurrentHashMap<>())
                .put(scope.chainKey(), scope);
    }

    /**
     * 兼容单作用域调用；没有登记时为空。
     *
     * @param sessionId 会话主键
     * @return 任一登记作用域（通常是运行根）
     */
    public static WorkspaceScope get(long sessionId) {
        Map<String, WorkspaceScope> scopes = ACTIVE.get(sessionId);
        return scopes == null || scopes.isEmpty() ? null : scopes.values().iterator().next();
    }

    /**
     * 本次运行登记过的全部作用域，按链深从深到浅排：运行中的文件先找成员线路，再找运行根。
     *
     * @param sessionId 会话主键
     * @return 作用域列表；没有时为空表
     */
    public static java.util.List<WorkspaceScope> scopes(long sessionId) {
        Map<String, WorkspaceScope> scopes = ACTIVE.get(sessionId);
        if (scopes == null || scopes.isEmpty()) {
            return java.util.List.of();
        }
        return scopes.values().stream()
                .sorted((left, right) -> Integer.compare(right.chain().size(), left.chain().size()))
                .toList();
    }

    /**
     * 运行结束清理，避免下一轮下载误读旧沙箱。
     *
     * @param sessionId 会话主键
     */
    public static void clear(long sessionId) {
        ACTIVE.remove(sessionId);
    }
}
