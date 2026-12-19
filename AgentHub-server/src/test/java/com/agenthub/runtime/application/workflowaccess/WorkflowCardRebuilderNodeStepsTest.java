package com.agenthub.runtime.application.workflowaccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 刷新回放整卡重建时「节点思考步不能丢」的用例。所属域：runtime 的 application。
 *
 * <p>钉住的症状：有子图时最后一张骨架按库重建，{@code persisted} 铺不出过程步。
 * 若不把骨架里的 steps 搬回来，刷新后节点里的「思考与工具执行过程」整块消失。
 *
 * <p>边界：纯 JSON 入参，不连库、不出站。
 */
class WorkflowCardRebuilderNodeStepsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 骨架里子图内部节点有思考步，重建后必须搬回同一个节点。 */
    @Test
    @DisplayName("子图内部节点的思考步在整卡重建后仍留在原节点上")
    void keepsInnerNodeReasoning() {
        ObjectNode skeleton = skeletonWithSteps();
        ObjectNode rebuilt = rebuiltWithoutSteps();

        WorkflowCardRebuilder.carryNodeSteps(skeleton, rebuilt);

        JsonNode inner = nodeOf(rebuilt, "x8f9629e7_impl_agent");
        assertNotNull(inner);
        JsonNode steps = inner.get("steps");
        assertTrue(steps instanceof ArrayNode, "思考步必须搬回来：" + rebuilt);
        assertEquals(1, steps.size());
        assertEquals("REASONING", steps.get(0).path("type").asText());
        assertEquals("按规则写出页面", steps.get(0).path("content").asText());
    }

    /** 骨架没有过程步时不补空数组，没思考过的节点刷新后仍没有折叠。 */
    @Test
    @DisplayName("骨架没有思考步时新卡不出现空过程")
    void addsNothingWhenSkeletonHasNoSteps() {
        ObjectNode skeleton = JSON.createObjectNode();
        skeleton.set("nodes", JSON.createArrayNode().add(JSON.createObjectNode()
                .put("code", "play_design").put("status", "SUCCESS")));
        ObjectNode rebuilt = rebuiltWithoutSteps();

        WorkflowCardRebuilder.carryNodeSteps(skeleton, rebuilt);

        assertFalse(nodeOf(rebuilt, "play_design").has("steps"));
        assertFalse(nodeOf(rebuilt, "x8f9629e7_impl_agent").has("steps"));
    }

    /** 同编码不同轮次各搬各的，不把第 1 轮思考挂到第 2 轮。 */
    @Test
    @DisplayName("同编码多轮按轮次分别搬思考步")
    void matchesByAttempt() {
        ObjectNode skeleton = JSON.createObjectNode();
        skeleton.set("nodes", JSON.createArrayNode()
                .add(nodeWithThink("play_impl", 1, "第一轮思考"))
                .add(nodeWithThink("play_impl", 2, "第二轮思考")));
        ObjectNode rebuilt = JSON.createObjectNode();
        rebuilt.set("nodes", JSON.createArrayNode()
                .add(JSON.createObjectNode().put("code", "play_impl").put("attempt", 1))
                .add(JSON.createObjectNode().put("code", "play_impl").put("attempt", 2)));

        WorkflowCardRebuilder.carryNodeSteps(skeleton, rebuilt);

        assertEquals("第一轮思考", rebuilt.path("nodes").get(0).path("steps").get(0).path("content").asText());
        assertEquals("第二轮思考", rebuilt.path("nodes").get(1).path("steps").get(0).path("content").asText());
    }

    /** 收尾骨架：实现节点带思考步。 */
    private static ObjectNode skeletonWithSteps() {
        ObjectNode body = JSON.createObjectNode();
        body.set("nodes", JSON.createArrayNode()
                .add(JSON.createObjectNode().put("code", "play_design").put("type", "AGENT")
                        .put("status", "SUCCESS"))
                .add(JSON.createObjectNode().put("code", "impl_check").put("type", "SUBGRAPH")
                        .put("status", "SUCCESS"))
                .add(nodeWithThink("x8f9629e7_impl_agent", 1, "按规则写出页面")
                        .put("group", "impl_check")));
        return body;
    }

    /** 重建后的卡片：同样的节点，但没有任何 steps。 */
    private static ObjectNode rebuiltWithoutSteps() {
        ObjectNode body = JSON.createObjectNode();
        body.set("nodes", JSON.createArrayNode()
                .add(JSON.createObjectNode().put("code", "play_design").put("type", "AGENT")
                        .put("status", "SUCCESS"))
                .add(JSON.createObjectNode().put("code", "impl_check").put("type", "SUBGRAPH")
                        .put("status", "SUCCESS"))
                .add(JSON.createObjectNode().put("code", "x8f9629e7_impl_agent").put("type", "AGENT")
                        .put("status", "SUCCESS").put("group", "impl_check")));
        return body;
    }

    /**
     * 造一个带思考步的卡片节点。
     *
     * @param code    节点编码
     * @param attempt 轮次
     * @param think   思考正文
     * @return 节点对象
     */
    private static ObjectNode nodeWithThink(String code, int attempt, String think) {
        ObjectNode node = JSON.createObjectNode();
        node.put("code", code);
        node.put("type", "AGENT");
        node.put("status", "SUCCESS");
        if (attempt > 1) {
            node.put("attempt", attempt);
        }
        node.set("steps", JSON.createArrayNode().add(JSON.createObjectNode()
                .put("type", "REASONING").put("name", "").put("content", think).put("state", "")));
        return node;
    }

    /**
     * 按编码取节点。
     *
     * @param body 卡片 JSON
     * @param code 节点编码
     * @return 节点；没有为 null
     */
    private static JsonNode nodeOf(ObjectNode body, String code) {
        JsonNode nodes = body.get("nodes");
        if (!(nodes instanceof ArrayNode list)) {
            return null;
        }
        for (JsonNode item : list) {
            if (code.equals(item.path("code").asText())) {
                return item;
            }
        }
        return null;
    }
}
