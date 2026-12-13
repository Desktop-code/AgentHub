package com.agenthub.runtime.domain.model;

/**
 * 方案主「主及时纠错」的短交接记录。所属域：runtime。
 *
 * <p>一次判定只产出一条 note：短句（交接行）+ 判定依据 + 判定模型的真实思考。
 * 直播时先推一条只承载思考的「方案主」参与者，再推短句（必要时带依据）与思考；
 * 落库时 {@code TrialTimelineWriter} 在同一位置写同形事件，刷新后依据与思考仍挂在这条短句下面。
 *
 * <p>约束：
 * <ul>
 *   <li>{@code line} 只是短交接，不写长审稿、不写路由卡、不改写子 Agent 的结论；</li>
 *   <li>{@code reason} 只来自判定模型给出的那句原因，不补假文案；没有就是 null；</li>
 *   <li>{@code reasoning} 只来自判定模型，不补假文案；没有思考就是 null；</li>
 *   <li>{@code participantId} 在直播与回放里必须一致，前端才能把依据 / 思考归到这条短句名下。</li>
 * </ul>
 *
 * @param participantId   只承载短句与思考的合成参与者 id（直播 begin 与回放同一份）
 * @param participantName 展示名（方案名）
 * @param line            短交接句（「存在严重偏离，交回…」/「无严重偏离，交给…」）
 * @param reasoning       判定模型的思考；没有时为空
 * @param reason          判定给出的那句原因；没有时为空。仅在严重偏离时展示在短句下面
 */
public record MaMainNote(String participantId, String participantName, String line, String reasoning,
                         String reason) {

    /** 防御性归一：空白依据 / 思考不落库，避免回放出空段落或空思考框。 */
    public MaMainNote {
        participantId = participantId == null ? "" : participantId.trim();
        participantName = participantName == null ? "" : participantName.trim();
        line = line == null ? "" : line.trim();
        reasoning = reasoning == null || reasoning.isBlank() ? null : reasoning;
        reason = reason == null || reason.isBlank() ? null : reason;
    }

    /**
     * 兼容只带短句与思考的构造：没有判定依据时按原口径落一条短句。
     *
     * @param participantId   合成参与者 id
     * @param participantName 展示名
     * @param line            短交接句
     * @param reasoning       判定思考；可空
     */
    public MaMainNote(String participantId, String participantName, String line, String reasoning) {
        this(participantId, participantName, line, reasoning, null);
    }

    /**
     * 短句真正下发给前端 / 落库时使用的正文。
     *
     * <p>严重偏离时把判定依据接在短句后面空一行，前端按同一段正文渲染，
     * 依据就显示在这条短句下面；没有依据时保持原来的一句短交接。
     *
     * @return 短句（有依据时带下一段依据）
     */
    public String displayLine() {
        return reason == null ? line : line + "\n\n" + reason;
    }
}
