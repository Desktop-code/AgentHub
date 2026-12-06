package com.agenthub.runtime.model.acl.impl;

import com.agenthub.runtime.model.acl.UnifiedStreamEvent;
import com.agenthub.runtime.model.acl.UnifiedStreamEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 流式收尾装配器：把「上游字节流 → 厂商解码器 → Unified 事件流」串起来，并强制 done 兜底。
 * 所属域：runtime（模型出站 ACL 的实现细节）。
 * 为什么抽出来：done 兜底是硬规则（正常/截断/错误/超时/取消五种路径都必须有且仅有一个 done），
 * 三家 Adapter 各自实现必然漂移；这里只做一次，Adapter 只需提供「请求怎么发 + chunk 怎么读」。
 * 收尾覆盖：
 * 1. 上游正常结束（读到 [DONE] 或自然 EOF）→ 补 completed + done；
 * 2. 上游缺结束标识直接断流 → 同上，结束原因按已观察到的状态推导；
 * 3. 上游报错（非 2xx / 解析崩溃）→ 先补 completed，再 error，再 done；
 * 4. 读空闲超时 → 未收到结束信号时 error(TIMEOUT) + done(TIMEOUT)；
 *    空闲阈值按 {@link StreamIdleBudget} 分两档（未出正文宽松 / 已出正文收紧），
 *    由装配器在首个可见正文增量处切换，切换只发生在同一条 SSE 请求内；
 *    若上游已给出 finish_reason / message_stop / [DONE]，只是连接不收尾，则按正常完成补 completed + done；
 * 5. 客户端取消 → 下游已无接收方，无法投递事件，只能标记并让 Reactor 释放上游连接。
 * 线程约束：无状态；所有可变状态都在 {@link #assemble} 的单次订阅闭包内新建。
 */
final class StreamAssembler {

    private static final Logger log = LoggerFactory.getLogger(StreamAssembler.class);

    private StreamAssembler() {
    }

    /**
     * 组装带 done 兜底的统一事件流。
     *
     * @param body          上游字节流（已带上请求与非 2xx 映射）；空闲超时由调用方按
     *                      {@link StreamIdleBudget} 的两档阈值施加在这条字节流上
     * @param decoderFactory 每次订阅新建解码器；用于隔离多路复用 Adapter 实例上的流内状态
     * @param streamLabel   排查日志用的「供应商/模型」短标签，不得包含 Key 或请求头
     * @param idleBudget    本次订阅的空闲预算；装配器在看到首个可见正文增量时把它切到收紧档
     * @return 事件流；正常与异常路径末尾都有且仅有一个 done
     */
    static Flux<UnifiedStreamEvent> assemble(Flux<DataBuffer> body, DecoderFactory decoderFactory,
                                             String streamLabel, StreamIdleBudget idleBudget) {
        return Flux.defer(() -> {
            VendorStreamDecoder decoder = decoderFactory.create();
            // done 只允许发一次：正常收尾与异常收尾竞争，用 CAS 决定归属
            AtomicBoolean doneSent = new AtomicBoolean(false);
            // 以下计数器只服务「空闲超时」排查日志：只记数量与短类型，绝不保存正文
            AtomicBoolean doneSeen = new AtomicBoolean(false);
            AtomicBoolean sawByte = new AtomicBoolean(false);
            AtomicLong lastByteNanos = new AtomicLong(System.nanoTime());
            AtomicInteger payloadCount = new AtomicInteger();
            AtomicLong outputChars = new AtomicLong();
            AtomicLong thinkingChars = new AtomicLong();

            /*
             * 空闲计时打在「这一条 HTTP 流」的字节上，任何 DataBuffer（含心跳、空 delta、tool_call 碎片）
             * 都会重置它；工具执行、两次模型请求之间的等待不在本流内，自然不计入。
             * 这里只旁路记录「最后一次收到字节的时刻」，供超时日志说明真实空档，不改变流本身。
             */
            Flux<String> payloads = SsePayloads.split(body.doOnNext(buffer -> {
                        sawByte.set(true);
                        lastByteNanos.set(System.nanoTime());
                    }))
                    .doOnNext(payload -> {
                        payloadCount.incrementAndGet();
                        if (SsePayloads.isDoneMarker(payload)) {
                            doneSeen.set(true);
                        }
                    })
                    /*
                     * [DONE] 是 OpenAI 兼容流的真正结束标记：收到就当场收尾，
                     * 不能继续等连接 EOF。否则上游只发 [DONE] 却不关连接时，会白等一个空闲超时，
                     * 且解码器拿不到 finish_reason 时还会被改判成「模型流式响应超时」。
                     */
                    .takeUntil(SsePayloads::isDoneMarker);

            Flux<UnifiedStreamEvent> events = payloads
                    // concatMap 保证顺序：tool_call 碎片必须严格按到达顺序拼接，flatMap 会打乱
                    .concatMap(payload -> {
                        if (SsePayloads.isDoneMarker(payload)) {
                            return Flux.empty();
                        }
                        return Flux.fromIterable(decoder.onPayload(payload));
                    })
                    // 只累计「已输出长度」，供超时日志判断停在了正文还是思考阶段
                    .doOnNext(event -> {
                        if (event.getType() == UnifiedStreamEventType.MESSAGE_DELTA) {
                            long outputDelta = lengthOf(event.getContent());
                            outputChars.addAndGet(outputDelta);
                            // 可见正文一开始，本次请求的空闲时限就从宽松档收紧；空增量不算开始
                            if (outputDelta > 0) {
                                idleBudget.markOutputStarted();
                            }
                        } else if (event.getType() == UnifiedStreamEventType.THINKING_DELTA) {
                            thinkingChars.addAndGet(lengthOf(event.getContent()));
                        }
                    });

            // 正常收尾：补发未发出的 completed，再发 done
            Flux<UnifiedStreamEvent> closing = Flux.defer(() -> {
                List<UnifiedStreamEvent> tail = new ArrayList<>(decoder.drainCompleted());
                if (doneSent.compareAndSet(false, true)) {
                    tail.add(decoder.doneEvent());
                }
                return Flux.fromIterable(tail);
            });

            return events
                    .concatWith(closing)
                    /*
                     * 异常收尾：先发 error 摘要再发 done，保证前端能结束 Loading。
                     *
                     * <p>唯一例外：上游已经给出 finish_reason / message_stop / [DONE]，只是连接迟迟不收尾，
                     * 随后空闲超时。这时活已经干完，按正常收尾补 completed + done，
                     * 不能把完整终答改判成「模型流式响应超时」；没有结束信号的静默仍是真超时。
                     */
                    .onErrorResume(error -> Flux.defer(() -> {
                        boolean idleTimeout = error instanceof UpstreamIdleTimeoutException;
                        boolean completed = decoder.completed() || doneSeen.get();
                        if (idleTimeout) {
                            logIdleTimeout(streamLabel, (UpstreamIdleTimeoutException) error, decoder, completed,
                                    doneSeen.get(), sawByte.get(), lastByteNanos.get(), payloadCount.get(),
                                    outputChars.get(), thinkingChars.get());
                        }
                        if (idleTimeout && completed) {
                            return closing;
                        }
                        return Flux.fromIterable(UpstreamFailures.errorEvents(error, decoder, doneSent));
                    }))
                    // 客户端取消：下游已断开，无法再投递事件，只能标记并让 Reactor 释放上游连接
                    .doOnCancel(() -> doneSent.set(true))
                    // 最终兜底：任何路径都没发过 done 时补一个，杜绝「流结束了但前端还在 Loading」
                    .concatWith(Flux.defer(() -> {
                        if (doneSent.get()) {
                            return Flux.empty();
                        }
                        doneSent.set(true);
                        return Flux.just(decoder.doneEvent());
                    }));
        });
    }

    /**
     * 空闲超时的排查日志。只输出计数、短类型与耗时，禁止输出正文 / 请求头 / Key。
     *
     * <p>没有这条日志时，线上只能看到「模型流式响应超时」，无法判断是首字未到、停在正文中、
     * 还是结束信号其实已到却被误判；这也是本次手测最难定性的原因。
     *
     * @param streamLabel    供应商/模型短标签
     * @param error          空闲超时异常，携带实际生效的那一档阈值（未出正文 180s / 已出正文 60s）
     * @param decoder        当前解码器，用于读取最后一帧短类型与 completed 状态
     * @param completed      是否已收到可识别的结束信号（finish_reason / message_stop / [DONE]）
     * @param doneSeen       是否收到过 [DONE]
     * @param sawByte        本次流是否收到过任何字节
     * @param lastByteNanos  最后一次收到字节的时刻，未收到时为订阅时刻
     * @param payloadCount   已切出的完整 SSE 载荷数
     * @param outputChars    已产出的正文增量字符数
     * @param thinkingChars  已产出的思考增量字符数
     */
    private static void logIdleTimeout(String streamLabel, UpstreamIdleTimeoutException error,
                                       VendorStreamDecoder decoder, boolean completed, boolean doneSeen,
                                       boolean sawByte, long lastByteNanos, int payloadCount,
                                       long outputChars, long thinkingChars) {
        long sinceLastByteMs = Math.max(0L, (System.nanoTime() - lastByteNanos) / 1_000_000L);
        String lastFrame = safeFrameSummary(decoder);
        if (completed) {
            // 结束信号已到、只是连接不收尾：这是正常完成路径，用 info 避免误报成故障
            log.info("模型流式空闲超时但结束信号已到，按完成收尾 label={} timeoutMs={} payloads={} lastFrame={} "
                            + "doneSeen={} sinceLastByteMs={} outputChars={} thinkingChars={}",
                    streamLabel, error.timeout().toMillis(), payloadCount, lastFrame, doneSeen,
                    sinceLastByteMs, outputChars, thinkingChars);
            return;
        }
        log.warn("模型流式空闲超时 label={} timeoutMs={} payloads={} lastFrame={} completed=false doneSeen={} "
                        + "sawByte={} sinceLastByteMs={} outputChars={} thinkingChars={}",
                streamLabel, error.timeout().toMillis(), payloadCount, lastFrame, doneSeen, sawByte,
                sinceLastByteMs, outputChars, thinkingChars);
    }

    /**
     * @return 最后一帧短类型；解码器诊断方法异常时退化为 unknown，不能影响收尾
     */
    private static String safeFrameSummary(VendorStreamDecoder decoder) {
        try {
            String summary = decoder.lastFrameSummary();
            return summary == null || summary.isBlank() ? "none" : summary;
        } catch (RuntimeException ex) {
            return "unknown";
        }
    }

    /**
     * @param text 事件正文，可空
     * @return 字符数；空文本为 0
     */
    private static int lengthOf(String text) {
        return text == null ? 0 : text.length();
    }

    /**
     * 解码器工厂。用函数式接口而不是直接传实例，强制「每条订阅新建一个」这一约束。
     * 所属域：runtime（模型出站 ACL 的实现细节）。
     */
    @FunctionalInterface
    interface DecoderFactory {

        /**
         * @return 新建的解码器；不得返回共享实例
         */
        VendorStreamDecoder create();
    }
}
