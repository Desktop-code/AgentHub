package com.agenthub.runtime.application.workspace;

import com.agenthub.agent.domain.model.AgentDef;
import com.agenthub.agent.domain.model.MaCandidate;
import com.agenthub.agent.domain.model.MaDef;
import com.agenthub.agent.domain.repository.AgentDefRepository;
import com.agenthub.agent.domain.repository.MaDefRepository;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 冲突候选来源的成员显示名解析。所属域：runtime 的 application。
 *
 * <p>只读装配 {@code agent} 域的方案 / Agent 定义，不写任何业务数据：
 * <ul>
 *   <li>方案运行（{@code PLAN}）：{@code source_run_code} 是方案主键，
 *       {@code source_member} 是方案内路由键；先在本方案候选里翻成子 Agent 名，
 *       本方案没命中时再沿 MA 目标方案往下找一层——方案把成员路由给另一套方案时，
 *       清单里记的是根方案主键，成员键却属于目标方案。</li>
 *   <li>单 Agent 运行（{@code AGENT}）：直接取该 Agent 名。</li>
 *   <li>其余类型或解析失败：返回 {@code null}，由上层给不含编码的中性来源文案。</li>
 * </ul>
 *
 * <p>绝不把路由键、方案主键或运行自增号当显示名返回；查到的名字若本身就是内部编码，
 * 也按解析失败处理。
 */
@Service
public class WorkspaceMemberNameResolver implements WorkspaceMemberNames {

    /** 纯内部编码形状：只由字母、数字、下划线、短横线组成，不含空格与中文。 */
    private static final String CODE_SHAPE = "^[A-Za-z0-9_-]+$";

    private final MaDefRepository maDefs;
    private final AgentDefRepository agents;

    /**
     * @param maDefs 方案定义仓储，用于把方案主键 + 路由键翻成子 Agent
     * @param agents Agent 定义仓储，用于取子 Agent / 单 Agent 的展示名
     */
    public WorkspaceMemberNameResolver(MaDefRepository maDefs, AgentDefRepository agents) {
        this.maDefs = maDefs;
        this.agents = agents;
    }

    /**
     * {@inheritDoc}
     *
     * <p>整个解析只读、无缓存：方案改名后下一次列表立刻生效，避免把旧名写进新文件名。
     */
    @Override
    public String displayName(String runKind, String runCode, String memberKey) {
        String kind = normalize(runKind);
        Long runId = parseId(runCode);
        if ("PLAN".equals(kind)) {
            return planMemberName(runId, memberKey);
        }
        if ("AGENT".equals(kind)) {
            return agentName(runId);
        }
        // 工作流等其它运行暂不翻译：不拿内部编码冒充展示名，交给上层退回中性来源文案
        return null;
    }

    /**
     * 方案内成员：路由键 → 候选 → 目标子 Agent / 目标方案名。
     *
     * @param maId      方案主键；空表示无法解析
     * @param memberKey 方案内路由键
     * @return 成员展示名；找不到时 null
     */
    private String planMemberName(Long maId, String memberKey) {
        return planMemberName(maId, normalize(memberKey), 0, new HashSet<>());
    }

    /**
     * 方案内成员解析的递归实现。
     *
     * <p>为什么要往下找一层：一条运行的最外层作用域记的是根方案主键，但当根方案把这一位
     * 路由给另一套 MA 方案时，成员路由键属于目标方案；只查根方案候选会拿不到显示名，
     * 冲突选项卡就退回「第 N 份」。这里按候选表沿 MA 目标查找，深度有上限且带 visited，
     * 配置成环也不会无限递归。
     *
     * @param maId      当前方案主键
     * @param key        已归一化的成员路由键
     * @param depth      已展开的目标方案层数
     * @param visited    已访问方案主键，防止脏配置成环
     * @return 成员展示名；找不到时 null
     */
    private String planMemberName(Long maId, String key, int depth, Set<Long> visited) {
        // 目标方案只允许挂一层；留到 4 层只为容错，不改变正常配置口径
        if (maId == null || key.isEmpty() || depth > 4 || !visited.add(maId)) {
            return null;
        }
        List<MaCandidate> candidates;
        try {
            candidates = maDefs.listCandidates(maId);
        } catch (RuntimeException ex) {
            return null;
        }
        // 先在本方案直接命中的候选里取名字
        for (MaCandidate candidate : candidates) {
            if (candidate == null || !key.equals(normalize(candidate.getRouteKey()))) {
                continue;
            }
            String name = candidateName(candidate);
            if (name != null) {
                return name;
            }
        }
        // 根方案没命中：沿它挂的目标方案继续找，成员键可能属于目标方案
        for (MaCandidate candidate : candidates) {
            if (candidate == null || !candidate.isMaTarget() || candidate.getMaDefId() == null) {
                continue;
            }
            String name = planMemberName(candidate.getMaDefId(), key, depth + 1, visited);
            if (name != null) {
                return name;
            }
        }
        return null;
    }

    /**
     * 一条候选对应的展示名：目标是另一套方案时用方案名，目标是子 Agent 时用 Agent 名。
     *
     * @param candidate 方案候选
     * @return 可展示名字；取不到时 null
     */
    private String candidateName(MaCandidate candidate) {
        if (candidate.isMaTarget() && candidate.getMaDefId() != null) {
            Optional<MaDef> target = maDefs.findById(candidate.getMaDefId());
            String name = target.map(MaDef::getName).map(WorkspaceMemberNameResolver::cleanName).orElse(null);
            if (name != null) {
                return name;
            }
        }
        return candidate.getAgentId() == null ? null : agentName(candidate.getAgentId());
    }

    /**
     * @param agentId Agent 主键
     * @return 展示名；不存在或名字仍是内部编码时 null
     */
    private String agentName(Long agentId) {
        if (agentId == null) {
            return null;
        }
        try {
            return agents.findById(agentId).map(AgentDef::getName)
                    .map(WorkspaceMemberNameResolver::cleanName).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 只接受可展示的名字：去空白、去控制字符；空串与内部编码形状一律视为取不到。
     *
     * @param raw 原始名字
     * @return 可展示名字；不可用时 null
     */
    private static String cleanName(String raw) {
        String value = raw == null ? "" : raw.replaceAll("[\\p{Cntrl}]", "").trim();
        if (value.isEmpty()) {
            return null;
        }
        // 纯 ASCII 编码形状不展示：宁可退回中性来源文案，也不把 wa_xs_jt 之类亮给用户
        if (value.matches(CODE_SHAPE) && value.length() <= 40) {
            return null;
        }
        return value;
    }

    private static String normalize(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static Long parseId(String raw) {
        String value = normalize(raw);
        if (value.isEmpty() || !value.matches("\\d{1,18}")) {
            return null;
        }
        try {
            long id = Long.parseLong(value);
            return id <= 0 ? null : id;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
