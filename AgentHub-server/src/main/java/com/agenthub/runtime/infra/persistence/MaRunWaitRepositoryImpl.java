package com.agenthub.runtime.infra.persistence;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.repository.MaRunWaitRepository;
import com.agenthub.runtime.domain.service.MaPauseJson;
import com.agenthub.runtime.infra.persistence.entity.MaRunWaitEntity;
import com.agenthub.runtime.infra.persistence.mapper.MaRunWaitMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.Optional;

/**
 * agent_run_ma_wait 的持久化实现。所属域：runtime 的 infra。
 *
 * <p>同一会话只保留一条 WAITING：save 先收旧行再插入，避免「上次停等的选项」被下一次
 * 续跑误当成当前询问。历史行不删，保留停等轨迹；查询只取最新 WAITING。
 * 所有 JSON 列都经 {@link MaPauseJson} 读写，应用层不感知 Jackson。
 */
@Repository
public class MaRunWaitRepositoryImpl implements MaRunWaitRepository {

    private final MaRunWaitMapper mapper;
    private final MaPauseJson pauseJson;

    /**
     * @param mapper    表映射
     * @param pauseJson 成员 / 选项 JSON 读写
     */
    public MaRunWaitRepositoryImpl(MaRunWaitMapper mapper, MaPauseJson pauseJson) {
        this.mapper = mapper;
        this.pauseJson = pauseJson;
    }

    /** {@inheritDoc} */
    @Override
    public Optional<MaPauseSnapshot> findWaiting(long sessionId) {
        MaRunWaitEntity entity = mapper.selectOne(new LambdaQueryWrapper<MaRunWaitEntity>()
                .eq(MaRunWaitEntity::getSessionId, sessionId)
                .eq(MaRunWaitEntity::getState, MaRunWaitState.WAITING.name())
                .orderByDesc(MaRunWaitEntity::getId)
                .last("LIMIT 1"));
        return Optional.ofNullable(entity).map(this::toSnapshot);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional
    public void save(MaPauseSnapshot state) {
        if (state == null || state.getSessionId() == null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        // 旧等待先收口：同一会话只允许一条可续跑状态，否则下一句可能续到上一次的询问
        mapper.update(null, new LambdaUpdateWrapper<MaRunWaitEntity>()
                .eq(MaRunWaitEntity::getSessionId, state.getSessionId())
                .eq(MaRunWaitEntity::getState, MaRunWaitState.WAITING.name())
                .set(MaRunWaitEntity::getState, MaRunWaitState.DONE.name())
                .set(MaRunWaitEntity::getUpdateTime, now));
        mapper.insert(toEntity(state, now));
    }

    /** {@inheritDoc} */
    @Override
    public boolean markDone(long sessionId) {
        return close(sessionId, MaRunWaitState.DONE);
    }

    /** {@inheritDoc} */
    @Override
    public boolean markCancelled(long sessionId) {
        return close(sessionId, MaRunWaitState.CANCELLED);
    }

    /**
     * 把同会话所有 WAITING 行收成指定终态。
     *
     * @param sessionId 会话主键
     * @param state     DONE / CANCELLED
     * @return true 表示至少更新了一行
     */
    private boolean close(long sessionId, MaRunWaitState state) {
        int rows = mapper.update(null, new LambdaUpdateWrapper<MaRunWaitEntity>()
                .eq(MaRunWaitEntity::getSessionId, sessionId)
                .eq(MaRunWaitEntity::getState, MaRunWaitState.WAITING.name())
                .set(MaRunWaitEntity::getState, state.name())
                .set(MaRunWaitEntity::getUpdateTime, LocalDateTime.now()));
        return rows > 0;
    }

    /**
     * 实体 → 领域快照。
     *
     * <p>pausedMember 优先读完整 JSON；JSON 丢失时用拆列信息补一个最小成员，
     * 让「仍能定位是谁在问」优先于「整条无法恢复」。
     *
     * @param entity 行
     * @return 快照
     */
    private MaPauseSnapshot toSnapshot(MaRunWaitEntity entity) {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(entity.getSessionId());
        state.setMaDefId(entity.getMaDefId());
        state.setTraceId(entity.getTraceId());
        state.setSchemeName(entity.getSchemeName());
        state.setTemplate(entity.getTemplate());
        state.setDepth(entity.getDepth() == null ? 0 : entity.getDepth());
        state.setParentKey(entity.getParentKey());
        state.setUserText(entity.getUserText());
        state.setModelUser(entity.getModelUser());
        MaPauseMember paused = pauseJson.readMember(entity.getPausedMemberJson());
        if (paused == null) {
            paused = new MaPauseMember();
            paused.setParticipantId(entity.getPausedParticipantId());
            paused.setParticipantName(entity.getPausedParticipantName());
            paused.setParticipantKind(entity.getPausedParticipantKind());
            paused.setParticipantDepth(entity.getPausedParticipantDepth() == null
                    ? 0 : entity.getPausedParticipantDepth());
            paused.setRouteKey(entity.getPausedRouteKey());
        }
        state.setPausedMember(paused);
        state.setPausedAnswer(entity.getPausedAnswer() == null
                ? paused.getAnswer() : entity.getPausedAnswer());
        AgentChoice choice = pauseJson.readChoice(entity.getOptionsJson());
        if (choice == null) {
            choice = new AgentChoice(entity.getQuestion(), java.util.List.of());
        }
        state.setChoice(choice);
        state.setDone(pauseJson.readMembers(entity.getDoneJson()));
        state.setRemaining(pauseJson.readMembers(entity.getRemainingJson()));
        state.setSkipped(pauseJson.readMembers(entity.getSkippedJson()));
        state.setPreWrittenKeys(pauseJson.readKeys(entity.getPreWrittenKeysJson()));
        state.setSeedDoneSize(entity.getSeedDoneSize() == null ? 0 : entity.getSeedDoneSize());
        state.setWrittenKeys(pauseJson.readKeys(entity.getWrittenKeysJson()));
        state.setGateway(pauseJson.readParticipant(entity.getGatewayJson()));
        state.setJudgeReasoning(entity.getJudgeReasoning());
        // 决策块列可能带着动态加人的待确认提议信封：拆封后原字段仍保持原决策块，展示口径不变
        MaPauseJson.WaitDecision waitDecision = pauseJson.readDecisionBlock(entity.getDecisionBlock());
        state.setDecisionBlock(waitDecision.decisionBlock());
        state.setMaDynamicAddPending(waitDecision.pending());
        // 计划 id / 版本用于续跑时复用同一张计划卡；老等待行没有这两列时保持为空
        state.setMaPlanId(entity.getMaPlanId());
        state.setMaPlanVersion(entity.getMaPlanVersion() == null ? 1 : entity.getMaPlanVersion());
        // 主及时纠错：开关与交回次数一起恢复，老等待行（无这两列）按关闭处理
        state.setMaMainCorrection(entity.getMaMainCorrection() != null
                && entity.getMaMainCorrection() == 1);
        // main_reworks_json 里用 miss:: 前缀夹带缺结论重试次数，避免本刀再加列；读写必须原样保留
        CountsSplit split = splitCounts(pauseJson.readCounts(entity.getMainReworksJson()));
        state.setMainReworks(split.mainReworks());
        state.setGateMissingRetries(split.missingRetries());
        // 本轮计划按依赖派工的标记与计数合写在同一列；旧行没有该键，按单列口径续跑
        state.setMaPlanDependencyDispatch(split.dependencyDispatch());
        // 闸门回修次数单独一列：老行缺字段时 readCounts 返回空表，续跑按「未打回过」处理，不启动报错
        state.setGateReworks(pauseJson.readCounts(entity.getGateReworksJson()));
        // 门禁声明按快照恢复；老行缺字段视为空表，由续跑路径决定是否兜底重算
        state.setPlanGates(pauseJson.readGates(entity.getPlanGatesJson()));
        return state;
    }

    /**
     * 领域快照 → 实体。
     *
     * @param state 快照
     * @param now   本次写入时间
     * @return 行
     */
    private MaRunWaitEntity toEntity(MaPauseSnapshot state, LocalDateTime now) {
        MaPauseMember paused = state.getPausedMember();
        MaRunWaitEntity entity = new MaRunWaitEntity();
        entity.setSessionId(state.getSessionId());
        entity.setMaDefId(state.getMaDefId());
        // 停等那条 trace 跟着等待行一起留：续跑接回同一条链路，调用追踪里不出现第二条
        entity.setTraceId(state.getTraceId());
        entity.setSchemeName(state.getSchemeName());
        entity.setTemplate(state.getTemplate());
        entity.setDepth(state.getDepth());
        entity.setParentKey(state.getParentKey());
        if (paused != null) {
            entity.setPausedParticipantId(paused.getParticipantId());
            entity.setPausedParticipantName(paused.getParticipantName());
            entity.setPausedParticipantKind(paused.getParticipantKind());
            entity.setPausedParticipantDepth(paused.getParticipantDepth());
            entity.setPausedRouteKey(paused.getRouteKey());
            entity.setPausedAnswer(state.getPausedAnswer() == null
                    ? paused.getAnswer() : state.getPausedAnswer());
        }
        entity.setPausedMemberJson(pauseJson.writeMember(paused));
        AgentChoice choice = state.getChoice();
        entity.setQuestion(choice == null ? "" : choice.question());
        entity.setOptionsJson(pauseJson.writeChoice(choice));
        entity.setReply(choice == null ? "" : choice.reply());
        entity.setDoneJson(pauseJson.writeMembers(state.getDone()));
        entity.setRemainingJson(pauseJson.writeMembers(state.getRemaining()));
        entity.setSkippedJson(pauseJson.writeMembers(state.getSkipped()));
        entity.setPreWrittenKeysJson(pauseJson.writeKeys(
                state.getPreWrittenKeys() == null ? new LinkedHashSet<>() : state.getPreWrittenKeys()));
        entity.setSeedDoneSize(state.getSeedDoneSize());
        entity.setWrittenKeysJson(pauseJson.writeKeys(
                state.getWrittenKeys() == null ? new LinkedHashSet<>() : state.getWrittenKeys()));
        entity.setUserText(state.getUserText());
        entity.setModelUser(state.getModelUser());
        entity.setGatewayJson(pauseJson.writeParticipant(state.getGateway()));
        entity.setJudgeReasoning(state.getJudgeReasoning());
        // 动态加人确认卡要把「准备补谁」一起落库：没有提议时该列仍是原决策块，旧行格式不变
        entity.setDecisionBlock(pauseJson.writeDecisionBlock(state.getDecisionBlock(),
                state.getMaDynamicAddPending()));
        // 同一 planId / 版本随停等落库：续跑重新挂回计划跟踪器，STEP 才能挂回原卡
        entity.setMaPlanId(state.getMaPlanId());
        entity.setMaPlanVersion(Math.max(1, state.getMaPlanVersion()));
        // 主及时纠错的生效值与交回次数一起落库：续跑按这一份恢复，不读被改过的方案配置
        entity.setMaMainCorrection(state.isMaMainCorrection() ? 1 : 0);
        // miss:: 键与主纠错次数合写；不得覆盖或丢掉缺结论重试
        entity.setMainReworksJson(pauseJson.writeCounts(mergeCounts(
                state.getMainReworks(), state.getGateMissingRetries(),
                state.isMaPlanDependencyDispatch())));
        // 闸门回修次数单独落库，绝不与 main_reworks_json 混写
        entity.setGateReworksJson(pauseJson.writeCounts(state.getGateReworks()));
        // 本轮已锁定的闸门声明随停等落库，续跑不再从当前候选重算
        entity.setPlanGatesJson(pauseJson.writeGates(state.getPlanGates()));
        entity.setState(MaRunWaitState.WAITING.name());
        entity.setCreateTime(now);
        entity.setUpdateTime(now);
        return entity;
    }

    /** 缺结论重试次数落在 main_reworks_json 时的键前缀；与成员交回次数互不撞名。 */
    private static final String MISS_PREFIX = "miss::";
    /** 本轮计划按依赖派工的标记键；带保留前缀，避免与成员 route_key 撞名。 */
    private static final String DEPENDENCY_DISPATCH_KEY = "meta::dependencyDispatch";

    /**
     * 把主纠错次数、缺结论重试次数与按依赖派工标记合进同一份 JSON（后两者带前缀 / 专用键）。
     *
     * @param mainReworks       主纠错次数
     * @param missingRetries    缺结论重试次数
     * @param dependencyDispatch 本轮计划是否按依赖派工
     * @return 合并后的映射
     */
    private static java.util.Map<String, Integer> mergeCounts(
            java.util.Map<String, Integer> mainReworks,
            java.util.Map<String, Integer> missingRetries,
            boolean dependencyDispatch) {
        java.util.LinkedHashMap<String, Integer> merged = new java.util.LinkedHashMap<>();
        if (mainReworks != null) {
            merged.putAll(mainReworks);
        }
        if (dependencyDispatch) {
            merged.put(DEPENDENCY_DISPATCH_KEY, 1);
        }
        if (missingRetries != null) {
            for (java.util.Map.Entry<String, Integer> entry : missingRetries.entrySet()) {
                String key = entry.getKey() == null ? "" : entry.getKey().trim();
                if (key.isEmpty() || entry.getValue() == null || entry.getValue() <= 0) {
                    continue;
                }
                merged.put(MISS_PREFIX + key, entry.getValue());
            }
        }
        return merged;
    }

    /**
     * 从合写 JSON 拆回主纠错次数与缺结论重试次数。
     *
     * @param combined 合写映射
     * @return 拆分结果
     */
    private static CountsSplit splitCounts(java.util.Map<String, Integer> combined) {
        java.util.LinkedHashMap<String, Integer> main = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String, Integer> missing = new java.util.LinkedHashMap<>();
        boolean dependencyDispatch = false;
        if (combined != null) {
            for (java.util.Map.Entry<String, Integer> entry : combined.entrySet()) {
                String key = entry.getKey() == null ? "" : entry.getKey().trim();
                Integer value = entry.getValue();
                if (key.isEmpty() || value == null) {
                    continue;
                }
                // 派工口径标记不是计数，读出后从主纠错表里摘掉，避免续跑重写时被当次数
                if (DEPENDENCY_DISPATCH_KEY.equals(key)) {
                    dependencyDispatch = value > 0;
                } else if (key.startsWith(MISS_PREFIX)) {
                    String gateKey = key.substring(MISS_PREFIX.length()).trim();
                    if (!gateKey.isEmpty() && value > 0) {
                        missing.put(gateKey, value);
                    }
                } else {
                    main.put(key, value);
                }
            }
        }
        return new CountsSplit(main, missing, dependencyDispatch);
    }

    /**
     * main_reworks_json 拆分结果。
     *
     * @param mainReworks        主纠错次数
     * @param missingRetries     缺结论重试次数
     * @param dependencyDispatch 本轮计划是否按依赖派工
     */
    private record CountsSplit(java.util.Map<String, Integer> mainReworks,
                               java.util.Map<String, Integer> missingRetries,
                               boolean dependencyDispatch) {
    }

    /**
     * 等待行状态。只在本实现内使用，避免把库值散落成裸字符串。
     */
    private enum MaRunWaitState {
        /** 仍在等用户回复，可被下一句续跑 */
        WAITING,
        /** 已续跑成功或已被新的停等取代 */
        DONE,
        /** 用户停止 / 会话取消 */
        CANCELLED
    }
}
