package com.agenthub.runtime.infra.persistence;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPauseSnapshot;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.agenthub.runtime.domain.service.MaPauseJson;
import com.agenthub.runtime.infra.persistence.entity.MaRunWaitEntity;
import com.agenthub.runtime.infra.persistence.mapper.MaRunWaitMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 停等仓储对闸门回修次数 / 门禁声明 / miss:: 的 round-trip。所属域：runtime 的测试。
 *
 * <p>不连库：反射调用私有 {@code toEntity}/{@code toSnapshot}，钉住「落库不丢、老行兼容」。
 * 避开 {@code save} 里的 MyBatis-Plus LambdaUpdateWrapper（单测无实体缓存）。
 */
class MaRunWaitRepositoryGateReworksTest {

    private MaRunWaitRepositoryImpl repository;
    private Method toEntity;
    private Method toSnapshot;

    @BeforeEach
    void setUp() throws Exception {
        repository = new MaRunWaitRepositoryImpl(mock(MaRunWaitMapper.class), new MaPauseJson(new ObjectMapper()));
        toEntity = MaRunWaitRepositoryImpl.class.getDeclaredMethod("toEntity", MaPauseSnapshot.class,
                LocalDateTime.class);
        toEntity.setAccessible(true);
        toSnapshot = MaRunWaitRepositoryImpl.class.getDeclaredMethod("toSnapshot", MaRunWaitEntity.class);
        toSnapshot.setAccessible(true);
    }

    /**
     * gateReworks 与 planGates 写入实体再读回，次数与声明不变；miss:: 键仍在 main 列。
     */
    @Test
    void gateReworksAndPlanGatesRoundTrip() throws Exception {
        MaPauseSnapshot state = baseState();
        state.setGateReworks(Map.of("game_experience_check", 2));
        state.setMainReworks(Map.of("game_implement", 1));
        state.setGateMissingRetries(Map.of("game_experience_check", 1));
        state.setMaPlanDependencyDispatch(true);
        state.setPlanGates(List.of(new MaPlanGate("game_experience_check", "game_implement", 2,
                MaPlanGate.ON_EXHAUST_STOP)));

        MaRunWaitEntity entity = (MaRunWaitEntity) toEntity.invoke(repository, state, LocalDateTime.now());

        assertThat(entity.getGateReworksJson()).contains("game_experience_check");
        assertThat(entity.getGateReworksJson()).contains("2");
        assertThat(entity.getPlanGatesJson()).contains("game_experience_check");
        assertThat(entity.getMainReworksJson()).contains("miss::game_experience_check");
        assertThat(entity.getMainReworksJson()).contains("game_implement");
        // 派工口径标记与计数合写同一列，但读回时不能被当成某位成员的次数
        assertThat(entity.getMainReworksJson()).contains("meta::dependencyDispatch");
        // 闸门次数不得混进 main 列
        assertThat(entity.getMainReworksJson()).doesNotContain("\"game_experience_check\":2");

        MaPauseSnapshot back = (MaPauseSnapshot) toSnapshot.invoke(repository, entity);
        assertThat(back.getGateReworks()).containsEntry("game_experience_check", 2);
        assertThat(back.getMainReworks()).containsEntry("game_implement", 1);
        assertThat(back.getMainReworks()).doesNotContainKey("meta::dependencyDispatch");
        assertThat(back.isMaPlanDependencyDispatch()).isTrue();
        assertThat(back.getGateMissingRetries()).containsEntry("game_experience_check", 1);
        assertThat(back.getPlanGates()).hasSize(1);
        assertThat(back.getPlanGates().get(0).reworkToKey()).isEqualTo("game_implement");
    }

    /**
     * 老等待行没有 gate_reworks_json / plan_gates_json：视为空表，不启动报错。
     */
    @Test
    void legacyRowWithoutGateColumnsReadsAsEmpty() throws Exception {
        MaRunWaitEntity entity = new MaRunWaitEntity();
        entity.setSessionId(51L);
        entity.setState("WAITING");
        entity.setDepth(0);
        entity.setMaPlanVersion(1);
        entity.setPausedMemberJson("{}");
        entity.setOptionsJson("{\"question\":\"q\",\"options\":[],\"waiting\":true}");
        entity.setDoneJson("[]");
        entity.setRemainingJson("[]");
        entity.setSkippedJson("[]");
        entity.setMainReworksJson("{\"miss::gate_a\":1,\"member_b\":2}");
        // 故意不设 gateReworksJson / planGatesJson

        MaPauseSnapshot back = (MaPauseSnapshot) toSnapshot.invoke(repository, entity);
        assertThat(back.getGateReworks()).isEmpty();
        assertThat(back.getPlanGates()).isEmpty();
        assertThat(back.getGateMissingRetries()).containsEntry("gate_a", 1);
        assertThat(back.getMainReworks()).containsEntry("member_b", 2);
    }

    private static MaPauseSnapshot baseState() {
        MaPauseSnapshot state = new MaPauseSnapshot();
        state.setSessionId(51L);
        state.setMaDefId(7L);
        state.setSchemeName("游戏研发团队");
        state.setTemplate("router_then_sequence");
        state.setMaPlanId("plan-1");
        state.setMaPlanVersion(1);
        state.setMaMainCorrection(true);
        MaPauseMember paused = new MaPauseMember();
        paused.setRouteKey("game_experience_check");
        paused.setParticipantId("p-check");
        paused.setParticipantName("检查");
        paused.setStepKind("RECHECK");
        paused.setGateKey("game_experience_check");
        paused.setUnmet(List.of("没有平局判定"));
        state.setPausedMember(paused);
        state.setChoice(AgentChoice.of("问？", List.of(
                new AgentChoice.Option("retry", "让检查重新检查"),
                new AgentChoice.Option("hold", "先停在这里"))).awaiting());
        state.setUserText("做一局井字棋");
        state.setModelUser("做一局井字棋");
        state.setGateReworks(new LinkedHashMap<>());
        state.setMainReworks(new LinkedHashMap<>());
        state.setGateMissingRetries(new LinkedHashMap<>());
        return state;
    }
}
