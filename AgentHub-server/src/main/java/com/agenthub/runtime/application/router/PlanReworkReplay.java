package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 检查不通过后的回修顺序。所属域：runtime 的 application（MA 专用）。
 *
 * <p>回修不另起一套顺序：当前生效的是哪一份计划（没有补人时是开场计划，确认补人后是
 * 模型新给出的那一版），修复就按哪一份的计划顺序走。交付者修复与同一道检查的复检
 * 仍落在它们各自的计划步骤上；计划里排在交付者与闸门之间的普通成员一起排进来，
 * 先于闸门复检上场，不会被绕开。
 *
 * <p>纪律：
 * <ul>
 *   <li>交付者与闸门之间的成员即使在这一轮更早的时候已经跑过，也按当前计划再上场一次：
 *       「已经跑过不重跑」只用于确认补人后接着往下走，不用于交付者修好之后的这一段；</li>
 *   <li>交付者之前的步骤已经在各自计划位置完成，不在这段回放里重跑；</li>
 *   <li>正在跑 / 跑完但缺结论的成员不在这段回放里重派，由调用方按成员键排除；</li>
 *   <li>只算顺序，不改名单、不改依赖、不调模型：成员与闸门声明一律以计划为准；</li>
 *   <li>不插落盘 / 写文件等额外步骤，轮到谁谁自己写；</li>
 *   <li>询问、另一道检查、委托目标都按计划原位参与这段回放，不单独拿掉；
 *       已答过的询问由调用方按「已有答案不再问」排除。</li>
 * </ul>
 */
public final class PlanReworkReplay {

    private PlanReworkReplay() {
    }

    /**
     * 生成一次回修要按计划顺序重走的成员。
     *
     * @param members       当前计划成员（数组顺序即当前计划顺序）
     * @param delivererKey  被交回的交付者路由键（这道检查所依赖的那位）
     * @param gateKey       闸门路由键
     * @param skipKeys      本轮因正在跑 / 跑完缺结论而不能在这段回放里重派的成员键；可空。
     *                      这里不按「是否跑过」过滤：交付者与闸门之间按计划排着的成员，
     *                      即使这一轮更早已上场，也随这次修复再按计划走一遍
     * @return 计划顺序的成员：交付者最前、闸门最后，中间带同区间的普通成员；
     *         交付者或闸门不在计划里、或交付者不在闸门之前时返回空列表（由调用方兜底）
     */
    public static List<MaPlanMember> order(List<MaPlanMember> members, String delivererKey, String gateKey,
                                           Collection<String> skipKeys) {
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        int delivererIndex = indexOf(members, delivererKey);
        int gateIndex = indexOf(members, gateKey);
        // 计划里找不到、或交付者不在闸门之前：没有可信的计划顺序，交给调用方按原来的两步兜底
        if (delivererIndex <= 0 || gateIndex <= 0 || delivererIndex >= gateIndex) {
            return List.of();
        }
        Set<String> skipped = normalized(skipKeys);
        List<MaPlanMember> replay = new ArrayList<>(Math.max(2, gateIndex - delivererIndex + 1));
        // 修复第一站仍是交付者：它在计划里就排在闸门之前
        replay.add(members.get(delivererIndex - 1));
        for (int index = delivererIndex + 1; index < gateIndex; index++) {
            MaPlanMember member = members.get(index - 1);
            if (member == null || member.key().isBlank()) {
                continue;
            }
            // 正在跑 / 缺结论的这位不在这段回放里重派：它已在自己那一路执行或正等停等
            if (skipped.contains(member.key())) {
                continue;
            }
            /*
             * 询问、另一道检查、委托目标与普通成员一样按当前计划原位再上场：
             * 前一步的交付变了，它们的输入就变了，不能因为「是屏障」被拿掉。
             * 已答过的询问不在这里判断——调用方按「已有答案不要再问」排除。
             */
            replay.add(member);
        }
        // 复检永远回到同一道检查的计划步骤
        replay.add(members.get(gateIndex - 1));
        return List.copyOf(replay);
    }

    /**
     * 按路由键取计划步序号。
     *
     * @param members 当前计划成员
     * @param key     成员路由键
     * @return 步序号（从 1 开始）；不在计划里返回 0
     */
    public static int indexOf(List<MaPlanMember> members, String key) {
        if (members == null || key == null || key.isBlank()) {
            return 0;
        }
        String wanted = key.trim();
        for (int index = 0; index < members.size(); index++) {
            MaPlanMember member = members.get(index);
            // 与 MaRoundPlan#indexOf 同一口径：计划成员键已归一成候选原始写法，精确匹配
            if (member != null && wanted.equals(member.key())) {
                return index + 1;
            }
        }
        return 0;
    }

    /**
     * @param keys 成员键；可空
     * @return 去空白、去重后的键集合
     */
    private static Set<String> normalized(Collection<String> keys) {
        Set<String> normalized = new LinkedHashSet<>();
        if (keys == null) {
            return normalized;
        }
        for (String key : keys) {
            if (key != null && !key.isBlank()) {
                normalized.add(key.trim());
            }
        }
        return normalized;
    }
}
