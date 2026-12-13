package com.agenthub.runtime.application;

import com.agenthub.runtime.api.dto.EventResp;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.service.ParticipantJson;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 进行中一轮的内存快照。所属域：runtime。
 * 关注三件事：增量是否合并成一条、seq 是否连续、结束后是否立刻清空。
 */
class TrialLiveBufferTest {

    @Test
    void deltasMergeIntoOneEvent() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(7L, 1, "今天天气");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(7L);
        recorder.assistant("今天");
        recorder.assistant("多云");
        recorder.assistant("。");

        List<EventResp> snapshot = buffer.snapshot(7L);
        // 用户 1 条 + 合并后的助手 1 条，而不是每个 token 一条
        assertThat(snapshot).hasSize(2);
        assertThat(snapshot.get(0).getEventType()).isEqualTo("user");
        assertThat(snapshot.get(0).getSeq()).isEqualTo(1);
        assertThat(snapshot.get(1).getEventType()).isEqualTo("assistant");
        assertThat(snapshot.get(1).getContentText()).isEqualTo("今天多云。");
        // 续写不推新序号
        assertThat(snapshot.get(1).getSeq()).isEqualTo(2);
    }

    @Test
    void reasoningAndAssistantStayApart() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(8L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(8L);
        recorder.reasoning("想");
        recorder.reasoning("一下");
        recorder.assistant("答");
        recorder.reasoning("再想");
        recorder.assistant("再答");

        List<EventResp> snapshot = buffer.snapshot(8L);
        assertThat(snapshot).extracting(EventResp::getEventType)
                .containsExactly("user", "reasoning", "assistant", "reasoning", "assistant");
        assertThat(snapshot).extracting(EventResp::getSeq).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    void toolEventKeepsCallLineAndResult() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(9L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(9L);
        recorder.tool("weather", "{\"city\":\"北京\"}", "晴 25 度", true);
        recorder.tool("weather", "{}", "超时", false);

        List<EventResp> snapshot = buffer.snapshot(9L);
        assertThat(snapshot).hasSize(3);
        EventResp ok = snapshot.get(1);
        assertThat(ok.getEventType()).isEqualTo("tool");
        // 首行调用行，空行后是结果；前端按「\n\n」拆分
        assertThat(ok.getContentText()).contains("调用工具 weather").contains("\n\n").contains("晴 25 度");
        // 失败要在调用行上标出来，与落库口径一致
        assertThat(snapshot.get(2).getContentText()).contains("· 失败");
    }

    @Test
    void blankTextIsSkipped() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(10L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(10L);
        recorder.phase("planning");
        recorder.reasoning("");
        recorder.route("   ");

        // phase 不进时间线；空白增量与空白路由都不产生记录
        assertThat(buffer.snapshot(10L)).hasSize(1);
    }

    /**
     * 直播正文先按增量落进快照；随后被判定为中途说明时，快照里也要撤回，
     * 再按推理记一次，刷新前后字的位置才一致。
     */
    @Test
    void retractRemovesStreamedNarrationBeforeItBecomesReasoning() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(16L, 1, "做个五子棋");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(16L);
        recorder.assistant("我先写文件。");
        recorder.assistantRetracted("我先写文件。");
        recorder.reasoning("我先写文件。");
        recorder.assistant("五子棋已生成。");

        List<EventResp> snapshot = buffer.snapshot(16L);
        // 撤回后原正文事件被摘掉：助手里只剩真正的终答
        assertThat(snapshot).extracting(EventResp::getEventType)
                .containsExactly("user", "reasoning", "assistant");
        assertThat(snapshot.get(2).getContentText()).isEqualTo("五子棋已生成。");
        assertThat(snapshot.get(1).getContentText()).isEqualTo("我先写文件。");
    }

    @Test
    void retractOnlyRemovesMatchingTail() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(17L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(17L);
        recorder.assistant("先说一句然后调工具");
        // 只撤尾巴：前面真实内容必须保留
        recorder.assistantRetracted("然后调工具");
        assertThat(buffer.snapshot(17L).get(1).getContentText()).isEqualTo("先说一句");

        // 对不上就保持原样，绝不误删正文
        recorder.assistantRetracted("别的文本");
        assertThat(buffer.snapshot(17L).get(1).getContentText()).isEqualTo("先说一句");
    }

    /**
     * 并行两路同时流式：各自正文必须保持独立，不能按「末尾同类型」拼进同一条。
     */
    @Test
    void parallelParticipantsKeepTextApart() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(18L, 1, "两路并行");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(18L);
        ParticipantView game = ParticipantView.agent("p-1-game", "游戏实现", "game_implement", 1);
        ParticipantView copy = ParticipantView.agent("p-1-copy", "文稿起草", "copy_write", 1);

        recorder.beginParticipant(game);
        recorder.attributeParticipant(game.id());
        recorder.assistant("棋盘用 minimax。");
        recorder.beginParticipant(copy);
        recorder.attributeParticipant(copy.id());
        recorder.assistant("市集主稿写到展架海报。");
        // 游戏线返工：同一成员的第二轮正文必须回到自己的桶，不得接在文稿后面
        recorder.attributeParticipant(game.id());
        recorder.assistant("返工后补 locked 判断。");

        List<EventResp> snapshot = buffer.snapshot(18L);
        List<String> texts = snapshot.stream()
                .filter(item -> "assistant".equals(item.getEventType()))
                .map(EventResp::getContentText)
                .toList();

        // 两路各自的独特文句都要在，且任何一条事件都不得同时含有对方的关键词
        assertThat(texts).anyMatch(text -> text.contains("minimax"));
        assertThat(texts).anyMatch(text -> text.contains("locked"));
        assertThat(texts).anyMatch(text -> text.contains("市集"));
        assertThat(texts).anyMatch(text -> text.contains("展架海报"));
        assertThat(texts)
                .filteredOn(text -> text.contains("minimax") || text.contains("locked"))
                .allMatch(text -> !text.contains("市集") && !text.contains("展架海报"));
        assertThat(texts)
                .filteredOn(text -> text.contains("市集") || text.contains("展架海报"))
                .allMatch(text -> !text.contains("minimax") && !text.contains("locked"));
        // 归属切换帧必须能区分两位参与者，回放才不会按最近一次 begin 串线
        assertThat(snapshot).extracting(EventResp::getEventType).contains("participant");
        assertThat(snapshot.stream()
                .filter(item -> "participant".equals(item.getEventType()))
                .map(EventResp::getContentText)
                .anyMatch(text -> text.contains("\"id\":\"p-1-game\"") && text.contains("\"begin\":false")))
                .isTrue();
    }

    /**
     * 并行 token 级交替不得把快照事件行数打成 token 数。
     *
     * <p>失败补写按快照逐行落库：两路各推 500 个增量，若每段新开一行，
     * 一次流式就会写出上千行（刷新要渲染上千气泡）。分桶后应只按参与者合并，
     * 行数有界且每条正文仍只含自己那一路的字。
     */
    @Test
    void alternatingDeltasProduceBoundedRows() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(19L, 1, "两路并行");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(19L);
        ParticipantView game = ParticipantView.agent("p-1-game", "游戏实现", "game_implement", 1);
        ParticipantView copy = ParticipantView.agent("p-1-copy", "文稿起草", "copy_write", 1);
        recorder.beginParticipant(game);
        recorder.beginParticipant(copy);

        for (int i = 0; i < 500; i++) {
            recorder.attributeParticipant(game.id());
            recorder.assistant("minimax-" + i + ";");
            recorder.attributeParticipant(copy.id());
            recorder.assistant("市集-" + i + ";");
        }

        List<EventResp> snapshot = buffer.snapshot(19L);
        List<EventResp> assistant = snapshot.stream()
                .filter(item -> "assistant".equals(item.getEventType()))
                .toList();
        // 两路各一条正文事件；身份帧只按实际切换补，不随 token 增长
        assertThat(assistant).hasSize(2);
        // 用户 + 两次 begin + 两次归属切换 + 两路正文各一条 = 7 行，与 token 数无关
        assertThat(snapshot).hasSize(7);
        assertThat(assistant)
                .filteredOn(item -> item.getContentText().contains("minimax"))
                .allMatch(item -> !item.getContentText().contains("市集"));
        assertThat(assistant)
                .filteredOn(item -> item.getContentText().contains("市集"))
                .allMatch(item -> !item.getContentText().contains("minimax"));
    }

    @Test
    void clearRemovesSnapshot() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(11L, 1, "问");
        assertThat(buffer.running(11L)).isTrue();
        assertThat(buffer.snapshot(11L)).hasSize(1);

        buffer.clear(11L);

        // 整轮结束后接口返回空，前端据此回退到落库事件
        assertThat(buffer.running(11L)).isFalse();
        assertThat(buffer.snapshot(11L)).isEmpty();
        assertThat(buffer.recorder(11L)).isNull();
    }

    @Test
    void snapshotIsACopy() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(12L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(12L);
        recorder.assistant("第一段");

        List<EventResp> first = buffer.snapshot(12L);
        recorder.assistant("第二段");

        // 已取走的副本不受后续写入影响，序列化时不会与写入线程抢同一批对象
        assertThat(first.get(1).getContentText()).isEqualTo("第一段");
        assertThat(buffer.snapshot(12L).get(1).getContentText()).isEqualTo("第一段第二段");
    }

    @Test
    void beginAtSkippedUserEventForApprove() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        // 批准不是新的用户输入：从该轮下一条序号开始镜像，不重复写 user 事件
        buffer.beginAt(13L, 5);
        TrialLiveBuffer.Recorder recorder = buffer.recorder(13L);
        recorder.plan(new com.agenthub.runtime.domain.model.PlanView("p1",
                com.agenthub.runtime.domain.model.PlanState.EXECUTING, List.of()));
        recorder.step(new com.agenthub.runtime.domain.model.StepView(1, "一步",
                com.agenthub.runtime.domain.model.StepState.RUNNING, ""));

        List<EventResp> snapshot = buffer.snapshot(13L);
        assertThat(snapshot).extracting(EventResp::getEventType).containsExactly("plan", "step");
        // 序号必须接在已有落库事件之后，前端按 seq 合并才不会错位
        assertThat(snapshot).extracting(EventResp::getSeq).containsExactly(5, 6);
    }

    @Test
    void unknownSessionHasNoSnapshot() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        assertThat(buffer.running(404L)).isFalse();
        assertThat(buffer.snapshot(404L)).isEmpty();
        assertThat(buffer.recorder(404L)).isNull();
    }

    @Test
    void participantEndIsRecorded() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(14L, 1, "搞个2048小游戏玩玩");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(14L);
        ParticipantView scheme = ParticipantView.scheme("p-0-root-game_team", "游戏研发团队", "game_team", 0);
        ParticipantView design = ParticipantView.agent(
                "p-1-game_team-game_play_design", "游戏玩法设计", "game_play_design", 1);
        ParticipantView implement = ParticipantView.agent(
                "p-1-game_team-game_implement", "游戏实现", "game_implement", 1);
        recorder.beginParticipant(scheme);
        recorder.beginParticipant(design);
        recorder.assistant("规则稿如下");
        recorder.endParticipant(design, TrialProgress.PARTICIPANT_DONE, "");
        recorder.beginParticipant(implement);

        List<EventResp> snapshot = buffer.snapshot(14L);
        /*
         * 刷新页读的就是这份快照：只有 begin 时，早已跑完的成员会和正在跑的那位一起转圈。
         * 终态必须紧跟在该成员之后进快照，形状与出站帧一致（begin=false + state）。
         */
        assertThat(snapshot).extracting(EventResp::getEventType)
                .containsExactly("user", "participant", "participant", "assistant", "participant", "participant");
        String end = snapshot.get(4).getContentText();
        assertThat(ParticipantJson.isBegin(end)).isFalse();
        assertThat(end).contains("\"id\":\"p-1-game_team-game_play_design\"")
                .contains("\"begin\":false")
                .contains("\"state\":\"done\"");
        // 只收口真正结束的那一位：方案根与正在跑的成员仍是 begin，不能被顺手关掉
        assertThat(ParticipantJson.isBegin(snapshot.get(1).getContentText())).isTrue();
        assertThat(ParticipantJson.isBegin(snapshot.get(5).getContentText())).isTrue();
    }

    /**
     * 结束前一拍仍有思考：末尾身份帧必须是这位自己的，不能因为归属字段已切到他就漏写。
     *
     * <p>手测现象：游戏玩法设计直播时有思考，刷新中途回来过程没了，整轮结束回放又正常。
     * 根因是 begin / end 先把共享归属切到当前成员，flush 看到「归属相同」就不补身份帧，
     * 而末尾真正写下的身份帧还是上一位；回放只能把这段思考挂到上一位卡上。
     */
    @Test
    void reasoningFlushedBeforeEndKeepsItsOwnAttributionFrame() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(20L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(20L);
        ParticipantView design = ParticipantView.agent(
                "p-1-game_team-game_play_design", "游戏玩法设计", "game_play_design", 1);
        ParticipantView implement = ParticipantView.agent(
                "p-1-game_team-game_implement", "游戏实现", "game_implement", 1);
        recorder.beginParticipant(design);
        // 另一位先 begin：末尾真正写下的身份帧变成 implement
        recorder.beginParticipant(implement);
        // 设计这一路在 end 之前还有一段思考没落地
        recorder.attributeParticipant(design.id());
        recorder.reasoning("设计稿里先定验收项");
        recorder.endParticipant(design, TrialProgress.PARTICIPANT_DONE, "");

        List<EventResp> snapshot = buffer.snapshot(20L);
        int reasoningAt = -1;
        for (int i = 0; i < snapshot.size(); i++) {
            if ("reasoning".equals(snapshot.get(i).getEventType())) {
                reasoningAt = i;
                break;
            }
        }
        assertThat(reasoningAt).isGreaterThan(0);
        EventResp before = snapshot.get(reasoningAt - 1);
        assertThat(before.getEventType()).isEqualTo("participant");
        assertThat(before.getContentText())
                .contains("\"id\":\"p-1-game_team-game_play_design\"")
                .contains("\"begin\":false");
    }

    /**
     * 工具结果同样要带自己的身份帧：并行时共享归属可能已被另一路 begin 改走。
     */
    @Test
    void toolKeepsItsOwnAttributionFrame() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(21L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(21L);
        ParticipantView design = ParticipantView.agent(
                "p-1-game_team-game_play_design", "游戏玩法设计", "game_play_design", 1);
        ParticipantView implement = ParticipantView.agent(
                "p-1-game_team-game_implement", "游戏实现", "game_implement", 1);
        recorder.beginParticipant(design);
        recorder.beginParticipant(implement);
        recorder.attributeParticipant(design.id());
        recorder.tool("write_file", "{}", "写好了设计稿", true);

        List<EventResp> snapshot = buffer.snapshot(21L);
        EventResp tool = snapshot.stream()
                .filter(item -> "tool".equals(item.getEventType()))
                .findFirst()
                .orElseThrow();
        int toolAt = snapshot.indexOf(tool);
        EventResp before = snapshot.get(toolAt - 1);
        assertThat(before.getEventType()).isEqualTo("participant");
        assertThat(before.getContentText())
                .contains("\"id\":\"p-1-game_team-game_play_design\"")
                .contains("\"begin\":false");
    }

    @Test
    void participantEndKeepsFailureNote() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.beginAt(15L, 5);
        TrialLiveBuffer.Recorder recorder = buffer.recorder(15L);
        ParticipantView review = ParticipantView.agent(
                "p-1-game_team-game_review", "游戏点评", "game_review", 1);
        recorder.beginParticipant(review);
        recorder.endParticipant(review, TrialProgress.PARTICIPANT_FAILED, "撞限：max_rounds（超过 8 轮）");

        String end = buffer.snapshot(15L).stream()
                .filter(item -> "participant".equals(item.getEventType()))
                .reduce((first, second) -> second)
                .orElseThrow()
                .getContentText();
        // 失败说明随快照一起刷新可见：刷新后不应只看到一个还在转的空壳
        assertThat(end).contains("\"state\":\"failed\"").contains("撞限");
    }

    /**
     * 同一张收口卡的综述更新：先撤旧的整份 JSON，再推新的，快照里只留一份合法 JSON。
     *
     * <p>不撤就会拼成 {@code {...}{...}}：刷新 / 续跑读到尾部不是合法 JSON，
     * 综述正文与思考一起丢掉（手测现象正是「综述正文有、思考折叠没有」）。
     */
    @Test
    void closingBodyReplacementLeavesSingleParsableJson() {
        TrialLiveBuffer buffer = new TrialLiveBuffer();
        buffer.begin(22L, 1, "问");
        TrialLiveBuffer.Recorder recorder = buffer.recorder(22L);
        ParticipantView closing = ParticipantView.schemeMain("ma-close-ma-1", "游戏研发团队", 0);
        recorder.beginParticipant(closing);
        String first = "{\"roundClosing\":true,\"planId\":\"ma-1\",\"text\":\"游戏实现：已写好\"}";
        String updated = "{\"roundClosing\":true,\"planId\":\"ma-1\",\"text\":\"游戏实现：已写好\","
                + "\"modelSummary\":\"本轮已交付实现。\",\"modelThinking\":\"先核对结论。\"}";
        recorder.assistant(first);
        // 与 RoundPlanClosing.pushUpdate 同一条顺序：声明归属 → 撤旧 → 推新
        recorder.attributeParticipant(closing.id());
        recorder.assistantRetracted(first);
        recorder.assistant(updated);

        List<EventResp> snapshot = buffer.snapshot(22L);
        String body = snapshot.stream()
                .filter(item -> "assistant".equals(item.getEventType()))
                .map(EventResp::getContentText)
                .reduce("", String::concat);
        // 两段 JSON 拼在一起会解析失败；这里必须是单独一段、带综述与思考的收口
        assertThat(body).isEqualTo(updated);
        assertThat(body.startsWith("{")).isTrue();
        assertThat(body.substring(1).contains("{\"roundClosing\"")).isFalse();
    }
}
