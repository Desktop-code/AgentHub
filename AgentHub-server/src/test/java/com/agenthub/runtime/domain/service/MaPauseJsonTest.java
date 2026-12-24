package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 方案停等状态的 JSON 读写。所属域：runtime。
 *
 * <p>重点是「停在哪位、问了什么、哪些已写」这三块在落库 / 读回后不丢：
 * 丢成员身份会让卡片错位，丢 waiting 会让下一句被当成新问题，丢已写键会重复建卡。
 */
class MaPauseJsonTest {

    private final MaPauseJson json = new MaPauseJson(new ObjectMapper());

    @Test
    void memberRoundTripKeepsIdentityAndAnswer() {
        MaPauseMember member = new MaPauseMember();
        member.setRouteKey("agent:designer");
        member.setParticipantId("p-designer");
        member.setParticipantName("界面设计师");
        member.setParticipantKind(ParticipantView.KIND_AGENT);
        member.setParticipantDepth(1);
        member.setSubQuery("先出界面稿");
        member.setAnswer("已经出好三套方案。");
        member.setReason("命中界面设计意图");

        String raw = json.writeMember(member);
        MaPauseMember back = json.readMember(raw);

        assertThat(back).isNotNull();
        assertThat(back.getRouteKey()).isEqualTo("agent:designer");
        assertThat(back.getParticipantId()).isEqualTo("p-designer");
        assertThat(back.getParticipantName()).isEqualTo("界面设计师");
        assertThat(back.getParticipantKind()).isEqualTo(ParticipantView.KIND_AGENT);
        assertThat(back.getParticipantDepth()).isEqualTo(1);
        assertThat(back.getAnswer()).isEqualTo("已经出好三套方案。");
        // 还原后的身份必须还能挂卡（id 为空时回放会退化成无主选项）
        assertThat(back.participant()).isNotNull();
        assertThat(back.participant().name()).isEqualTo("界面设计师");
    }

    @Test
    void memberListRoundTripKeepsOrder() {
        MaPauseMember first = member("agent:a", "专家 A", true);
        MaPauseMember second = member("agent:b", "专家 B", false);

        List<MaPauseMember> back = json.readMembers(json.writeMembers(List.of(first, second)));

        assertThat(back).hasSize(2);
        assertThat(back.get(0).getRouteKey()).isEqualTo("agent:a");
        assertThat(back.get(1).getRouteKey()).isEqualTo("agent:b");
        // 失败标记是布尔 isXxx 语义，读回不能变成默认 false
        assertThat(back.get(0).isFailed()).isTrue();
    }

    @Test
    void choiceRoundTripKeepsWaitingAndOptions() {
        AgentChoice waiting = AgentChoice.of("用哪个技术栈？", List.of(
                new AgentChoice.Option("vue3", "Vue3 + Vite + TS"),
                new AgentChoice.Option("java", "Java 单体"))).awaiting();
        assertThat(waiting).isNotNull();

        AgentChoice back = json.readChoice(json.writeChoice(waiting));

        assertThat(back).isNotNull();
        assertThat(back.question()).isEqualTo("用哪个技术栈？");
        assertThat(back.options()).hasSize(2);
        assertThat(back.options().get(1).id()).isEqualTo("java");
        // waiting 必须活过落库：否则刷新后下一句会走入口判路由而不是续跑
        assertThat(back.waiting()).isTrue();
    }

    @Test
    void choiceRoundTripKeepsArrivalMark() {
        AgentChoice waiting = AgentChoice.of("材料怎么给我？", List.of(
                new AgentChoice.Option("paste", "贴进正文", AgentChoice.Option.ARRIVAL_CONTENT),
                new AgentChoice.Option("later", "下一条再给", AgentChoice.Option.ARRIVAL_NEXT_MESSAGE))).awaiting();
        assertThat(waiting).isNotNull();

        AgentChoice back = json.readChoice(json.writeChoice(waiting));

        assertThat(back).isNotNull();
        // 点选发生在停等读回之后：标记丢了就会重新出站判定
        assertThat(back.options().get(0).arrival()).isEqualTo("CONTENT");
        assertThat(back.options().get(1).arrival()).isEqualTo("NEXT_MESSAGE");
    }

    @Test
    void repliedChoiceRoundTripKeepsReplyAndDropsOptions() {
        AgentChoice replied = new AgentChoice("用哪个技术栈？", List.of(), "Java 单体", false);
        assertThat(replied.hasReply()).isTrue();

        AgentChoice back = json.readChoice(json.writeChoice(replied));

        assertThat(back).isNotNull();
        assertThat(back.options()).isEmpty();
        assertThat(back.reply()).isEqualTo("Java 单体");
        /*
         * 停等表的 options_json 恒按「等待态」写读：它描述的是「这次停在哪句询问」，
         * 不是时间线上那条已答复事件。答复态由 MaReplyResumer 直接写事件，不经过本类。
         */
        assertThat(back.waiting()).isTrue();
    }

    @Test
    void keysRoundTripKeepsWrittenOrder() {
        Set<String> keys = new LinkedHashSet<>(List.of("gateway", "agent:a", "agent:b"));

        assertThat(json.readKeys(json.writeKeys(keys))).containsExactly("gateway", "agent:a", "agent:b");
    }

    @Test
    void gatewayIdentityRoundTrip() {
        ParticipantView gateway = ParticipantView.gateway("p-entry", "智能网关");

        ParticipantView back = json.readParticipant(json.writeParticipant(gateway));

        assertThat(back).isNotNull();
        assertThat(back.id()).isEqualTo("p-entry");
        assertThat(back.kind()).isEqualTo(ParticipantView.KIND_GATEWAY);
    }

    @Test
    void brokenJsonDegradesInsteadOfThrowing() {
        // 坏 JSON 不能让停等读取把会话主链路打挂：降级为空 / 空串即可
        assertThat(json.readMember("{not json")).isNull();
        assertThat(json.readMembers("{not json")).isEmpty();
        assertThat(json.readKeys("{not json")).isEmpty();
        assertThat(json.readChoice("{not json")).isNull();
        assertThat(json.readParticipant("{not json")).isNull();
        assertThat(json.writeMember(null)).isEmpty();
        assertThat(json.writeChoice(null)).isEmpty();
        assertThat(json.readCounts("{not json")).isEmpty();
        assertThat(json.readGates("{not json")).isEmpty();
    }

    /**
     * 补课 / 复检步骤元数据必须活过落库：续跑才能重建 SequenceStep，不能一律普通步。
     */
    @Test
    void memberRoundTripKeepsStepKindAndUnmet() {
        MaPauseMember member = member("game_implement", "游戏实现", false);
        member.setStepKind("REWORK");
        member.setGateKey("game_experience_check");
        member.setDelivererKey("game_implement");
        member.setUnmet(List.of("没有平局判定", "缺重开入口"));
        member.setPreviousGateText("上一轮检查正文");

        MaPauseMember back = json.readMember(json.writeMember(member));

        assertThat(back.getStepKind()).isEqualTo("REWORK");
        assertThat(back.getGateKey()).isEqualTo("game_experience_check");
        assertThat(back.getDelivererKey()).isEqualTo("game_implement");
        assertThat(back.getUnmet()).containsExactly("没有平局判定", "缺重开入口");
        assertThat(back.getPreviousGateText()).isEqualTo("上一轮检查正文");
    }

    /**
     * 直接依赖必须活过停等快照：续跑重建计划帧时靠它继续画多路；
     * 丢了 dependsOn，前端会把两路算成一段主轴，交接句串到另一条线。
     */
    @Test
    void memberRoundTripKeepsDependsOn() {
        MaPauseMember member = member("game_implement", "游戏实现", false);
        member.setDependsOn(List.of("game_design"));

        MaPauseMember back = json.readMember(json.writeMember(member));

        assertThat(back).isNotNull();
        assertThat(back.getDependsOn()).containsExactly("game_design");
    }

    /**
     * 老快照缺步骤字段：按普通步兼容，不启动报错。
     */
    @Test
    void memberWithoutStepFieldsStaysCompatible() {
        MaPauseMember back = json.readMember("""
                {"routeKey":"game_implement","participantId":"p1","participantName":"实现"}
                """);
        assertThat(back).isNotNull();
        assertThat(back.getStepKind()).isNull();
        assertThat(back.getUnmet() == null || back.getUnmet().isEmpty()).isTrue();
    }

    /**
     * 闸门回修次数与门禁声明各自 round-trip；空串读回空表。
     */
    @Test
    void countsAndGatesRoundTrip() {
        assertThat(json.readCounts(json.writeCounts(java.util.Map.of("gate_a", 2))))
                .containsEntry("gate_a", 2);
        assertThat(json.readCounts("")).isEmpty();
        assertThat(json.readCounts(null)).isEmpty();

        var gates = List.of(new com.agenthub.runtime.domain.model.MaPlanGate(
                "game_experience_check", "game_implement", 2,
                com.agenthub.runtime.domain.model.MaPlanGate.ON_EXHAUST_STOP));
        var back = json.readGates(json.writeGates(gates));
        assertThat(back).hasSize(1);
        assertThat(back.get(0).gateKey()).isEqualTo("game_experience_check");
        assertThat(back.get(0).reworkToKey()).isEqualTo("game_implement");
        assertThat(back.get(0).maxRounds()).isEqualTo(2);
        assertThat(json.readGates("")).isEmpty();
    }

    /**
     * 待确认补人提议随决策块落库：重排路线与补人键刷新后仍能画出第二行规划条。
     */
    @Test
    void pendingAddRoundTripKeepsReplannedRoute() {
        java.util.List<com.agenthub.runtime.domain.model.MaPlanMember> members = java.util.List.of(
                new com.agenthub.runtime.domain.model.MaPlanMember(
                        "design", "游戏玩法设计", com.agenthub.runtime.domain.model.MaPlanMember.ROLE_WORK),
                new com.agenthub.runtime.domain.model.MaPlanMember(
                        "implement", "游戏实现", com.agenthub.runtime.domain.model.MaPlanMember.ROLE_WORK),
                new com.agenthub.runtime.domain.model.MaPlanMember(
                        "check", "游戏体验检查", com.agenthub.runtime.domain.model.MaPlanMember.ROLE_GATE));
        com.agenthub.runtime.domain.model.MaDynamicAddPending pending =
                new com.agenthub.runtime.domain.model.MaDynamicAddPending(
                        "GATE_REWORK_EXHAUSTED", 2, members, java.util.List.of(),
                        java.util.List.of("implement"), members, null);

        var back = json.readDecisionBlock(json.writeDecisionBlock("", pending)).pending();

        assertThat(back).isNotNull();
        assertThat(back.replannedRoute()).extracting(
                com.agenthub.runtime.domain.model.MaPlanMember::key)
                .containsExactly("design", "implement", "check");
        assertThat(back.addedKeys()).containsExactly("implement");
    }

    /**
     * 老等待信封没有重排路线字段：读回空路线，确认后按计划原顺序展示，不能整份提议丢失。
     */
    @Test
    void oldPendingEnvelopeWithoutRouteStaysCompatible() {
        String raw = """
                {"maDecisionBlock":"","maPendingAdd":{"trigger":"GATE_REWORK_EXHAUSTED","version":2,
                "members":[{"key":"design","title":"游戏玩法设计","role":"WORK"},
                {"key":"implement","title":"游戏实现","role":"WORK"}],
                "gates":[],"addedKeys":["implement"],"originalChoice":null}}
                """;

        var back = json.readDecisionBlock(raw).pending();

        assertThat(back).isNotNull();
        assertThat(back.replannedRoute()).isEmpty();
        assertThat(back.addedKeys()).containsExactly("implement");
    }

    /**
     * 造一位最小成员。
     *
     * @param routeKey 路由键
     * @param name     展示名
     * @param failed   是否失败
     * @return 成员
     */
    private static MaPauseMember member(String routeKey, String name, boolean failed) {
        MaPauseMember member = new MaPauseMember();
        member.setRouteKey(routeKey);
        member.setParticipantId("p-" + name);
        member.setParticipantName(name);
        member.setParticipantKind(ParticipantView.KIND_AGENT);
        member.setFailed(failed);
        return member;
    }
}
