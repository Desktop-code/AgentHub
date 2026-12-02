package com.agenthub.runtime.domain.service;

import com.agenthub.runtime.domain.model.GateResultCapture;
import com.agenthub.runtime.domain.model.MaGateResult;
import com.agenthub.runtime.domain.model.MemberConclusionCapture;

/**
 * 成员收口这一刻要写进终态帧的一句话。所属域：runtime。
 *
 * <p>只在终态帧发出时读当前线程上的采集槽，不另开一轮模型，也不从正文截取。
 * 设计 / 实现 / 点评 / 说明读自己的结论字段；检查读验收结果拼出的展示句。都没有时返回空串。
 */
public final class ClosingSentence {

    private ClosingSentence() {
    }

    /**
     * @return 收口后默认露出的一句话；缺字段时为空串
     */
    public static String current() {
        MemberConclusionCapture member = MemberConclusionCaptureHolder.current();
        if (member != null) {
            String line = member.peek();
            if (line != null && !line.isBlank()) {
                return line.trim();
            }
        }
        GateResultCapture gate = GateResultCaptureHolder.current();
        if (gate == null) {
            return "";
        }
        MaGateResult result = gate.peek();
        if (result == null) {
            return "";
        }
        return result.displayLine();
    }
}
