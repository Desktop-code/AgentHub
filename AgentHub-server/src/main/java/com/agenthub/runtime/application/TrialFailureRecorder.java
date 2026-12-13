package com.agenthub.runtime.application;

import com.agenthub.runtime.api.dto.EventResp;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.service.CauseDigest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 运行失败时的「已产出过程补写」。所属域：runtime（会话运行）。
 *
 * <p>为什么需要：思考、路由、参与者、工具与正文增量只在 SSE 与内存快照里，
 * 整轮落库要等 {@code appendRouterSegments} 成功返回才发生。方案规划 / 成员执行失败时
 * 异常会直接穿出 {@code router.execute}，入口块（含思考与交接正文）和方案块（含失败说明）
 * 都只存在于刚刚断掉的直播里；刷新后库里只剩一条 ERROR，中栏停在入口卡上。
 *
 * <p>本类只做一件事：失败上抛前，把内存快照里已经推给页面的过程按原顺序补落库。
 * 不重算、不补造、不改写任何正文；ERROR 仍由调用方统一写一条，避免两处各写一份。
 *
 * <p>停等落库前也复用同一份补写（{@link #persistBeforePause}）：停等同样不会走到整轮成功落库，
 * 不补的话首次上场、交回、复检那些访次只在直播出现过，刷新回放就只剩停等那一步。
 * 两处唯一差别是 CHOICE 由停等落库按等待态单独写。
 *
 * <p>必须保持不变的口径：
 * <ul>
 *   <li>用户已停止时不做：取消有 {@link TrialCancellationRecorder} 的封口口径，重复补写会出两份；</li>
 *   <li>USER / VISION / PREPROCESS 在本轮开头已落库，跳过；ERROR 交给调用方；</li>
 *   <li>PLAN / STEP 若已由计划旁路落库，整类跳过，避免刷新后出现两张计划卡；</li>
 *   <li>其余事件按「类型 + 摘要 + 正文」去重，同序号重排成新的连续序号；</li>
 *   <li>任何异常只记日志、不外抛：补写失败最多回放少一段过程，不能盖住原始失败。</li>
 * </ul>
 */
public class TrialFailureRecorder {

    private static final Logger log = LoggerFactory.getLogger(TrialFailureRecorder.class);

    /** 进行中一轮的内存快照。 */
    private final TrialLiveBuffer live;

    /** 已落库事件：取下一序号，并用于判断本会话是否已有本轮事件。 */
    private final RunEventRepository events;

    /** 事件写入器：与执行线程同一套脱敏 / 截断口径。 */
    private final TrialEventWriter writer;

    /**
     * @param live   内存快照
     * @param events 已落库事件仓储
     * @param writer 事件写入器
     */
    public TrialFailureRecorder(TrialLiveBuffer live, RunEventRepository events, TrialEventWriter writer) {
        this.live = live;
        this.events = events;
        this.writer = writer;
    }

    /**
     * 把本轮已经推给页面的过程补落库，供失败响应与刷新回放读到。
     *
     * <p>调用时机：{@code TrialRunAppService#run} 捕获执行异常、写完计划帧之后、重新抛出之前。
     * 此时库里的「本轮已写事件」只有入口 USER（以及可能已落的 PLAN / STEP），
     * 快照里的参与者 / 思考 / 路由 / 工具 / 正文都还没落库。
     *
     * @param sessionId 会话主键
     * @param written   本轮已写事件；本方法会把新写的也追加进去，供失败响应返回
     * @return 推进后的下一条序号；没有可补写时返回当前 {@code nextSeq}
     */
    public int persistPartial(long sessionId, List<RunEvent> written) {
        return persist(sessionId, written, false);
    }

    /**
     * 停等落库前的过程补写：与失败补写同一口径，但 CHOICE 不在这里写。
     *
     * <p>为什么单独放一条入口：停等落库（{@code MaReplyResumer#pauseRun}）要用
     * {@code TrialTimelineWriter#choice} 写带「等待中」标记的选项事件，还要排在
     * 已写成员之后；这里若顺手把快照里的 choice 也写掉，库里会多一条没有等待态的重复卡。
     * 其余口径完全复用：本轮各访次的思考 / 路由 / 工具 / 正文都按直播顺序落库，
     * 刷新回放才不会只剩停等那一两步，也才不会把首次上场那段整段丢掉。
     *
     * @param sessionId 会话主键
     * @param written   本轮已写事件；本方法会把新写的也追加进去
     * @return 推进后的下一条序号
     */
    public int persistBeforePause(long sessionId, List<RunEvent> written) {
        return persist(sessionId, written, true);
    }

    /**
     * 补写实现：失败与停等共用，只有「是否连 CHOICE 一起写」不同。
     *
     * @param sessionId 会话主键
     * @param written   本轮已写事件
     * @param skipChoice true 表示 CHOICE 交给调用方按等待态单独写
     * @return 推进后的下一条序号
     */
    private int persist(long sessionId, List<RunEvent> written, boolean skipChoice) {
        int next = events.nextSeq(sessionId);
        if (live.cancelled(sessionId)) {
            return next;
        }
        try {
            List<EventResp> snapshot = live.snapshot(sessionId);
            if (snapshot.isEmpty()) {
                return next;
            }
            /*
             * 只按「补写开始前已经落库过几次」计数。参与者归属帧会被合法地重复写
             * （A → B → A 的切换正文相同），不能像正文那样按内容去重，
             * 否则回放会丢掉后一次切换，把 B 的正文挂回 A。
             */
            Map<String, Integer> preWritten = new HashMap<>();
            boolean planWritten = false;
            boolean stepWritten = false;
            if (written != null) {
                for (RunEvent row : written) {
                    if (row == null) {
                        continue;
                    }
                    String rowKey = eventKey(row.getEventType(), row.getContentText(), row.getSummary());
                    preWritten.merge(rowKey, 1, Integer::sum);
                    String code = row.getEventType() == null ? "" : row.getEventType().trim().toLowerCase();
                    if ("plan".equals(code)) {
                        planWritten = true;
                    } else if ("step".equals(code)) {
                        stepWritten = true;
                    }
                }
            }
            /*
             * 同一条事件在快照里被写了两次：只留一次。这里只比较「上一帧有效事件」，
             * 不能维护整轮 seen 集合——后来的同文内容是新的一段，正文相同也必须补写，
             * 否则刷新回放会比直播少一段。
             */
            String previousKey = null;
            for (EventResp item : snapshot) {
                String type = item.getEventType();
                if (isTurnStartType(type) || isError(type)) {
                    continue;
                }
                String code = type == null ? "" : type.trim().toLowerCase();
                // 停等落库自己会写带等待态的 CHOICE，快照里这一帧只是直播副本
                if (skipChoice && "choice".equals(code)) {
                    continue;
                }
                // 计划帧已由 MaRoundPlanJournal 落过：快照里的同批帧只是直播副本，不能再写一遍
                if (("plan".equals(code) && planWritten) || ("step".equals(code) && stepWritten)) {
                    continue;
                }
                String key = eventKey(type, item.getContentText(), item.getSummary());
                // 归属帧允许重复：只跳过补写前真正落过库的同键事件
                if ("participant".equals(code) && preWritten.getOrDefault(key, 0) <= 0) {
                    next = appendEvent(sessionId, written, next, type, item);
                    previousKey = key;
                    continue;
                }
                int already = preWritten.getOrDefault(key, 0);
                if (already > 0) {
                    // 这一条对应的那一次已经落库：消耗一次计数，不重复写
                    preWritten.put(key, already - 1);
                    previousKey = key;
                    continue;
                }
                if (key.equals(previousKey)) {
                    // 快照里紧挨着的同一条事件写了两次：只留第一次
                    continue;
                }
                next = appendEvent(sessionId, written, next, type, item);
                previousKey = key;
            }
            return next;
        } catch (RuntimeException ex) {
            // 补写失败不能反噬主链路：原始失败仍要原样上抛，最多回放少一段过程
            log.warn("失败后补写已产出过程失败 sessionId={} type={} cause={}",
                    sessionId, ex.getClass().getSimpleName(), CauseDigest.of(ex));
            return events.nextSeq(sessionId);
        }
    }

    /**
     * 按快照项写一条事件；未知类型不写，序号不前进。
     *
     * @param sessionId 会话主键
     * @param written   已写事件收集器
     * @param next      下一条序号
     * @param type      事件类型串码
     * @param item      直播快照项
     * @return 推进后的下一条序号
     */
    private int appendEvent(long sessionId, List<RunEvent> written, int next, String type, EventResp item) {
        EventType kind = eventTypeOf(type);
        if (kind == null) {
            return next;
        }
        written.add(writer.append(sessionId, next, kind,
                item.getSummary(), item.getContentText(), null, null));
        return next + 1;
    }

    /** 本轮开头已经落库的事件：快照里重复出现时跳过。 */
    private static boolean isTurnStartType(String type) {        String code = type == null ? "" : type.trim().toLowerCase();
        return "user".equals(code) || "vision".equals(code) || "preprocess".equals(code);
    }

    /** 失败终态只由调用方的 fail() 写一条，补写不再重复。 */
    private static boolean isError(String type) {
        return type != null && "error".equalsIgnoreCase(type.trim());
    }

    /** 事件串码 → 枚举；未知类型不补写。 */
    private static EventType eventTypeOf(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        for (EventType type : EventType.values()) {
            if (type.code().equalsIgnoreCase(code.trim())) {
                return type;
            }
        }
        return null;
    }

    /**
     * 去重键：避免与执行线程已经落过的同一事件重复。
     *
     * <p>不能一律拼摘要：续跑成功轮里，成员回合由 {@code appendRouterSegments} 落库，
     * 思考 / 路由的 summary 是 null，工具 summary 只存调用行；而内存快照的 summary
     * 是截断后的人话摘要。若把 summary 放进键，同一段过程会被补写两遍。
     *
     * <p>工具正文还要容忍结果裁剪：落库时结果可能被 {@code ToolResultClipper} 截短，
     * 快照里是原文；按「调用行 + 结果前缀」比较，既不会重写，也不会把真正的两次调用误合并。
     *
     * @param type    事件类型串码
     * @param content 正文
     * @param summary 摘要
     * @return 去重键
     */
    private static String eventKey(String type, String content, String summary) {
        String code = type == null ? "" : type.trim().toLowerCase();
        String body = content == null ? "" : content;
        if ("reasoning".equals(code) || "route".equals(code) || "assistant".equals(code)) {
            // 这三种的摘要都是正文派生 / 为空，正文才是同一份事实
            return code + "|" + body;
        }
        if ("tool".equals(code)) {
            // 首行是调用行；空行后是结果。结果只比前缀，兼容落库裁剪
            int split = body.indexOf("\n\n");
            if (split < 0) {
                return code + "|" + body;
            }
            String result = body.substring(split + 2);
            int prefix = Math.min(result.length(), 160);
            return code + "|" + body.substring(0, split) + "|" + result.substring(0, prefix);
        }
        return code + "|" + body + "|" + (summary == null ? "" : summary);
    }
}
