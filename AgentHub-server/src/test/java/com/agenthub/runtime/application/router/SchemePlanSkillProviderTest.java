package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.skill.domain.model.SkillDef;
import com.agenthub.skill.domain.repository.SkillDefRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 协调规划 Skill 读取的窄测。所属域：runtime（方案主规划），数据源为 skill 域。
 *
 * <p>正文只认 Skill 中心当前生效版本；缺失、停用或空正文都明确失败，不用代码兜底文案。
 */
class SchemePlanSkillProviderTest {

    private final SkillDefRepository skills = mock(SkillDefRepository.class);
    private final SchemePlanSkillProvider provider = new SchemePlanSkillProvider(skills);

    /**
     * 按业务键取到启用且正文非空的 Skill 时原样返回正文。
     */
    @Test
    void returnsActiveSkillText() {
        when(skills.findByName(SchemePlanSkillProvider.SKILL_NAME))
                .thenReturn(Optional.of(skill(1, "协调规划正文")));

        assertEquals("协调规划正文", provider.requireText());
    }

    /**
     * Skill 未初始化时明确失败，并提示执行初始化脚本。
     */
    @Test
    void failsWhenSkillMissing() {
        when(skills.findByName(SchemePlanSkillProvider.SKILL_NAME)).thenReturn(Optional.empty());

        TrialFailure failure = assertThrows(TrialFailure.class, provider::requireText);

        assertTrue(failure.getMessage().contains("协调规划"), failure.getMessage());
        assertTrue(failure.getMessage().contains("data-init-agent.sql"), failure.getMessage());
    }

    /**
     * Skill 被停用时不允许继续用旧正文规划。
     */
    @Test
    void failsWhenSkillDisabled() {
        when(skills.findByName(SchemePlanSkillProvider.SKILL_NAME))
                .thenReturn(Optional.of(skill(0, "协调规划正文")));

        TrialFailure failure = assertThrows(TrialFailure.class, provider::requireText);

        assertTrue(failure.getMessage().contains("已停用"), failure.getMessage());
    }

    /**
     * 没有已发布生效正文时明确失败，避免把空 Skill 注入提示。
     */
    @Test
    void failsWhenSkillTextBlank() {
        when(skills.findByName(SchemePlanSkillProvider.SKILL_NAME))
                .thenReturn(Optional.of(skill(1, "   ")));

        TrialFailure failure = assertThrows(TrialFailure.class, provider::requireText);

        assertTrue(failure.getMessage().contains("没有已发布生效的正文"), failure.getMessage());
    }

    /**
     * 造 Skill 定义。
     *
     * @param status 状态：1 启用
     * @param text   正文
     * @return Skill
     */
    private static SkillDef skill(int status, String text) {
        SkillDef skill = new SkillDef();
        skill.setId(1L);
        skill.setName(SchemePlanSkillProvider.SKILL_NAME);
        skill.setStatus(status);
        skill.setContentMd(text);
        skill.setActiveVersionNo(status == 1 ? 1 : null);
        return skill;
    }
}
