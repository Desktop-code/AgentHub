package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.RouteSticky;
import com.agenthub.runtime.domain.model.TrialTurn;

import java.util.List;

/**
 * 一轮编排的执行结果。所属域：runtime 的 application（router）。
 *
 * @param summary             路由说明（时间线首行）
 * @param decisionBlock       多意图决策块（人话：「已判定 N 个意图，按序分给…」）；单意图为空。
 *                            机器可读的 route_key JSON 只进 ROUTE span attrs，不在这里
 * @param segments            每个子的分段
 * @param notices             SYSTEM 说明
 * @param turn                终答
 * @param sticky              线路粘性回写指令；null 表示不改（固定模板 / 评审环 / 竞争选优）
 * @param judgeReasoning      判路由模型这一轮的推理（入口块 / 方案分流块的思考）；落库后刷新仍可见
 * @param conclusionName      真汇总记录名（方案名）；没有真汇总时为 null
 * @param conclusionReasoning 汇总模型的推理；只在该步真的开始时才非空
 * @param gateway             入口身份；嵌套方案没有入口 begin 时为 null
 */
public record RoutedTurn(String summary, String decisionBlock, List<RouteSegment> segments,
                         List<String> notices, TrialTurn turn, RouteSticky sticky,
                         String judgeReasoning, String conclusionName, String conclusionReasoning,
                         ParticipantView gateway) {

    /**
     * 兼容构造：多数模板分支不判路由、也没有真汇总。
     *
     * @param summary       路由说明
     * @param decisionBlock 多意图决策块
     * @param segments      分段
     * @param notices       说明
     * @param turn          终答
     * @param sticky        线路回写指令
     */
    public RoutedTurn(String summary, String decisionBlock, List<RouteSegment> segments,
                      List<String> notices, TrialTurn turn, RouteSticky sticky) {
        this(summary, decisionBlock, segments, notices, turn, sticky, null, null, null, null);
    }

    /**
     * 挂上本轮判定与汇总的推理（只用于落库，不改路由结果）。
     *
     * @param judge      判路由推理；可空
     * @param name       汇总记录名；可空
     * @param conclusion 汇总推理；可空
     * @return 补齐推理后的结果
     */
    public RoutedTurn withNotes(String judge, String name, String conclusion) {
        return new RoutedTurn(summary, decisionBlock, segments, notices, turn, sticky,
                judge == null || judge.isBlank() ? null : judge,
                name == null || name.isBlank() ? null : name,
                conclusion == null || conclusion.isBlank() ? null : conclusion,
                gateway);
    }

    /**
     * 挂上入口身份。嵌套方案没有入口 begin，传 null 时保持原值。
     *
     * @param who 入口参与者；可空
     * @return 带入口身份的结果
     */
    public RoutedTurn withGateway(ParticipantView who) {
        if (who == null) {
            return this;
        }
        return new RoutedTurn(summary, decisionBlock, segments, notices, turn, sticky,
                judgeReasoning, conclusionName, conclusionReasoning, who);
    }
}
