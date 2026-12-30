package com.agenthub.eval.infra;

import com.agenthub.eval.application.OnlineEvalScorerAppService;
import com.agenthub.runtime.domain.service.OnlineTurnScoreHook;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 把对话终态通知丢进有界队列，异步打分。所属域：eval 的 infra。
 * <p>调用线程只入队；队列满只打日志。工作线程里打分失败不影响对话。
 */
@Slf4j
@Component
public class OnlineEvalTurnHook implements OnlineTurnScoreHook {

    private final OnlineEvalScorerAppService scorer;
    private final EvalProperties properties;
    private final ExecutorService pool;

    /**
     * @param scorer     打分
     * @param properties 队列与超时
     */
    public OnlineEvalTurnHook(OnlineEvalScorerAppService scorer, EvalProperties properties) {
        this.scorer = scorer;
        this.properties = properties;
        int workers = Math.max(1, properties.getOnline().getWorkers());
        int capacity = Math.max(1, properties.getOnline().getQueueCapacity());
        this.pool = new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "eval-online-score");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * {@inheritDoc}
     * <p>立刻返回。关闭总闸时不入队。
     */
    @Override
    public void onTurnFinished(String traceId) {
        if (!enabled() || traceId == null || traceId.isBlank()) {
            return;
        }
        submit(() -> runScore(traceId.trim()));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void onSessionCancelled(long sessionId) {
        if (!enabled()) {
            return;
        }
        submit(() -> scorer.scoreCancelledSession(sessionId));
    }

    /**
     * 单测可同步执行，避免等异步线程。
     *
     * @param traceId 追踪
     */
    public void scoreNow(String traceId) {
        runScore(traceId);
    }

    private void runScore(String traceId) {
        int retry = Math.max(0, properties.getOnline().getRetry());
        long timeoutMs = Math.max(1_000L, properties.getOnline().getTimeoutMs());
        RuntimeException last = null;
        for (int attempt = 0; attempt <= retry; attempt++) {
            long start = System.currentTimeMillis();
            try {
                scorer.scoreTrace(traceId);
                return;
            } catch (RuntimeException ex) {
                last = ex;
                log.warn("线上打分尝试失败 trace={} attempt={}：{}", traceId, attempt + 1, ex.getMessage());
            }
            if (System.currentTimeMillis() - start > timeoutMs) {
                break;
            }
        }
        if (last != null) {
            log.warn("线上打分放弃 trace={}：{}", traceId, last.getMessage());
        }
    }

    private void submit(Runnable task) {
        try {
            pool.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException ex) {
                    log.warn("线上打分任务失败：{}", ex.getMessage());
                }
            });
        } catch (RejectedExecutionException ex) {
            log.warn("线上打分队列已满，本次跳过");
        }
    }

    private boolean enabled() {
        return properties.getOnline() != null && properties.getOnline().isEnabled();
    }

    /**
     * 进程退出时关掉打分线程，不打断对话。
     */
    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }
}
