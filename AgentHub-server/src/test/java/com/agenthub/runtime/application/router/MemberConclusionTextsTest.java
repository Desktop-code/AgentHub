package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设计 / 实现缺结论停等文案。所属域：runtime 的 application。
 *
 * <p>和检查缺结论分开：文案不套用检查那句，选项 id 也不是「重新检查」。
 */
class MemberConclusionTextsTest {

    @Test
    void refillIsNotTheCheckRetry() {
        AgentChoice member = MemberConclusionTexts.missingChoice("游戏实现", 0);
        AgentChoice check = GateReworkPolicy.missingChoice(0);

        assertTrue(member.question().contains("游戏实现没有给出结论"));
        assertFalse(member.question().contains("检查没有给出可执行的验收结论"));
        assertTrue(member.find(MemberConclusionTexts.OPTION_REFILL).isPresent());
        assertTrue(member.find(GateReworkPolicy.OPTION_HOLD).isPresent());
        assertFalse(GateReworkPolicy.isRetryOption(member, MemberConclusionTexts.OPTION_REFILL, "再补一次"));
        assertTrue(MemberConclusionTexts.isRefillOption(member, MemberConclusionTexts.OPTION_REFILL, ""));
        assertTrue(MemberConclusionTexts.isRefillOption(member, "", "再补一次"));
        assertFalse(MemberConclusionTexts.isRefillOption(check, GateReworkPolicy.OPTION_RETRY, "让检查重新检查"));
        assertTrue(GateReworkPolicy.shouldStopWait(member, GateReworkPolicy.OPTION_HOLD, "先停在这里"));
        assertTrue(GateReworkPolicy.shouldStopWait(member, "", "不做了"));
    }
}
