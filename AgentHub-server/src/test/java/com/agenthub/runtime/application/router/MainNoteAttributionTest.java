package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.MaMainNote;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.service.TrialProgress;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案主短交接的身份不被外层包装器改挂。所属域：runtime 的应用层单测。
 *
 * <p>锁的是手测现象：动态补人时直播里名单能出来、名单下面却没有确认卡，刷新回放却有。
 * 短句与确认卡从外层方案包装器里发出，包装器会在每次转发前声明「这段是方案的」，
 * 短句因此被改挂回方案，投影认不出这条短句，卡就被丢掉。
 */
class MainNoteAttributionTest {

    /** 包装器每次转发都先声明自己的归属，模拟 {@code participantBound} 的写法 */
    private static TrialProgress boundTo(TrialProgress downstream, String ownerId, List<String> attributed) {
        return new TrialProgress() {
            private void emit(Runnable forward) {
                NestedAttribution.emit(() -> {
                    attributed.add(ownerId);
                    downstream.attributeParticipant(ownerId);
                }, forward);
            }

            @Override
            public void phase(String phase) {
                downstream.phase(phase);
            }

            @Override
            public void route(String summary) {
                emit(() -> downstream.route(summary));
            }

            @Override
            public void reasoning(String delta) {
                emit(() -> downstream.reasoning(delta));
            }

            @Override
            public void reasoningPinned(String delta) {
                emit(() -> downstream.reasoningPinned(delta));
            }

            @Override
            public void beginParticipant(ParticipantView participant) {
                downstream.beginParticipant(participant);
            }

            @Override
            public void attributeParticipant(String participantId) {
                downstream.attributeParticipant(participantId);
            }

            @Override
            public void endParticipant(ParticipantView participant, String state, String note) {
                emit(() -> downstream.endParticipant(participant, state, note));
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
                emit(() -> downstream.tool(name, arguments, result, success));
            }

            @Override
            public void assistant(String delta) {
                emit(() -> downstream.assistant(delta));
            }

            @Override
            public void choice(AgentChoice choice) {
                emit(() -> downstream.choice(choice));
            }
        };
    }

    /** 只记「谁被声明成归属」的下游出口 */
    private static final class AttributionRecorder implements TrialProgress {
        private final List<String> owners = new ArrayList<>();

        @Override
        public void phase(String phase) {
        }

        @Override
        public void route(String summary) {
        }

        @Override
        public void reasoning(String delta) {
        }

        @Override
        public void tool(String name, String arguments, String result, boolean success) {
        }

        @Override
        public void assistant(String delta) {
        }

        @Override
        public void attributeParticipant(String participantId) {
            owners.add(participantId);
        }
    }

    @Test
    void mainNoteKeepsItsOwnIdentityUnderSchemeWrapper() {
        AttributionRecorder recorder = new AttributionRecorder();
        List<String> claimed = new ArrayList<>();
        TrialProgress wrapped = boundTo(recorder, "p-0-root-game_team", claimed);
        MaMainNote note = new MaMainNote("ma-9-1-game_team-2-add-propose-2", "游戏研发团队",
                "现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。", "补人判定思考");

        MaMainCorrection.emitMainNote(wrapped, note);

        // 外层包装器一次都没有把这段改挂成方案：短句与它的思考都属于这条短句自己
        assertTrue(claimed.isEmpty(), "短句单元内不允许再声明外层归属：" + claimed);
        assertEquals(List.of(note.participantId()), recorder.owners, "归属只应切到短句自己的身份");
    }

    @Test
    void confirmChoiceIsPinnedTogetherWithTheNote() {
        AttributionRecorder recorder = new AttributionRecorder();
        List<String> claimed = new ArrayList<>();
        TrialProgress wrapped = boundTo(recorder, "p-0-root-game_team", claimed);
        MaMainNote note = new MaMainNote("ma-9-1-game_team-2-add-propose-2", "游戏研发团队",
                "现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。", null);
        AgentChoice confirm = MaDynamicAddTexts.confirmChoice(List.of("文稿起草")).awaiting();

        MaMainCorrection.emitMainNote(wrapped, note, confirm);

        /*
         * 确认卡与短句同一段夹持：卡不能被外层包装器改挂回方案，否则投影按成员访次 / 短句身份
         * 都认不出它，直播里就把卡丢掉（刷新读落库顺序却还在，正是这条差异）。
         */
        assertTrue(claimed.isEmpty(), "确认卡也必须留在短句自己的身份下：" + claimed);
        assertEquals(List.of(note.participantId()), recorder.owners);
    }

    @Test
    void attributionIsRestoredAfterTheMainNote() {
        AttributionRecorder recorder = new AttributionRecorder();
        List<String> claimed = new ArrayList<>();
        TrialProgress wrapped = boundTo(recorder, "p-0-root-game_team", claimed);
        MaMainNote note = new MaMainNote("ma-9-1-game_team-2-add-propose-2", "游戏研发团队",
                "现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。", null);

        MaMainCorrection.emitMainNote(wrapped, note);
        // 短句之后的下一次转发恢复外层包装器自己的归属：夹持只覆盖短句这一单元
        wrapped.route("先交给文稿起草");

        assertFalse(claimed.isEmpty(), "短句之外仍要按外层包装器声明归属");
    }
}
