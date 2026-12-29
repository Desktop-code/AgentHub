package com.agenthub.runtime.domain.model;

import java.util.List;
import java.util.Optional;

/**
 * 一轮回答末尾的「需要用户拍板」结构。所属域：runtime。
 *
 * <p>来源有两条，优先级固定：
 * <ol>
 *   <li><b>结构化产出</b>：模型调用平台内部工具 {@code agenthub_choice}，参数就是本结构；</li>
 *   <li><b>后端整理</b>：模型没调工具时，由后端拿终答再过一次小模型，收成同一份结构。</li>
 * </ol>
 * 收成后落成 {@link EventType#CHOICE} 事件，前端只渲染它，不再从正文猜列表。
 *
 * <p>字段名即前后端契约（question / options[{id,label,arrival?}]），改名属协议变更。
 * {@code arrival} 是可选的结构化语义标记，只认 {@code CONTENT} / {@code NEXT_MESSAGE} /
 * {@code ROUND}；缺省或认不出时视为没有标记。前端展示仍只读 id 与 label。
 * 历史会话里可能还有旧的 {@code agenthub-choice} 机器块，仍由
 * {@code WorkbenchChoiceJson.parse} 兼容读取，但新写入不再使用机器块。
 *
 * <p>方案停等时同一条结构还承担「这次询问的回复」：
 * {@code waiting=true} 表示运行正停在这位子专家处等用户；
 * {@code reply} 非空表示用户已经答复、选项应从卡片上清掉，只留一行「您的选择」。
 * 两个字段都为空时就是普通的一次性选项（单专家 / 无停等），与旧协议逐字兼容。
 *
 * @param question 一句话问题（可空：模型只给选项时由前端省略问题行）
 * @param options  选项列表；顺序即展示顺序
 * @param reply    用户已答复的展示文案；未答复为空串
 * @param waiting  true 表示这条选项对应一条仍在等待的询问
 */
public record AgentChoice(String question, List<Option> options, String reply, boolean waiting) {

    /** 选项数量下限：一个选项不成其为「拍板」 */
    public static final int MIN_OPTIONS = 2;
    /** 选项数量上限：再多就不该让用户点，而应让模型自己收敛 */
    public static final int MAX_OPTIONS = 6;

    /** 防御性归一：null → 空表，避免调用方逐处判空。 */
    public AgentChoice {
        options = options == null ? List.of() : List.copyOf(options);
        question = question == null ? "" : question.trim();
        reply = reply == null ? "" : reply.trim();
    }

    /**
     * 兼容构造：普通一次性选项（不停等、未答复）。
     *
     * @param question 一句话问题
     * @param options  选项列表
     */
    public AgentChoice(String question, List<Option> options) {
        this(question, options, "", false);
    }

    /**
     * @return true 表示用户已答复过这条询问
     */
    public boolean hasReply() {
        return !reply.isEmpty();
    }

    /**
     * 同一条询问标成「正在等待用户」；选项与问题原样保留。
     *
     * <p>命名避开 record 组件访问器 {@code waiting()}（那是布尔值），
     * 否则会与 record 的访问器同签名冲突。
     *
     * @return 等待态结构
     */
    public AgentChoice awaiting() {
        return new AgentChoice(question, options, reply, true);
    }

    /**
     * 同一条询问的回复态：选项清空，只留问题与选择文案。
     *
     * @param replyText 用户答复的展示文案（如「您的选择：…」），非空
     * @return 回复态结构
     */
    public AgentChoice replied(String replyText) {
        return new AgentChoice(question, List.of(), replyText, false);
    }

    /**
     * 回执已写下，但仍在等用户下一条把内容补上。
     *
     * <p>选项清空、留下这次承诺的原文；{@code waiting=true} 表示运行还没把这次询问收成
     * 真正的答复。前端据此把下一句继续挂在原来的方案轮上。内容到了之后再改回
     * {@link #replied(String)}，回执原文不变。
     *
     * @param replyText 用户这次承诺的展示文案，非空
     * @return 已回执但仍等待补内容的结构
     */
    public AgentChoice repliedAwaitingContent(String replyText) {
        return new AgentChoice(question, List.of(), replyText, true);
    }

    /**
     * 单个可点选项。
     *
     * @param id      稳定短标识（同一块内唯一；用于续作时定位用户点了哪一个）
     * @param label   展示文案（也是续作时写进 USER 事件的用户输入）
     * @param arrival 点选后「内容是否已到」的结构化标记；空串表示没有标记
     */
    public record Option(String id, String label, String arrival) {

        /** 到达标记：这次选择本身就是材料或可执行决定 */
        public static final String ARRIVAL_CONTENT = "CONTENT";
        /** 到达标记：用户承诺自己在下一条消息里提供材料 */
        public static final String ARRIVAL_NEXT_MESSAGE = "NEXT_MESSAGE";
        /** 到达标记：只选定交付方式，材料不在这次选择里 */
        public static final String ARRIVAL_ROUND = "ROUND";

        /**
         * 兼容构造：没有语义标记的选项（平台自建决策卡、旧会话、模型漏填）。
         *
         * @param id    稳定短标识
         * @param label 展示文案
         */
        public Option(String id, String label) {
            this(id, label, "");
        }

        /**
         * 归一到达标记：只留下三个契约值，其余一律当成没有标记。
         *
         * <p>不能因为标记写错就把整份选项作废：chips 仍要能点，点选时再回落到模型判定。
         */
        public Option {
            arrival = normalizeArrival(arrival);
        }

        /**
         * @return true 表示这个选项带有可直接采用的到达标记
         */
        public boolean hasArrivalMark() {
            return !arrival.isEmpty();
        }
    }

    /**
     * 把选项上的到达标记收成契约值。
     *
     * @param raw 原文；可空
     * @return {@code CONTENT} / {@code NEXT_MESSAGE} / {@code ROUND}；认不出时为空串
     */
    public static String normalizeArrival(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String token = raw.trim();
        if (Option.ARRIVAL_CONTENT.equalsIgnoreCase(token)) {
            return Option.ARRIVAL_CONTENT;
        }
        if (Option.ARRIVAL_NEXT_MESSAGE.equalsIgnoreCase(token)) {
            return Option.ARRIVAL_NEXT_MESSAGE;
        }
        if (Option.ARRIVAL_ROUND.equalsIgnoreCase(token)) {
            return Option.ARRIVAL_ROUND;
        }
        return "";
    }

    /**
     * 统一校验并归一一份选项。工具调用、后端整理、旧机器块三条来源都必须过这里，
     * 保证落库 / 展示 / 续作看到的边界完全一致。
     *
     * <p>不合格一律整份作废（返回 null），不做「挑几条凑数」：宁可不出 chips，
     * 也不给一组点了会对错人的按钮。
     *
     * @param question 一句话问题，可空
     * @param options  候选选项，可空
     * @return 合法结构；任一条不合格时返回 null
     */
    public static AgentChoice of(String question, List<Option> options) {
        if (options == null) {
            return null;
        }
        List<Option> normalized = new java.util.ArrayList<>();
        for (Option option : options) {
            if (option == null) {
                return null;
            }
            String id = option.id() == null ? "" : option.id().trim();
            String label = option.label() == null ? "" : option.label().trim();
            // id / label 是定位与展示的双要素：缺一不可；id 重复会让续作点位歧义
            if (id.isEmpty() || label.isEmpty()) {
                return null;
            }
            if (normalized.stream().anyMatch(item -> item.id().equalsIgnoreCase(id))) {
                return null;
            }
            // 到达标记随选项一起留下：点选时才能按结构判定，而不是再看一遍文案
            normalized.add(new Option(id, label, option.arrival()));
        }
        if (normalized.size() < MIN_OPTIONS || normalized.size() > MAX_OPTIONS) {
            return null;
        }
        return new AgentChoice(question == null ? "" : question.trim(), normalized);
    }

    /**
     * 按 id 找选项（大小写不敏感，兼容模型大小写漂移）。
     *
     * @param optionId 前端回传的标识
     * @return 命中的选项；没有时为空
     */
    public Optional<Option> find(String optionId) {
        if (optionId == null || optionId.isBlank()) {
            return Optional.empty();
        }
        String wanted = optionId.trim();
        for (Option option : options) {
            if (option != null && option.id() != null && option.id().trim().equalsIgnoreCase(wanted)) {
                return Optional.of(option);
            }
        }
        return Optional.empty();
    }

    /**
     * @return true 表示至少有一个选项（落库 / 展示前的最低门槛）
     */
    public boolean usable() {
        return options.size() >= MIN_OPTIONS && options.size() <= MAX_OPTIONS;
    }
}
