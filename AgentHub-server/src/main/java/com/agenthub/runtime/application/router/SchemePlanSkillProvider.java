package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.service.TrialFailure;
import com.agenthub.skill.domain.model.SkillDef;
import com.agenthub.skill.domain.repository.SkillDefRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 读取平台内置「协调规划」Skill。所属域：runtime（方案主规划），数据来自 skill 域。
 *
 * <p>只负责按业务键取当前生效正文；没有 Skill、被停用或没有已发布生效版本时明确失败，
 * 不用代码内置一份兜底文案。这样管理员在 Skill 中心改正文后，下一轮规划立即生效。
 */
@Component
public class SchemePlanSkillProvider {

    private static final Logger log = LoggerFactory.getLogger(SchemePlanSkillProvider.class);

    /** Skill 业务键；与 sql/data-init-agent.sql 的 name 一致。 */
    public static final String SKILL_NAME = "scheme-coordinator-plan";

    private final SkillDefRepository skills;

    /**
     * @param skills Skill 定义仓储（正文来自当前生效已发布版本）
     */
    public SchemePlanSkillProvider(SkillDefRepository skills) {
        this.skills = skills;
    }

    /**
     * 取「协调规划」Skill 正文。
     *
     * @return 非空白 Markdown 正文
     * @throws TrialFailure Skill 不存在、被停用或没有已发布生效版本
     */
    public String requireText() {
        SkillDef skill = skills.findByName(SKILL_NAME).orElseThrow(() -> {
            log.warn("方案主规划缺少协调规划 Skill name={}", SKILL_NAME);
            return new TrialFailure("方案主规划缺少内置 Skill「协调规划」，请执行 sql/data-init-agent.sql 后重试");
        });
        if (skill.getStatus() == null || skill.getStatus() != 1) {
            throw new TrialFailure("内置 Skill「协调规划」已停用，方案主无法规划本轮计划");
        }
        String text = skill.getContentMd();
        if (text == null || text.isBlank()) {
            log.warn("协调规划 Skill 没有生效正文 skillId={} activeVersion={}",
                    skill.getId(), skill.getActiveVersionNo());
            throw new TrialFailure("内置 Skill「协调规划」没有已发布生效的正文，方案主无法规划本轮计划");
        }
        return text;
    }
}
