package com.agenthub.runtime.domain.service.sandbox;

/**
 * 当前线程正在执行的运行 / 线路作用域。所属域：runtime 的 domain。
 *
 * <p>为什么用线程上下文：执行器与工具之间隔着引擎，只靠签名传递会把作用域一路加到
 * 每个公开方法上；而引擎已经按线程推进一轮，本类只负责把「服务端派工算出的作用域」
 * 带到构造 {@code RuntimeContext.sessionId} 的那一处。跨线程必须显式用
 * {@link #callAs(WorkspaceScope, java.util.concurrent.Callable)} 带入，不依赖 InheritableThreadLocal。
 *
 * <p>线程安全：ThreadLocal，读写都只在当前线程；进入 / 退出必须成对。
 */
public final class WorkspaceScopeContext {

    private static final ThreadLocal<WorkspaceScope> CURRENT = new ThreadLocal<>();

    private WorkspaceScopeContext() {
    }

    /**
     * @return 当前作用域；没有运行时为空
     */
    public static WorkspaceScope current() {
        return CURRENT.get();
    }

    /**
     * 绑定作用域；传 null 等同清理。
     *
     * @param scope 当前运行 / 线路
     */
    public static void bind(WorkspaceScope scope) {
        if (scope == null) {
            CURRENT.remove();
            return;
        }
        CURRENT.set(scope);
    }

    /** 清理当前线程作用域；执行器 finally 必须调用。 */
    public static void clear() {
        CURRENT.remove();
    }

    /**
     * 在给定作用域内执行，结束后恢复原作用域；异常原样抛出。
     *
     * @param scope 本次任务的作用域；可空表示不绑定
     * @param body  任务体
     * @param <T>   返回类型
     * @return 任务结果
     * @throws Exception 任务体抛出的异常
     */
    public static <T> T callAs(WorkspaceScope scope, java.util.concurrent.Callable<T> body) throws Exception {
        WorkspaceScope previous = CURRENT.get();
        bind(scope);
        try {
            return body.call();
        } finally {
            bind(previous);
        }
    }

    /**
     * 在给定作用域内执行不抛受检异常的任务体，结束后恢复原作用域。
     *
     * <p>用于 ExecutorService.submit(Runnable) 这类不允许受检异常的调用点；
     * 需要传播受检异常时请用 {@link #callAs(WorkspaceScope, java.util.concurrent.Callable)}。
     *
     * @param scope 本次任务的作用域；可空
     * @param body  任务体
     * @param <T>   返回类型
     * @return 任务结果
     */
    public static <T> T call(WorkspaceScope scope, java.util.function.Supplier<T> body) {
        WorkspaceScope previous = CURRENT.get();
        bind(scope);
        try {
            return body.get();
        } finally {
            bind(previous);
        }
    }

    /**
     * 无返回值版本，便于在 lambda 中直接包裹。
     *
     * @param scope 本次任务的作用域；可空
     * @param body  任务体
     */
    public static void runAs(WorkspaceScope scope, Runnable body) {
        WorkspaceScope previous = CURRENT.get();
        bind(scope);
        try {
            body.run();
        } finally {
            bind(previous);
        }
    }
}
