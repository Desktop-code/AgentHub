package com.agenthub.runtime.domain.model;

/**
 * 方案主「主及时纠错」的短交接记录。所属域：runtime。
 *
 * <p>一次判定只产出一条 note：短句（交接行）+ 判定模型的真实思考。
 * 直播时先推一条只承载思考的「方案主」参与者，再推短句与思考；落库时
 * {@code TrialTimelineWriter} 在同一位置写同形事件，刷新后思考仍挂在这条短句下面。
 *
 * <p>约束：
 * <ul>
 *   <li>{@code line} 只是短交接，不写长审稿、不写路由卡、不改写子 Agent 的结论；</li>
 *   <li>{@code reasoning} 只来自判定模型，不补假文案；没有思考就是 null；</li>
 *   <li>{@code participantId} 在直播与回放里必须一致，前端才能把思考归到这条短句名下。</li>
 * </ul>
 *
 * @param participantId   只承载思考的合成参与者 id（直播 begin 与回放同一份）
 * @param participantName 展示名（方案名）
 * @param line            短交接句（「存在严重偏离，交回…」/「无严重偏离，交给…」）
 * @param reasoning       判定模型的思考；没有时为空
 */
public record MaMainNote(String participantId, String participantName, String line, String reasoning) {

    /** 防御性归一：空白思考不落库，避免回放出空思考框。 */
    public MaMainNote {
        participantId = participantId == null ? "" : participantId.trim();
        participantName = participantName == null ? "" : participantName.trim();
        line = line == null ? "" : line.trim();
        reasoning = reasoning == null || reasoning.isBlank() ? null : reasoning;
    }
}
