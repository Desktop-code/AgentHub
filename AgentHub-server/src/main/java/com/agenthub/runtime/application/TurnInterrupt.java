package com.agenthub.runtime.application;

import com.agenthub.runtime.infra.agentscope.builtin.BrowserSessionStore;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一轮运行的手动中断。所属域：runtime。
 * <p>
 * 执行线程在进入模型或工具循环前登记。用户点停止时只打断这一轮：
 * 不再发起下一次模型调用和工具调用，并按现有关闭方式收掉该会话的 browserUse。
 * 不把会话标成已取消，下一轮仍可发送。与撞限是两条终态。
 *
 * <p><b>为什么要按线程登记，而不是每个会话只记一个线程</b>：
 * 套娃方案 / 子工作流会让同一次运行里有多条执行线程（外层入口、并行成员、内层方案）。
 * 如果只保留最后一个登记的线程，用户停止时只能打断其中一条，其余内层仍在跑，
 * 就会出现「外层已中断、内层继续写工作区」的漏点。这里按会话收集所有活跃线程，
 * 取消时一起标记、一起打断；内层停止后仍由各自的 {@code clear} 摘掉自己的登记。
 */
@Component
public class TurnInterrupt {

    private final BrowserSessionStore browsers;
    /** 会话 → 线程 → 登记；同一会话允许外层与内层 / 并行成员同时登记 */
    private final ConcurrentHashMap<Long, ConcurrentHashMap<Thread, Control>> controls = new ConcurrentHashMap<>();

    /**
     * @param browsers 按运行会话收掉还开着的浏览器；没有会话时关闭次数为 0
     */
    public TurnInterrupt(BrowserSessionStore browsers) {
        this.browsers = browsers;
    }

    /**
     * 登记当前线程为这一轮（或内层运行）的执行线程。同一线程重复进入只加深度，
     * 避免内层结束把外层登记清掉。
     *
     * @param sessionId 运行会话
     */
    public void bind(long sessionId) {
        if (sessionId <= 0) {
            return;
        }
        ConcurrentHashMap<Thread, Control> byThread =
                controls.computeIfAbsent(sessionId, key -> new ConcurrentHashMap<>());
        Control existing = byThread.get(Thread.currentThread());
        if (existing != null) {
            existing.depth++;
            return;
        }
        byThread.put(Thread.currentThread(), new Control(Thread.currentThread()));
    }

    /**
     * 本轮 / 内层执行线程离开。深度归零才摘掉登记，进行中的停止标记随登记一起结束。
     *
     * @param sessionId 运行会话
     */
    public void clear(long sessionId) {
        ConcurrentHashMap<Thread, Control> byThread = controls.get(sessionId);
        if (byThread == null) {
            return;
        }
        Control control = byThread.get(Thread.currentThread());
        if (control == null) {
            return;
        }
        if (control.depth > 1) {
            control.depth--;
            return;
        }
        byThread.remove(Thread.currentThread(), control);
        if (byThread.isEmpty()) {
            controls.remove(sessionId, byThread);
        }
    }

    /**
     * @param sessionId 运行会话
     * @return 用户已经要求停掉这一轮（含同一会话下已登记的内层线程）
     */
    public boolean isCancelled(long sessionId) {
        ConcurrentHashMap<Thread, Control> byThread = controls.get(sessionId);
        if (byThread == null) {
            return false;
        }
        return byThread.values().stream().anyMatch(control -> control.cancelled.get());
    }

    /**
     * 当前线程是否正执行一轮已被停止的运行。无会话号的单轮调用用这个判断。
     *
     * @return 当前线程名下的运行已被停止
     */
    public boolean isCancelledCurrentThread() {
        Thread current = Thread.currentThread();
        for (ConcurrentHashMap<Thread, Control> byThread : controls.values()) {
            Control control = byThread.get(current);
            if (control != null && control.cancelled.get()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 停掉正在执行的一轮。没有登记（这一轮没在跑）时返回 false，调用方保持原有「请等待结束」拒绝。
     * 先标记，再关浏览器，最后逐一打断该会话下所有登记线程，让卡在模型 / 工具 / 嵌套方案上的等待返回。
     *
     * @param sessionId 运行会话
     * @return 确实有线程在跑并已记下中断
     */
    public boolean cancel(long sessionId) {
        ConcurrentHashMap<Thread, Control> byThread = controls.get(sessionId);
        if (byThread == null || byThread.isEmpty()) {
            return false;
        }
        // 先统一标记，确保还没进入下一次模型 / 工具调用的内层线程也能看到取消
        byThread.values().forEach(control -> control.cancelled.set(true));
        browsers.closeTrial(sessionId);
        // 再逐个打断；外层与内层在同一会话下，不能只停最后登记的那一个
        byThread.values().forEach(control -> control.thread.interrupt());
        return true;
    }

    /** 一轮执行的登记。depth 只由执行线程自己加减。 */
    private static final class Control {
        private final Thread thread;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private int depth = 1;

        private Control(Thread thread) {
            this.thread = thread;
        }
    }
}
