package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaDynamicAddPending;
import com.agenthub.runtime.domain.model.MaPauseMember;
import com.agenthub.runtime.domain.model.MaPlanGate;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 方案停等状态的 JSON 读写。所属域：runtime。
 *
 * <p>只负责「成员快照 / 已写键 / 问句选项」三块序列化：表里其余标量列由仓储直接映射。
 * 读写失败一律降级为空（读）或空串（写），由调用方决定是「无法续跑」还是「跳过可选块」，
 * 不把 Jackson 异常抛进对话主链路。
 *
 * <p>问句选项复用 {@link WorkbenchChoiceJson}，与直播帧 / 回放事件同一份契约，
 * 避免停等状态里出现第二套选项格式。
 */
@Component
public class MaPauseJson {

    private static final Logger log = LoggerFactory.getLogger(MaPauseJson.class);
    private static final TypeReference<List<MaPauseMember>> MEMBER_LIST = new TypeReference<>() {
    };
    private static final TypeReference<Set<String>> KEY_SET = new TypeReference<>() {
    };
    private static final TypeReference<java.util.LinkedHashMap<String, Integer>> COUNT_MAP =
            new TypeReference<>() {
            };
    private static final TypeReference<List<MaPlanGate>> GATE_LIST = new TypeReference<>() {
    };

    /** 信封里保存原决策块的字段名；与提议字段同层，避免再加一层嵌套。 */
    private static final String DECISION_BLOCK_FIELD = "maDecisionBlock";

    /** 信封里保存待确认补人提议的字段名。 */
    private static final String PENDING_ADD_FIELD = "maPendingAdd";

    private final ObjectMapper json;

    /**
     * @param json Spring 统一 ObjectMapper（已带 -parameters 与常用模块）
     */
    public MaPauseJson(ObjectMapper json) {
        this.json = json;
    }

    /**
     * 序列化一位成员的完整快照。
     *
     * @param member 成员；可空
     * @return JSON；空成员返回空串
     */
    public String writeMember(MaPauseMember member) {
        if (member == null) {
            return "";
        }
        try {
            return json.writeValueAsString(member);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等成员序列化失败 type={} cause={}", member.getRouteKey(), ex.getMessage());
            return "";
        }
    }

    /**
     * 读取一位成员。
     *
     * @param raw JSON；可空
     * @return 成员；解析失败返回 null
     */
    public MaPauseMember readMember(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return json.readValue(raw, MaPauseMember.class);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等成员解析失败 cause={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 序列化成员列表（已完成 / 待执行 / 已跳过）。
     *
     * @param members 列表；可空
     * @return JSON 数组；空列表返回空串
     */
    public String writeMembers(List<MaPauseMember> members) {
        if (members == null || members.isEmpty()) {
            return "";
        }
        try {
            return json.writeValueAsString(members);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等成员列表序列化失败 size={} cause={}", members.size(), ex.getMessage());
            return "";
        }
    }

    /**
     * 读取成员列表。
     *
     * @param raw JSON；可空
     * @return 列表；解析失败返回空表
     */
    public List<MaPauseMember> readMembers(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<MaPauseMember> list = json.readValue(raw, MEMBER_LIST);
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等成员列表解析失败 cause={}", ex.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 序列化已写路由键集合。
     *
     * @param keys 集合；可空
     * @return JSON 数组；空集合返回空串
     */
    public String writeKeys(Set<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return "";
        }
        try {
            return json.writeValueAsString(keys);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等已写键序列化失败 cause={}", ex.getMessage());
            return "";
        }
    }

    /**
     * 读取已写路由键集合。
     *
     * @param raw JSON；可空
     * @return 集合；解析失败返回空集
     */
    public Set<String> readKeys(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashSet<>();
        }
        try {
            Set<String> keys = json.readValue(raw, KEY_SET);
            return keys == null ? new LinkedHashSet<>() : new LinkedHashSet<>(keys);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等已写键解析失败 cause={}", ex.getMessage());
            return new LinkedHashSet<>();
        }
    }

    /**
     * 序列化本轮已锁定的闸门声明。
     *
     * @param gates 声明；可空
     * @return JSON 数组；空列表返回空串
     */
    public String writeGates(List<MaPlanGate> gates) {
        if (gates == null || gates.isEmpty()) {
            return "";
        }
        try {
            return json.writeValueAsString(gates);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等闸门声明序列化失败 size={} cause={}", gates.size(), ex.getMessage());
            return "";
        }
    }

    /**
     * 读取本轮已锁定的闸门声明。
     *
     * @param raw JSON；可空
     * @return 声明；解析失败或老行缺字段返回空表（不启动报错）
     */
    public List<MaPlanGate> readGates(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<MaPlanGate> gates = json.readValue(raw, GATE_LIST);
            return gates == null ? new ArrayList<>() : new ArrayList<>(gates);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等闸门声明解析失败 cause={}", ex.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 序列化「成员 → 次数」映射（闸门回修 / 主及时纠错的交回次数）。
     *
     * @param counts 映射；可空
     * @return JSON 对象；空映射返回空串
     */
    public String writeCounts(java.util.Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return "";
        }
        try {
            return json.writeValueAsString(counts);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等计数序列化失败 size={} cause={}", counts.size(), ex.getMessage());
            return "";
        }
    }

    /**
     * 读取「成员 → 次数」映射。
     *
     * @param raw JSON；可空
     * @return 映射；解析失败返回空表（续跑按未交回过处理，不影响主链可用性）
     */
    public java.util.Map<String, Integer> readCounts(String raw) {
        if (raw == null || raw.isBlank()) {
            return new java.util.LinkedHashMap<>();
        }
        try {
            java.util.Map<String, Integer> counts = json.readValue(raw, COUNT_MAP);
            return counts == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(counts);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等计数解析失败 cause={}", ex.getMessage());
            return new java.util.LinkedHashMap<>();
        }
    }

    /**
     * 序列化入口参与者身份。
     *
     * @param gateway 入口身份；可空
     * @return JSON；空身份返回空串
     */
    public String writeParticipant(com.agenthub.runtime.domain.model.ParticipantView gateway) {
        if (gateway == null) {
            return "";
        }
        try {
            return json.writeValueAsString(gateway);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等入口身份序列化失败 type={} cause={}", gateway.id(), ex.getMessage());
            return "";
        }
    }

    /**
     * 读取入口参与者身份。
     *
     * @param raw JSON；可空
     * @return 身份；解析失败返回 null（回放少一个入口块，不影响续跑）
     */
    public com.agenthub.runtime.domain.model.ParticipantView readParticipant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return json.readValue(raw, com.agenthub.runtime.domain.model.ParticipantView.class);
        } catch (JsonProcessingException ex) {
            log.warn("方案停等入口身份解析失败 cause={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 把「原决策块 + 动态加人待确认提议」写成同一列的信封 JSON。
     *
     * <p>为什么复用 {@code decision_block}：本刀不再给等待表加列，而提议必须在刷新 / 回放后
     * 仍能读到（确认卡不能只活在页面内存）。没有提议时原样返回决策块，旧行读写逐字不变；
     * 有提议时把决策块作为字符串嵌在信封里，读取方拆封后再交回原字段，展示口径不受影响。
     *
     * @param decisionBlock 原多意图决策块机器 JSON；可空
     * @param pending       待确认补人提议；空表示普通停等
     * @return 决策块原样，或带 {@code maPendingAdd} 的信封 JSON
     */
    public String writeDecisionBlock(String decisionBlock, MaDynamicAddPending pending) {
        String block = decisionBlock == null ? "" : decisionBlock;
        if (pending == null) {
            return block;
        }
        try {
            ObjectNode root = json.createObjectNode();
            root.put(DECISION_BLOCK_FIELD, block);
            root.set(PENDING_ADD_FIELD, json.valueToTree(pending));
            return json.writeValueAsString(root);
        } catch (RuntimeException | JsonProcessingException ex) {
            // 信封写失败不能反噬停等主链：最多少一份待确认提议，仍按普通停等落库
            log.warn("方案停等待确认提议序列化失败 cause={}", ex.getMessage());
            return block;
        }
    }

    /**
     * 读取决策块与待确认补人提议。
     *
     * <p>只认带 {@code maPendingAdd} 的对象信封；普通决策块（包括本身就是 JSON 的）原样返回，
     * 不会被误当成信封。提议解析失败时保留决策块、丢弃提议，由续跑入口按普通停等处理。
     *
     * @param raw 库里的 decision_block；可空
     * @return 决策块 + 待确认提议（可能为空）
     */
    public WaitDecision readDecisionBlock(String raw) {
        if (raw == null || raw.isBlank()) {
            return new WaitDecision("", null);
        }
        JsonNode root;
        try {
            root = json.readTree(raw);
        } catch (JsonProcessingException ex) {
            // 历史行里可能是任意文本：读不出就按原决策块交回，不把整行吞掉
            return new WaitDecision(raw, null);
        }
        if (root == null || !root.isObject() || !root.has(PENDING_ADD_FIELD)) {
            return new WaitDecision(raw, null);
        }
        String block = root.path(DECISION_BLOCK_FIELD).asText("");
        MaDynamicAddPending pending = null;
        try {
            pending = json.treeToValue(root.get(PENDING_ADD_FIELD), MaDynamicAddPending.class);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            log.warn("方案停等待确认提议解析失败 cause={}", ex.getMessage());
        }
        return new WaitDecision(block, pending);
    }

    /**
     * 决策块与待确认提议的拆封结果。
     *
     * @param decisionBlock 原决策块（可能为空串）
     * @param pending       待确认补人提议；普通停等为空
     */
    public record WaitDecision(String decisionBlock, MaDynamicAddPending pending) {
    }

    /**
     * 写问句 + 选项。停等时选项一定是等待态。
     *
     * @param choice 选项结构；可空
     * @return JSON；没有可点选项时返回空串
     */
    public String writeChoice(AgentChoice choice) {
        return choice == null ? "" : WorkbenchChoiceJson.write(choice.awaiting());
    }

    /**
     * 读问句 + 选项。
     *
     * @param raw JSON；可空
     * @return 等待态选项；解析失败返回 null
     */
    public AgentChoice readChoice(String raw) {
        return WorkbenchChoiceJson.parseJson(raw).map(AgentChoice::awaiting).orElse(null);
    }
}
