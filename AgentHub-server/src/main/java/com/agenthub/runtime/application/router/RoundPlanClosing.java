package com.agenthub.runtime.application.router;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPlanCursor;
import com.agenthub.runtime.domain.model.MaPlanMember;
import com.agenthub.runtime.domain.model.MaRoundPlan;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.TrialTurn;
import com.agenthub.runtime.domain.service.TrialProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本轮计划成功收口的平台汇总。所属域：runtime（路由后串行）。
 *
 * <p>职责：首跑与停等续跑共用这一处，把名单上的结构化结论、闸门展示句和本轮文件指针
 * 拼成一张方案收口。不调模型，不读思考、工具轨迹或全文，不新建表，也不另造事件类型。
 *
 * <p>关键约束：
 * <ul>
 *   <li>只有计划光标为 DONE，且闸门全部「通过：」或（没有闸门时）最后一位已交付，才出这一张；
 *       失败、取消、停等、用户中断和「先停在这里」都不出；</li>
 *   <li>同一请求、同一计划只出一次：第二次调用不再推直播，也不再记一份；</li>
 *   <li>产物只留文件名、大小和写出者，下载仍走原来的 FILE 事件，这里不复制文件内容；</li>
 *   <li>只汇总当前这一层名单。别的参与者名下的文件（嵌套方案）不卷进来。</li>
 * </ul>
 *
 * <p>正文顺序复用 {@link PlanLaneLayout} 的线路划分：真两路时按「线路 1 → 线路 2」逐路写，
 * 组内按该路依赖顺序；单线 / 旧计划 / 达不到门槛的扇出仍按名单顺序平铺。
 * 结构信息（各线路与其中成员的名称、结论）写进同一份 JSON，前端据此分组和加粗；
 * {@code text} 仍保留一份按新顺序排好的纯文本，供检索或旧读取路径使用。
 *
 * <p>方案开关打开且综述成功时，{@link #attachModelSummary} 会把这次调用自己的思考
 * 与综述正文补进同一份 JSON；前端据此把卡片改成「模型思考 → 综述正文 → 产物」，
 * 不再渲染按环节拼接的平台正文。平台字段仍保留，模型不可用时原样降级。
 *
 * <p>直播时机跟模型综述开关走，不按某一轮或某一张卡单独处理：
 * 开关关着时，组装完立刻推平台拼接；开关打开时先不推，等综述返回后再推最终一份。
 * 综述成功时这一份就是「模型思考 → 综述正文 → 产物」；失败或模型不可用再推平台拼接。
 * 落库由调用方把 {@link #drain()} 交给时间线，槽位里始终只有最终那一份，
 * 刷新和回放读到的与直播终态是同一份 JSON。
 */
public final class RoundPlanClosing {

    private static final Logger log = LoggerFactory.getLogger(RoundPlanClosing.class);

    /** 收口身份前缀。前端靠它认这张卡，不依赖助手帧上是否带了种类。 */
    public static final String PARTICIPANT_PREFIX = "ma-close-";

    /** 没有任何结论、也没有任何检查句时的短收口。不是失败，也不写成通过。 */
    static final String DONE_LINE = "本轮已完成。";

    /**
     * 闸门展示句的通过前缀，与 {@code MaGateResult.displayLine()} 同一句式。
     * 「不通过：」不会被当成通过。
     */
    static final String PASS_PREFIX = "通过：";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 本请求待落库的收口。drain 取走后列表空了，但同一计划不能再出第二次。 */
    private static final ThreadLocal<List<Document>> OPEN = new ThreadLocal<>();

    /** 本请求已经出过的 planId。drain 不清它，请求结束才清，保证同一轮只出一次。 */
    private static final ThreadLocal<Set<String>> SEEN = new ThreadLocal<>();

    /**
     * 本请求已经推到直播的 planId。
     * 开关打开时收口先记在槽位里、不进这个集合，综述有了结果再补推最终一份。
     */
    private static final ThreadLocal<Set<String>> LIVE = new ThreadLocal<>();

    private RoundPlanClosing() {
    }

    /**
     * 一份可落库的收口。正文与产物指针在同一份 JSON 里，不另存文件。
     *
     * @param planId         本轮计划 id
     * @param schemeName     方案展示名（真实名称）
     * @param depth          嵌套层级
     * @param text           给人看的纯文本
     * @param bodyJson       落库 / 直播共用的 JSON
     * @param participantId  收口身份 id（{@code ma-close-} + planId）
     * @param artifacts      产物指针；与 JSON 内列表同一份
     */
    public record Document(String planId, String schemeName, int depth, String text, String bodyJson,
                           String participantId, List<FileRef> artifacts) {
    }

    /**
     * 指向一条已有 FILE 事件的指针。没有文件字节，也没有下载地址。
     *
     * @param fileName        相对工作区的文件名
     * @param size            字节数
     * @param participantId   写出者 id
     * @param participantName 写出者展示名
     */
    public record FileRef(String fileName, long size, String participantId, String participantName) {

        /** 空名归一成空串，避免清单上出现 null。 */
        public FileRef {
            fileName = fileName == null ? "" : fileName;
            participantId = participantId == null ? "" : participantId;
            participantName = participantName == null ? "" : participantName;
        }
    }

    /**
     * 汇总卡内的一条展示线路。
     *
     * @param label   线路标题（如「线路 1」）；平铺 / 单线时为空串，前端不画标题
     * @param members 本线路成员，已按该路依赖顺序排好
     */
    private record ClosingLane(String label, List<MemberInput> members) {

        /** 空成员归一，避免下游对 null 做分支。 */
        private ClosingLane {
            label = label == null ? "" : label;
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    /**
     * 组装用的一位成员。结论只来自结构化字段。
     *
     * @param key           路由键
     * @param name          展示名
     * @param gate          是否检查 / 验收 / 评审 / 测试
     * @param askOnly       是否只负责询问
     * @param delivered     这一位是否交出了回合
     * @param failed        是否失败（没有回合且不是跳过）
     * @param skipped       是否被上限跳过
     * @param conclusion    结构化结论或闸门展示句；没有则空串
     * @param participantId 该成员身份 id
     * @param files         该成员本轮文件指针
     */
    public record MemberInput(String key, String name, boolean gate, boolean askOnly, boolean delivered,
                              boolean failed, boolean skipped, String conclusion, String participantId,
                              List<FileRef> files) {

        /** 空字段归一，文件列表冻结，避免调用方事后改清单。 */
        public MemberInput {
            key = key == null ? "" : key.trim();
            name = name == null ? "" : name.trim();
            conclusion = conclusion == null ? "" : conclusion.trim();
            participantId = participantId == null ? "" : participantId.trim();
            files = files == null ? List.of() : List.copyOf(files);
        }

        /**
         * 用计划名单上锁定的角色和展示名盖住执行时的临时判断。
         *
         * <p>续跑时名单角色是停等当时锁下的那一份；候选后来改名不能把检查说成交付。
         *
         * @param roster 计划成员
         * @return 对齐后的输入
         */
        MemberInput align(MaPlanMember roster) {
            boolean gateRole = roster != null && MaPlanMember.ROLE_GATE.equals(roster.role());
            String title = roster == null || roster.title().isBlank() ? name : roster.title();
            return new MemberInput(key, title, gateRole, gateRole ? false : askOnly, delivered, failed, skipped,
                    conclusion, participantId, files);
        }
    }

    /**
     * 本请求开始时换一份空名单。上一请求没清干净的收口不会被带进这一轮。
     */
    public static void beginRequest() {
        OPEN.set(new ArrayList<>());
        SEEN.set(new HashSet<>());
        LIVE.set(new HashSet<>());
    }

    /**
     * 取走本请求已收口的文档，并清空槽位。没有则返回空列表。
     *
     * @return 本请求的收口；调用后槽位为空
     */
    public static List<Document> drain() {
        List<Document> list = OPEN.get();
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<Document> copy = List.copyOf(list);
        list.clear();
        return copy;
    }

    /**
     * 请求结束时拆掉槽位。池线程复用不会把上一轮的收口带到下一轮。
     */
    public static void clearRequest() {
        OPEN.remove();
        SEEN.remove();
        LIVE.remove();
    }

    /**
     * 按当前计划状态决定是否收口。允许时记入本请求并立刻推直播；同一计划再调直接跳过。
     *
     * <p>模型综述开关关着时走这一条：平台拼接就是最终卡，不必等综述。
     *
     * @param tracker    本轮计划；没有计划时不收口
     * @param schemeName 方案展示名；空则退回「方案」
     * @param members    按名单顺序排好的成员输入
     * @param progress   直播出口；可空（单测 / 非直播）
     * @return 新收口；未允许或本计划已经出过时为空
     */
    public static Document emit(SchemeRoundPlanTracker tracker, String schemeName, List<MemberInput> members,
                                TrialProgress progress) {
        return emit(tracker, schemeName, members, progress, true);
    }

    /**
     * 按当前计划状态决定是否收口。同一计划再调直接跳过。
     *
     * <p>{@code publishLive=false} 只组装并记入待落库槽，不推页面。模型综述开关打开时用这个：
     * 等综述返回后，成功由 {@link #attachModelSummary} 推最终那一张，失败由 {@link #publishHeld}
     * 再把平台拼接推出去。开关关着时必须传 true，避免为了等一场不会发生的综述而推迟。
     *
     * @param tracker     本轮计划；没有计划时不收口
     * @param schemeName  方案展示名；空则退回「方案」
     * @param members     按名单顺序排好的成员输入
     * @param progress    直播出口；可空（单测 / 非直播）
     * @param publishLive 是否立刻推直播
     * @return 新收口；未允许或本计划已经出过时为空
     */
    public static Document emit(SchemeRoundPlanTracker tracker, String schemeName, List<MemberInput> members,
                                TrialProgress progress, boolean publishLive) {
        if (tracker == null || tracker.plan() == null || tracker.planId() == null || tracker.planId().isBlank()) {
            return null;
        }
        MaPlanCursor cursor = tracker.plan().cursor();
        String state = cursor == null ? "" : cursor.state();
        List<MemberInput> roster = members == null ? List.of() : members;
        if (!allow(state, roster)) {
            return null;
        }
        String name = schemeNameOf(schemeName);
        List<ClosingLane> lanes = lanesOf(tracker.plan(), roster);
        // 正文与产物都按线路顺序排：真两路时同路成员连续，不再按名单穿插
        List<MemberInput> ordered = flatten(lanes);
        String text = textOf(ordered);
        List<FileRef> artifacts = artifactsOf(ordered);
        String planId = tracker.planId().trim();
        String participantId = PARTICIPANT_PREFIX + planId;
        Document doc = new Document(planId, name, Math.max(0, tracker.depth()), text,
                bodyJson(planId, text, lanes, artifacts), participantId, artifacts);
        // 先占位：同一计划第二次进来直接返回，不会把正文再推一遍
        if (!remember(doc)) {
            return null;
        }
        // 开关打开时先压住。页面要等综述结果，不能先看到平台拼接
        if (publishLive) {
            push(progress, doc);
        }
        return doc;
    }

    /**
     * 给本请求已出的收口补上「模型思考 + 综述正文」。
     *
     * <p>调用时机必须是 {@link #emit} 之后：平台汇总先形成，再请求综述，两者都挂回
     * 同一张卡（同一个 {@code ma-close-} 身份），不另起成员卡。
     * 落库槽位里的文档同步替换成带 {@code modelThinking} / {@code modelSummary} 的 JSON，
     * 刷新 / 回放读到的是这一份。
     *
     * <p>这张卡还没推过直播时（开关打开、先压住），这一次就是第一帧：直接推最终 JSON，
     * 不先撤一段页面上不存在的平台拼接。已经推过时才先撤再推，避免直播镜像拼成两段 JSON。
     *
     * <p>综述成功时前端不再渲染按环节拼接的平台正文，卡片顺序固定为
     * 「模型思考 → 综述正文 → 产物」；平台正文仍留在 JSON 里，作为降级与旧数据的兜底。
     * 综述为空 / 本请求没有这张收口时不改任何东西，返回 false（调用方再推平台拼接）。
     *
     * @param planId   本轮计划 id
     * @param summary  综述正文；空则不补
     * @param thinking 本次综述调用自己的思考；空则卡片不画思考折叠
     * @param progress 直播出口；可空（单测 / 非直播）
     * @return true 表示已补上并替换了待落库文档
     */
    public static boolean attachModelSummary(String planId, String summary, String thinking,
                                             TrialProgress progress) {
        String text = summary == null ? "" : summary.trim();
        String thought = thinking == null ? "" : thinking.trim();
        String id = planId == null ? "" : planId.trim();
        List<Document> list = OPEN.get();
        if (text.isEmpty() || id.isEmpty() || list == null || list.isEmpty()) {
            return false;
        }
        for (int index = 0; index < list.size(); index++) {
            Document doc = list.get(index);
            if (doc == null || !id.equals(doc.planId())) {
                continue;
            }
            String body = withModelSummary(doc.bodyJson(), text, thought);
            Document updated = new Document(doc.planId(), doc.schemeName(), doc.depth(), doc.text(), body,
                    doc.participantId(), doc.artifacts());
            list.set(index, updated);
            if (isLive(doc.planId())) {
                // 平台拼接已经在页面上：先撤再推，不能把两份 JSON 拼进同一条直播
                pushUpdate(progress, doc.bodyJson(), updated);
            } else {
                // 还没推过：第一帧就是带综述的最终卡
                push(progress, updated);
            }
            return true;
        }
        return false;
    }

    /**
     * 把还压着的平台收口推到直播。已经推过、或槽位里没有这张卡时什么都不做。
     *
     * <p>给综述失败、空回复、模型不可用用：这时最终卡就是平台拼接加产物，
     * 和开关关着时推出的是同一份。成功路径不要走这里，否则会把已经换上综述的卡再推一遍。
     *
     * @param planId   本轮计划 id
     * @param progress 直播出口；可空（单测 / 非直播）
     */
    public static void publishHeld(String planId, TrialProgress progress) {
        String id = planId == null ? "" : planId.trim();
        if (id.isEmpty() || isLive(id)) {
            return;
        }
        List<Document> list = OPEN.get();
        if (list == null) {
            return;
        }
        for (Document doc : list) {
            if (doc != null && id.equals(doc.planId())) {
                push(progress, doc);
                return;
            }
        }
    }

    /**
     * 在收口 JSON 上追加 {@code modelSummary} 与 {@code modelThinking}，其余字段原样保留。
     *
     * <p>平台拼接的 {@code text} / {@code lanes} / {@code artifacts} 不删：降级路径和旧读取
     * 路径仍要用它们；「成功时不再展示平台拼接」由前端按 {@code modelSummary} 是否存在决定。
     * 思考为空时不写该字段，前端因此不会出现空折叠。
     *
     * @param bodyJson 原收口 JSON
     * @param summary  综述正文
     * @param thinking 本次综述调用的思考；可空
     * @return 新 JSON；原串不可解析时退回原串（宁可没有综述，也不破坏平台正文）
     */
    static String withModelSummary(String bodyJson, String summary, String thinking) {
        try {
            ObjectNode root = (ObjectNode) JSON.readTree(bodyJson);
            if (root == null) {
                return bodyJson;
            }
            root.put("modelSummary", summary);
            if (thinking != null && !thinking.isBlank()) {
                root.put("modelThinking", thinking);
            }
            return root.toString();
        } catch (Exception ex) {
            log.warn("收口 JSON 追加综述失败，保留平台汇总原样 type={}", ex.getClass().getSimpleName());
            return bodyJson;
        }
    }

    /**
     * 同一张收口卡上的综述更新：先摘掉旧的一份，再推新的，不重新 begin（避免「参与者 begin 撞车」告警）。
     *
     * <p>正文仍走当前归属；先显式声明归属，确保并行 / 续跑后这段附加文字不会落到别人卡上。
     * 推送失败不回滚已经替换的待落库文档。
     *
     * <p>为什么要先摘：同一参与者再推一段 JSON 会在直播镜像里拼成 {@code {...}{...}}。
     * 刷新 / 续跑读这份镜像时尾部不是合法 JSON，综述正文与思考会一起丢掉
     * （看起来就是「正文有、思考折叠没有」）。摘掉后只留最新一份，直播与回放同源。
     *
     * @param progress     直播出口；可空
     * @param previousBody 上一次推出去的收口 JSON；空则只追加
     * @param doc          已带综述的收口
     */
    private static void pushUpdate(TrialProgress progress, String previousBody, Document doc) {
        if (progress == null) {
            return;
        }
        try {
            progress.attributeParticipant(doc.participantId());
            /*
             * 摘旧推新：两份正文同一张卡，留最新的一份即可；摘不到时（体积被截断）仍追加，前端按最后一份解析。
             * 撤回单独兜住异常：它失败最多退回「追加两份」，不能让新的一份也推不出去。
             */
            try {
                if (previousBody != null && !previousBody.isBlank() && !previousBody.equals(doc.bodyJson())) {
                    progress.assistantRetracted(previousBody);
                }
            } catch (RuntimeException ex) {
                log.warn("方案收口综述旧正文撤回失败 planId={} type={}", doc.planId(), ex.getClass().getSimpleName());
            }
            progress.assistant(doc.bodyJson());
        } catch (RuntimeException ex) {
            // 直播失败不推翻已成功的收口；刷新后仍从落库 JSON 读到综述
            log.warn("方案收口综述直播推送失败 planId={} type={}", doc.planId(), ex.getClass().getSimpleName());
        }
    }

    /**
     * 首跑：按计划名单取每位最后一次回合。补课 / 复检后只认最后一次。
     *
     * @param roster   本轮计划名单（顺序即展示顺序）
     * @param outcomes 已经跑完的回合；可空
     * @return 对齐名单的成员输入
     */
    public static List<MemberInput> fromIntents(List<RoutedIntent> roster, List<ChildOutcome> outcomes) {
        Map<String, ChildOutcome> latest = new LinkedHashMap<>();
        if (outcomes != null) {
            for (ChildOutcome outcome : outcomes) {
                String key = routeKey(outcome == null ? null : outcome.intent());
                if (!key.isEmpty()) {
                    latest.put(key, outcome);
                }
            }
        }
        List<MemberInput> ordered = new ArrayList<>();
        if (roster != null) {
            for (RoutedIntent intent : roster) {
                String key = routeKey(intent);
                if (key.isEmpty()) {
                    continue;
                }
                ordered.add(fromIntent(intent, latest.get(key)));
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * 续跑：已完成成员在前，本段新回合覆盖同键。停住又重跑的那一位以新回合为准。
     *
     * @param roster 计划名单（含已完成与本段）
     * @param byKey  当前候选，用来认询问 / 检查；可空
     * @param prior  快照里已经跑完的成员（含已答复、不再重跑的询问者）
     * @param fresh  本段新跑完的回合
     * @return 对齐名单的成员输入
     */
    public static List<MemberInput> fromResume(List<MaPlanMember> roster, Map<String, Candidate> byKey,
                                               List<MaPauseMember> prior, List<ChildOutcome> fresh) {
        Map<String, MemberInput> byRoute = new LinkedHashMap<>();
        if (prior != null) {
            for (MaPauseMember member : prior) {
                MemberInput input = fromPause(member, byKey);
                if (input != null) {
                    byRoute.put(input.key(), input);
                }
            }
        }
        if (fresh != null) {
            for (ChildOutcome outcome : fresh) {
                MemberInput input = fromOutcome(outcome, byKey);
                if (input != null) {
                    byRoute.put(input.key(), input);
                }
            }
        }
        List<MemberInput> ordered = new ArrayList<>();
        if (roster != null) {
            for (MaPlanMember member : roster) {
                if (member == null || member.key().isEmpty()) {
                    continue;
                }
                MemberInput found = byRoute.get(member.key());
                ordered.add(found == null ? missing(member) : found.align(member));
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * 是否允许出收口。光标不是 DONE、有人失败、闸门不是「通过：」、或没有闸门但最后一位没交付，都不出。
     *
     * @param cursorState 计划光标状态
     * @param members     名单顺序的成员
     * @return true 表示可以出这一张
     */
    static boolean allow(String cursorState, List<MemberInput> members) {
        if (!MaPlanCursor.STATE_DONE.equals(cursorState) || members == null || members.isEmpty()) {
            return false;
        }
        boolean anyGate = false;
        boolean allGatesPass = true;
        MemberInput last = null;
        for (MemberInput member : members) {
            if (member == null) {
                continue;
            }
            if (member.failed()) {
                return false;
            }
            last = member;
            if (!member.gate()) {
                continue;
            }
            anyGate = true;
            if (!member.conclusion().startsWith(PASS_PREFIX)) {
                allGatesPass = false;
            }
        }
        if (last == null) {
            return false;
        }
        // 有检查时必须每一道都是「通过：」；没有检查时，名单最后一位要已经交付
        if (anyGate) {
            return allGatesPass;
        }
        return last.delivered() && !last.skipped();
    }

    /**
     * 按名单顺序逐人拼正文：凡是有结构化结论的都写一行，检查句留在它自己的位置。
     *
     * <p>为什么不再分「交付段 + 检查段」：点评 / 说明这类成员排在检查之后，
     * 分段组装会把它们漏掉或提前；按名单走一遍，顺序与成员上场顺序一致，
     * 检查之后的点评仍在末尾。询问与没有结论的成员不写，两段都空时用短收口。
     *
     * @param members 名单顺序的成员
     * @return 纯文本
     */
    static String textOf(List<MemberInput> members) {
        StringBuilder out = new StringBuilder();
        if (members != null) {
            for (MemberInput member : members) {
                // 询问只确认不交付，没有结论的成员也不写；检查句与其它结论一样按位次写入
                if (!writesLine(member)) {
                    continue;
                }
                appendLine(out, member);
            }
        }
        return out.isEmpty() ? DONE_LINE : out.toString();
    }

    private static void appendLine(StringBuilder target, MemberInput member) {
        if (!target.isEmpty()) {
            target.append('\n');
        }
        target.append(displayNameOf(member)).append('：').append(member.conclusion());
    }

    /**
     * 按本轮计划把成员分到展示线路。
     *
     * <p>线路规则来自 {@link PlanLaneLayout}（与前端中栏 / 计划卡同一门槛、同一算法），
     * 这里只负责把成员输入对上计划成员并按线路顺序排好，不另写一套分路。
     * 真两路时写「线路 N」标题；单线 / 旧计划 / 达不到门槛的扇出只有一条平铺，不写标题。
     *
     * <p>空线路不露出标题：某条线路没有任何可展示结论时，整张卡退回名单顺序平铺，
     * 免得只剩「线路 2」这种孤零零的标题。成员本身不丢，产物仍按他们的顺序收集。
     *
     * @param plan    本轮计划（取 dependencyDispatch / dependsOn / 成员顺序）；可空
     * @param members 名单顺序的成员输入
     * @return 展示线路；永远非空（计划为空时是一段按名单顺序的平铺）
     */
    static List<ClosingLane> lanesOf(MaRoundPlan plan, List<MemberInput> members) {
        List<MemberInput> roster = members == null ? List.of() : members;
        Map<String, MemberInput> byKey = new LinkedHashMap<>();
        for (MemberInput member : roster) {
            if (member == null || member.key().isEmpty() || byKey.containsKey(member.key())) {
                continue;
            }
            byKey.put(member.key(), member);
        }
        List<PlanLaneLayout.Lane> layout = PlanLaneLayout.of(plan);
        List<ClosingLane> grouped = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        for (PlanLaneLayout.Lane lane : layout) {
            List<MemberInput> laneMembers = new ArrayList<>();
            for (MaPlanMember planMember : lane.members()) {
                MemberInput input = byKey.get(planMember.key());
                if (input != null && placed.add(planMember.key())) {
                    laneMembers.add(input);
                }
            }
            // 真两路才写标题；平铺时留空串，前端据此不出线路名
            String label = layout.size() >= 2 ? "线路 " + (lane.index() + 1) : "";
            grouped.add(new ClosingLane(label, laneMembers));
        }
        // 计划里认不出的成员（续跑快照多带的人 / 脏数据）兜底放最后，绝不丢
        List<MemberInput> leftovers = new ArrayList<>();
        for (MemberInput member : roster) {
            if (member == null) {
                continue;
            }
            if (member.key().isEmpty() || !placed.contains(member.key())) {
                leftovers.add(member);
            }
        }
        if (!leftovers.isEmpty()) {
            grouped.add(new ClosingLane("", leftovers));
        }
        // 至少两条线路真有结论才按线路展示；否则整张卡退回名单顺序，不留空标题
        long withConclusion = grouped.stream().filter(RoundPlanClosing::hasConclusionLine).count();
        if (layout.size() < 2 || withConclusion < 2) {
            return List.of(new ClosingLane("", roster));
        }
        return List.copyOf(grouped);
    }

    /**
     * 按展示线路铺平成员：组顺序 → 组内顺序。正文与产物清单都读这一份顺序。
     *
     * @param lanes 展示线路
     * @return 平铺后的成员（含只看询问、没有结论的成员；由各自的组装步骤再过滤）
     */
    private static List<MemberInput> flatten(List<ClosingLane> lanes) {
        List<MemberInput> ordered = new ArrayList<>();
        if (lanes != null) {
            for (ClosingLane lane : lanes) {
                ordered.addAll(lane.members());
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * 这条线路上是否有人会写出正文行。询问与没有结论的成员不占行，不能因为他们在就露出空线路。
     *
     * @param lane 展示线路
     * @return true 表示本线路至少有一行正文
     */
    private static boolean hasConclusionLine(ClosingLane lane) {
        for (MemberInput member : lane.members()) {
            if (writesLine(member)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该成员是否会在汇总正文里占一行：只看询问与空结论两个排除项，与 {@link #textOf} 同一口径。
     *
     * @param member 成员输入；可空
     * @return true 表示有结构化结论可写
     */
    private static boolean writesLine(MemberInput member) {
        return member != null && !member.conclusion().isEmpty() && !member.askOnly();
    }

    private static MemberInput fromIntent(RoutedIntent intent, ChildOutcome outcome) {
        Candidate candidate = intent.candidate();
        String key = routeKey(intent);
        boolean gate = SchemePlanRoster.isGate(candidate);
        boolean askOnly = !gate && SchemePlanRoster.isAskOnly(candidate);
        return memberOf(key, nameOf(candidate, key), gate, askOnly, outcome);
    }

    private static MemberInput fromOutcome(ChildOutcome outcome, Map<String, Candidate> byKey) {
        if (outcome == null) {
            return null;
        }
        String key = routeKey(outcome.intent());
        if (key.isEmpty()) {
            return null;
        }
        Candidate candidate = candidateOf(byKey, key, outcome.intent());
        boolean gate = SchemePlanRoster.isGate(candidate);
        boolean askOnly = !gate && SchemePlanRoster.isAskOnly(candidate);
        String name = outcome.participant() == null ? "" : outcome.participant().name();
        if (name == null || name.isBlank()) {
            name = nameOf(candidate, key);
        }
        return memberOf(key, name, gate, askOnly, outcome);
    }

    private static MemberInput fromPause(MaPauseMember member, Map<String, Candidate> byKey) {
        if (member == null) {
            return null;
        }
        String key = member.getRouteKey() == null ? "" : member.getRouteKey().trim();
        if (key.isEmpty()) {
            return null;
        }
        Candidate candidate = byKey == null ? null : byKey.get(key);
        boolean gate = SchemePlanRoster.isGate(candidate);
        boolean askOnly = !gate && SchemePlanRoster.isAskOnly(candidate);
        boolean skipped = member.isSkipped();
        boolean failed = !skipped && (member.isFailed() || member.getTurn() == null);
        boolean delivered = !skipped && !failed && member.getTurn() != null;
        String pid = member.getParticipantId() == null ? "" : member.getParticipantId().trim();
        String name = member.getParticipantName();
        if (name == null || name.isBlank()) {
            name = nameOf(candidate, key);
        }
        String conclusion = member.getTurn() == null || member.getTurn().getMemberConclusion() == null
                ? "" : member.getTurn().getMemberConclusion();
        return new MemberInput(key, name, gate, askOnly, delivered, failed, skipped, conclusion, pid,
                filesOf(member.getTurn(), pid, name));
    }

    private static MemberInput memberOf(String key, String name, boolean gate, boolean askOnly, ChildOutcome outcome) {
        boolean skipped = outcome != null && outcome.skipped();
        boolean failed = outcome != null && !skipped && outcome.turn() == null;
        boolean delivered = outcome != null && !skipped && !failed && outcome.turn() != null;
        ParticipantView who = outcome == null ? null : outcome.participant();
        String pid = who == null || who.id() == null ? "" : who.id().trim();
        String shown = who == null || who.name() == null || who.name().isBlank() ? name : who.name().trim();
        String conclusion = "";
        TrialTurn turn = outcome == null ? null : outcome.turn();
        if (turn != null && turn.getMemberConclusion() != null) {
            conclusion = turn.getMemberConclusion();
        }
        return new MemberInput(key, shown, gate, askOnly, delivered, failed, skipped, conclusion, pid,
                filesOf(turn, pid, shown));
    }

    private static MemberInput missing(MaPlanMember member) {
        boolean gate = MaPlanMember.ROLE_GATE.equals(member.role());
        return new MemberInput(member.key(), member.title(), gate, false, false, false, false, "", "", List.of());
    }

    /**
     * 只收这一位自己的文件。别的参与者 id 上的文件属于嵌套层，不进本层清单。
     * 身份空着的文件记在这一位名下（工具标记没有带作者时的既有口径）。
     */
    private static List<FileRef> filesOf(TrialTurn turn, String memberId, String memberName) {
        if (turn == null || turn.getFiles() == null || turn.getFiles().isEmpty()) {
            return List.of();
        }
        List<FileRef> refs = new ArrayList<>();
        for (GeneratedFile file : turn.getFiles()) {
            if (file == null || file.fileName() == null || file.fileName().isBlank()) {
                continue;
            }
            String owner = file.participantId() == null ? "" : file.participantId().trim();
            if (!owner.isEmpty() && !memberId.isEmpty() && !owner.equals(memberId)) {
                continue;
            }
            String id = owner.isEmpty() ? memberId : owner;
            String name = file.participantName() == null || file.participantName().isBlank()
                    ? memberName : file.participantName().trim();
            refs.add(new FileRef(file.fileName(), file.size(), id, name));
        }
        return refs;
    }

    /** 名单顺序去重：同一人写同名文件只留最后一次，不同文件都留。 */
    private static List<FileRef> artifactsOf(List<MemberInput> members) {
        Map<String, FileRef> dedup = new LinkedHashMap<>();
        if (members != null) {
            for (MemberInput member : members) {
                if (member == null) {
                    continue;
                }
                for (FileRef ref : member.files()) {
                    if (ref.fileName().isBlank()) {
                        continue;
                    }
                    String slot = ref.participantId() + "\n" + ref.fileName();
                    dedup.remove(slot);
                    dedup.put(slot, ref);
                }
            }
        }
        return List.copyOf(dedup.values());
    }

    private static String bodyJson(String planId, String text, List<ClosingLane> lanes, List<FileRef> artifacts) {
        ObjectNode root = JSON.createObjectNode();
        root.put("roundClosing", true);
        root.put("planId", planId);
        root.put("text", text);
        /*
         * 结构分段：前端按线路渲染标题、成员名加粗，不再从纯文本里猜「线路 1」或加粗标记。
         * 旧读取路径仍只读 text；没有正文行的空线路不写，避免出现空标题。
         */
        ArrayNode laneNodes = root.putArray("lanes");
        if (lanes != null) {
            for (ClosingLane lane : lanes) {
                if (!hasConclusionLine(lane)) {
                    continue;
                }
                ObjectNode laneNode = laneNodes.addObject();
                if (!lane.label().isEmpty()) {
                    laneNode.put("label", lane.label());
                }
                ArrayNode memberNodes = laneNode.putArray("members");
                for (MemberInput member : lane.members()) {
                    if (!writesLine(member)) {
                        continue;
                    }
                    ObjectNode memberNode = memberNodes.addObject();
                    memberNode.put("name", displayNameOf(member));
                    memberNode.put("conclusion", member.conclusion());
                }
            }
        }
        ArrayNode nodes = root.putArray("artifacts");
        for (FileRef ref : artifacts) {
            ObjectNode node = nodes.addObject();
            node.put("fileName", ref.fileName());
            node.put("size", ref.size());
            node.put("participantId", ref.participantId());
            node.put("participantName", ref.participantName());
        }
        return root.toString();
    }

    /** 正文里用的成员展示名：没有名字时退回路由键，不写空名。 */
    private static String displayNameOf(MemberInput member) {
        return member.name().isEmpty() ? member.key() : member.name();
    }

    private static void push(TrialProgress progress, Document doc) {
        if (progress == null || doc == null) {
            return;
        }
        try {
            progress.beginParticipant(ParticipantView.schemeMain(doc.participantId(), doc.schemeName(), doc.depth()));
            progress.assistant(doc.bodyJson());
            // 推成功才算已经上过直播：失败时还可以再补推这一份
            markLive(doc.planId());
        } catch (RuntimeException ex) {
            // 直播失败不推翻已经跑完的回合：落库仍用同一份文档，刷新后还能看到
            log.warn("方案收口直播推送失败 planId={} type={}", doc.planId(), ex.getClass().getSimpleName());
        }
    }

    /** 这张收口是否已经推到当前请求的直播里。 */
    private static boolean isLive(String planId) {
        Set<String> live = LIVE.get();
        return planId != null && live != null && live.contains(planId);
    }

    /** 记下已经推到直播的计划，避免综述失败时把同一份再推一遍。 */
    private static void markLive(String planId) {
        if (planId == null || planId.isBlank()) {
            return;
        }
        Set<String> live = LIVE.get();
        if (live == null) {
            live = new HashSet<>();
            LIVE.set(live);
        }
        live.add(planId);
    }

    /**
     * 记入本请求。同一 planId 已有则返回 false，调用方不再推直播。
     */
    private static boolean remember(Document doc) {
        Set<String> seen = SEEN.get();
        if (seen == null) {
            seen = new HashSet<>();
            SEEN.set(seen);
        }
        // 已经出过（包括已经 drain 走的）不再记、不再推直播
        if (!seen.add(doc.planId())) {
            return false;
        }
        List<Document> list = OPEN.get();
        if (list == null) {
            list = new ArrayList<>();
            OPEN.set(list);
        }
        list.add(doc);
        return true;
    }

    private static String schemeNameOf(String name) {
        String trimmed = name == null ? "" : name.trim();
        return trimmed.isEmpty() ? "方案" : trimmed;
    }

    private static Candidate candidateOf(Map<String, Candidate> byKey, String key, RoutedIntent intent) {
        if (byKey != null) {
            Candidate found = byKey.get(key);
            if (found != null) {
                return found;
            }
        }
        return intent == null ? null : intent.candidate();
    }

    private static String routeKey(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null || intent.candidate().route() == null) {
            return "";
        }
        String key = intent.candidate().route().getRouteKey();
        return key == null ? "" : key.trim();
    }

    private static String nameOf(Candidate candidate, String key) {
        AgentDef agent = candidate == null ? null : candidate.agent();
        if (agent != null && agent.getName() != null && !agent.getName().isBlank()) {
            return agent.getName().trim();
        }
        return key;
    }
}
