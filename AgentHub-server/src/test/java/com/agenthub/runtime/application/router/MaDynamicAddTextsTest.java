package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.MaPlanMember;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 动态补人提议文案窄测。所属域：runtime（方案主补人展示）。
 *
 * <p>名单顺序就是调用方传入的计划。路线为空时退回成员原顺序。
 * 这里不按文件能力、也不按成员名字改顺序。
 */
class MaDynamicAddTextsTest {

    /**
     * 提议名单按传入的计划顺序写：新人在检查前面，就按这个顺序展示。
     */
    @Test
    void proposalFollowsGivenPlanOrder() {
        String text = MaDynamicAddTexts.proposalText(
                "现有名单补不上缺口，准备补上「补充说明」。确认后计划升到第 2 版。",
                membersAtEnd(), planWithInsert(), List.of("extra"), Set.of("design"), 2);

        assertFalse(text.contains("重新规划后的路线"), text);
        assertTrue(text.contains("1. 方案设计（已完成）"), text);
        assertTrue(text.contains("2. **补充说明（准备补上）**"), text);
        assertTrue(text.contains("3. 交付核对（检查）"), text);
        assertTrue(text.indexOf("补充说明") < text.indexOf("交付核对"), text);
    }

    /**
     * 没有另给路线时，名单按成员数组原顺序列出。
     */
    @Test
    void proposalKeepsMemberOrderWithoutRoute() {
        String text = MaDynamicAddTexts.proposalText(
                "现有名单补不上缺口，准备补上「补充说明」。确认后计划升到第 2 版。",
                membersAtEnd(), List.of("extra"), Set.of("design"), 2);

        assertTrue(text.contains("1. 方案设计（已完成）"), text);
        assertTrue(text.contains("2. 交付核对（检查）"), text);
        assertTrue(text.contains("3. **补充说明（准备补上）**"), text);
    }

    /**
     * @return 成员数组把新人放在末尾
     */
    private static List<MaPlanMember> membersAtEnd() {
        return List.of(
                new MaPlanMember("design", "方案设计", MaPlanMember.ROLE_WORK, "出一版方案", List.of(), false),
                new MaPlanMember("check", "交付核对", MaPlanMember.ROLE_GATE, "核对交付", List.of("design"), true),
                new MaPlanMember("extra", "补充说明", MaPlanMember.ROLE_WORK, "补一段说明", List.of("design"), false));
    }

    /**
     * @return 模型把新人插在检查前面的计划
     */
    private static List<MaPlanMember> planWithInsert() {
        return List.of(
                new MaPlanMember("design", "方案设计", MaPlanMember.ROLE_WORK, "出一版方案", List.of(), false),
                new MaPlanMember("extra", "补充说明", MaPlanMember.ROLE_WORK, "补一段说明", List.of("design"), false),
                new MaPlanMember("check", "交付核对", MaPlanMember.ROLE_GATE, "核对交付", List.of("extra"), true));
    }
}
