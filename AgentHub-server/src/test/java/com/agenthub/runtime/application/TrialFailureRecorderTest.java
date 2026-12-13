package com.agenthub.runtime.application;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.EventType;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.PlanState;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.RunEvent;
import com.agenthub.runtime.domain.repository.RunEventRepository;
import com.agenthub.runtime.domain.service.GeneratedFileMarker;
import com.agenthub.runtime.domain.service.ParticipantJson;
import com.agenthub.runtime.domain.service.TrialTexts;
import com.agenthub.runtime.infra.agentscope.TrialProperties;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 失败补写窄测。所属域：runtime（会话运行）。
 *
 * <p>覆盖用户手测暴露的链路：方案主规划失败时，入口块（思考 + 交接正文）与方案失败块
 * 已经推给页面，但库里只剩一条 ERROR；刷新后中栏停在入口卡上。
 * 本类断言补写只搬运快照、不重复已落的计划帧与用户事件、不吞掉取消路径。
 */
class TrialFailureRecorderTest {

    private static final long SESSION_ID = 7L;

    /**
     * 失败时应把入口与方案的过程按原顺序补落库，已落库的 USER / PLAN 不重复。
     */
    @Test
    void persistsEntryAndSchemeSnapshotOnFailure() {
        TrialLiveBuffer live = new TrialLiveBuffer();
        live.begin(SESSION_ID, 1, "做个五子棋");
        TrialLiveBuffer.Recorder recorder = live.recorder(SESSION_ID);
        // 入口：先思考，再出「交给游戏研发团队」
        recorder.beginParticipant(ParticipantView.gateway("gw-3", "智能网关"));
        recorder.reasoning("先判断这是要做小游戏，交给游戏研发团队");
        recorder.route("交给游戏研发团队");
        // 方案：开跑前先出块，规划失败后收成 FAILED
        ParticipantView scheme = ParticipantView.scheme("ma-9", "游戏研发团队", "game_team", 1);
        recorder.beginParticipant(scheme);
        recorder.route("本轮计划：先问实现语言");
        // 直播里也有计划卡；库里已经由计划旁路落过一条，补写时不能再写第二份
        recorder.plan(new PlanView("snapshot-plan", PlanState.EXECUTING, List.of()));
        recorder.endParticipant(scheme, "failed", "方案主规划缺少内置 Skill「协调规划」");

        FakeRunEventRepository repository = new FakeRunEventRepository();
        repository.seed(1, EventType.USER, "做个五子棋", "做个五子棋");
        repository.seed(2, EventType.PLAN, "计划执行中", "{\"planId\":\"p1\"}");
        TrialEventWriter writer = new TrialEventWriter(repository, new TrialProperties());
        TrialFailureRecorder failure = new TrialFailureRecorder(live, repository, writer);
        List<RunEvent> written = new ArrayList<>(repository.rows);

        int next = failure.persistPartial(SESSION_ID, written);

        // 6 条快照过程按原顺序补写：入口身份 / 思考 / 交接 / 方案身份 / 分流 / 方案失败终态
        assertEquals(8, repository.rows.size(), "只补写快照里的过程，不重复用户与计划帧");
        assertEquals(9, next, "序号应连续推进");
        assertEquals(
                List.of("participant", "reasoning", "route", "participant", "route", "participant"),
                repository.rows.subList(2, 8).stream().map(RunEvent::getEventType).toList());
        assertEquals(1, repository.rows.stream().filter(row -> "plan".equals(row.getEventType())).count(),
                "计划帧已由旁路落库，不能再写第二份；实际 " + repository.rows.stream().map(RunEvent::getEventType).toList());
        assertEquals(1, repository.rows.stream().filter(row -> "user".equals(row.getEventType())).count());
        // 方案失败终态必须带说明，刷新后能看出这一轮为什么停
        String failedPayload = repository.rows.get(7).getContentText();
        assertTrue(failedPayload.contains("\"state\":\"failed\""), failedPayload);
        assertTrue(failedPayload.contains("协调规划"), failedPayload);
        assertFalse(repository.rows.stream().anyMatch(row -> "error".equals(row.getEventType())),
                "ERROR 只由调用方 fail() 统一写一条");
    }

    /**
     * 续跑失败：已完成的成员回合不能重复，被打断成员的产物与失败终态必须补上。
     *
     * <p>手测现场：设计者已写完规则稿并落库，游戏实现写完文件后收终答空闲超时。
     * 续跑入口只写得到设计者的回合，实现者的 begin / 工具 / 文件 / 失败终态只在快照里。
     * 补写若按「类型 + 正文 + 摘要」去重，会把设计者的思考 / 工具 / 长正文再写一遍；
     * 这里锁住：设计者各一条，实现者的文件与失败终态在 ERROR 之前补上。
     */
    @Test
    void resumeFailureKeepsInterruptedMemberAndDoesNotRepeatCompletedTurn() {
        ParticipantView design = ParticipantView.agent(
                "p-1-game_team-game_play_design", "游戏玩法设计", "game_play_design", 1);
        ParticipantView implement = ParticipantView.agent(
                "p-1-game_team-game_implement", "游戏实现", "game_implement", 1);
        // 长正文必须超过摘要截断长度，旧去重键才会暴露「摘要不同」的问题
        String designAnswer = "交付了 HTML 单页五子棋规则稿：" + "规则".repeat(400);
        String designRoute = "路由到 游戏玩法设计";
        String designReason = "先写规则稿，再交给实现";
        String designToolLine = TrialTexts.toolDisplay("workspaceWriteFile", "{\"path\":\"rules.html\"}");
        GeneratedFile designFile = new GeneratedFile("rules.html", 100, design.id(), design.name());

        FakeRunEventRepository repository = new FakeRunEventRepository();
        repository.seed(1, EventType.USER, "做个五子棋小游戏", "做个五子棋小游戏");
        // 续跑入口已经写过的设计者回合：summary 口径与快照不同
        repository.seed(6, EventType.PARTICIPANT, design.name(), ParticipantJson.payload(design, true));
        repository.seed(7, EventType.ROUTE, null, designRoute);
        repository.seed(8, EventType.REASONING, null, designReason);
        repository.seed(9, EventType.TOOL, designToolLine, designToolLine + "\n\n写入成功");
        repository.seed(10, EventType.ASSISTANT, designAnswer, designAnswer);
        repository.seed(11, EventType.FILE, designFile.fileName() + "（" + designFile.humanSize() + "）",
                filePayload(designFile));
        List<RunEvent> written = new ArrayList<>(repository.rows);

        TrialLiveBuffer live = new TrialLiveBuffer();
        live.beginAt(SESSION_ID, 12);
        TrialLiveBuffer.Recorder recorder = live.recorder(SESSION_ID);
        // 设计者：快照里也有同一回合，补写时必须跳过，不能重复
        recorder.beginParticipant(design);
        recorder.route(designRoute);
        recorder.reasoning(designReason);
        recorder.tool("workspaceWriteFile", "{\"path\":\"rules.html\"}", "写入成功", true);
        recorder.assistant(designAnswer);
        recorder.file(designFile);
        recorder.endParticipant(design, "done", "");
        // 实现者：文件已写，收终答时空闲超时；这些只在快照里
        recorder.beginParticipant(implement);
        recorder.route("路由到 游戏实现");
        recorder.tool("workspaceWriteFile", "{\"path\":\"gobang.html\"}", "写入成功", true);
        GeneratedFile implFile = new GeneratedFile("gobang.html", 2048, implement.id(), implement.name());
        recorder.file(implFile);
        recorder.endParticipant(implement, "failed", "模型流式响应超时");

        TrialEventWriter writer = new TrialEventWriter(repository, new TrialProperties());
        TrialFailureRecorder failure = new TrialFailureRecorder(live, repository, writer);
        int next = failure.persistPartial(SESSION_ID, written);

        // 设计者回合一条都不重复
        assertEquals(1, countType(repository.rows, EventType.ROUTE, designRoute), "路由不能重复");
        assertEquals(1, countType(repository.rows, EventType.REASONING, designReason), "思考不能重复");
        assertEquals(1, countType(repository.rows, EventType.ASSISTANT, designAnswer), "长终答不能重复");
        assertEquals(1, countType(repository.rows, EventType.TOOL, designToolLine + "\n\n写入成功"),
                "工具调用不能重复");
        assertEquals(1, countType(repository.rows, EventType.FILE, filePayload(designFile)),
                "设计者产物不能重复");
        // 实现者的产物与失败终态必须补上，且排在设计者之后、ERROR 之前
        assertEquals(1, countType(repository.rows, EventType.FILE, filePayload(implFile)),
                "被打断成员已写入的产物必须保留");
        RunEvent implEnd = repository.rows.stream()
                .filter(row -> EventType.PARTICIPANT.code().equals(row.getEventType()))
                .filter(row -> row.getContentText() != null && row.getContentText().contains(implement.id()))
                .reduce((first, second) -> second)
                .orElseThrow();
        assertTrue(implEnd.getContentText().contains("\"state\":\"failed\""), implEnd.getContentText());
        assertTrue(implEnd.getContentText().contains("模型流式响应超时"), implEnd.getContentText());
        assertFalse(repository.rows.stream().anyMatch(row -> EventType.ERROR.code().equals(row.getEventType())),
                "ERROR 仍由调用方 fail() 统一写一条");
        assertEquals(18, next, "跳过的重复事件不占序号，新事件从 12 连续排到 17");
    }

    /**
     * 并行两路 A → B → A：同一归属帧在快照里合法重复，补写不得按正文口径去重。
     *
     * <p>旧实现按「类型 + 摘要 + 正文」整类去重，第二次切回 A 的归属帧会被丢掉，
     * 回放就把 A 的返工正文挂到 B 名下。这里锁住：两次切回 A 都要落库。
     */
    @Test
    void keepsRepeatedAttributionSwitches() {
        ParticipantView game = ParticipantView.agent("p-1-game", "游戏实现", "game_implement", 1);
        ParticipantView copy = ParticipantView.agent("p-1-copy", "文稿起草", "copy_write", 1);

        TrialLiveBuffer live = new TrialLiveBuffer();
        live.begin(SESSION_ID, 1, "两路并行");
        TrialLiveBuffer.Recorder recorder = live.recorder(SESSION_ID);
        recorder.beginParticipant(game);
        recorder.beginParticipant(copy);
        // 游戏先流一段、工具事件把该桶落地；再切文稿、再切回游戏返工
        recorder.attributeParticipant(game.id());
        recorder.assistant("棋盘用 minimax。");
        recorder.tool("workspaceListFiles", "{}", "ok", true);
        recorder.attributeParticipant(copy.id());
        recorder.assistant("市集主稿写到展架海报。");
        recorder.tool("workspaceListFiles", "{}", "ok", true);
        recorder.attributeParticipant(game.id());
        recorder.assistant("返工后补 locked 判断。");
        recorder.tool("workspaceListFiles", "{}", "ok", true);

        FakeRunEventRepository repository = new FakeRunEventRepository();
        repository.seed(1, EventType.USER, "两路并行", "两路并行");
        TrialFailureRecorder failure = new TrialFailureRecorder(live, repository,
                new TrialEventWriter(repository, new TrialProperties()));

        failure.persistPartial(SESSION_ID, new ArrayList<>(repository.rows));

        long switchesToGame = repository.rows.stream()
                .filter(row -> EventType.PARTICIPANT.code().equals(row.getEventType()))
                .filter(row -> row.getContentText() != null)
                .filter(row -> row.getContentText().contains("\"id\":\"" + game.id() + "\"")
                        && row.getContentText().contains("\"begin\":false"))
                .count();
        assertEquals(2, switchesToGame, "两次切回游戏实现的归属帧都必须落库");
        // 各条正文只含本路关键词，补写不得把两路拼进同一行
        List<String> bodies = repository.rows.stream()
                .filter(row -> EventType.ASSISTANT.code().equals(row.getEventType()))
                .map(RunEvent::getContentText)
                .toList();
        assertTrue(bodies.stream().anyMatch(text -> text.contains("locked") && !text.contains("市集")));
        assertTrue(bodies.stream().anyMatch(text -> text.contains("市集") && !text.contains("minimax")));
    }

    /**
     * 停等补写：按直播顺序把各访次过程落库，但 CHOICE 留给停等落库按等待态写。
     *
     * <p>回归点：停等发生在整轮成功落库之前，此前只按快照 {@code done} 逐成员补写，
     * 而 {@code done} 每位成员只留最后一次访次。首次上场与交回后的正文只在直播出现过，
     * 刷新回放只剩停等这一步。这里锁住：两次访次的正文都要落库，选项不能在这里写成普通卡。
     */
    @Test
    void persistBeforePauseKeepsEveryVisitButLeavesChoiceToPauseRun() {
        ParticipantView design = ParticipantView.agent(
                "p-1-game_team-game_play_design", "游戏玩法设计", "game_play_design", 1);
        TrialLiveBuffer live = new TrialLiveBuffer();
        live.begin(SESSION_ID, 1, "只要游戏玩法设计写一段井字棋规则");
        TrialLiveBuffer.Recorder recorder = live.recorder(SESSION_ID);
        // 首次上场：规则稿
        recorder.beginParticipant(design);
        recorder.route("路由到 游戏玩法设计（game_play_design）");
        recorder.reasoning("先写规则稿");
        recorder.assistant("第一版井字棋规则稿");
        recorder.endParticipant(design, "done", "");
        // 交回后第二次上场：同一参与者，正文同样必须落库
        recorder.beginParticipant(design);
        recorder.route("修复完成，交给游戏体验检查复检");
        recorder.assistant("补齐缺口后的规则稿");
        recorder.choice(AgentChoice.of("检查仍未通过，是否交回玩法设计继续修？", List.of(
                new AgentChoice.Option("fix", "交回玩法设计继续修"),
                new AgentChoice.Option("hold", "先停在这里"))).awaiting());

        FakeRunEventRepository repository = new FakeRunEventRepository();
        repository.seed(1, EventType.USER, "只要游戏玩法设计写一段井字棋规则", "只要游戏玩法设计写一段井字棋规则");
        TrialFailureRecorder failure = new TrialFailureRecorder(live, repository,
                new TrialEventWriter(repository, new TrialProperties()));

        int next = failure.persistBeforePause(SESSION_ID, new ArrayList<>(repository.rows));

        assertEquals(1, countType(repository.rows, EventType.ASSISTANT, "第一版井字棋规则稿"),
                "首次上场的正文不能在停等补写里丢掉");
        assertEquals(1, countType(repository.rows, EventType.ASSISTANT, "补齐缺口后的规则稿"),
                "交回后再上场那一次正文同样要落库");
        assertEquals(2, repository.rows.stream()
                        .filter(row -> EventType.ROUTE.code().equals(row.getEventType())).count(),
                "两次访次的路由行都要在，回放才能切开两张卡");
        assertFalse(repository.rows.stream().anyMatch(row -> EventType.CHOICE.code().equals(row.getEventType())),
                "CHOICE 由停等落库按等待态单独写，这里不能先写成普通卡");
        assertTrue(next > 2, "序号必须连续推进");
    }

    /**
     * 停等前同文去重：只压掉紧挨着的重复帧，不能把后来出现的同文正文一起吞掉。
     *
     * <p>直播里同一位成员先交卷、再被交回并写出与上一版相同的一段话时，这段正文仍是
     * 新访次的内容，刷新回放必须保留；真正重复推送的同一帧（中间没有别的事件）只留一次。
     */
    @Test
    void persistBeforePauseKeepsRepeatedTextAcrossVisitsButDropsExactDuplicateFrame() {
        /*
         * 快照按直播顺序：同一条正文被推了两次（紧挨着），随后一段思考隔开，
         * 再出现一次同样的正文（新访次）。前两条只留一条，最后一条必须留下。
         */
        TrialLiveBuffer live = new TrialLiveBuffer() {
            @Override
            public List<com.agenthub.runtime.api.dto.EventResp> snapshot(Long sessionId) {
                return List.of(
                        liveEvent(EventType.ASSISTANT, "规则稿保持不变"),
                        liveEvent(EventType.ASSISTANT, "规则稿保持不变"),
                        liveEvent(EventType.REASONING, "检查后又交回，按新要求重写"),
                        liveEvent(EventType.ASSISTANT, "规则稿保持不变"));
            }

            @Override
            public boolean cancelled(Long sessionId) {
                return false;
            }
        };
        FakeRunEventRepository repository = new FakeRunEventRepository();
        repository.seed(1, EventType.USER, "只要游戏玩法设计写一段井字棋规则", "只要游戏玩法设计写一段井字棋规则");
        TrialFailureRecorder failure = new TrialFailureRecorder(live, repository,
                new TrialEventWriter(repository, new TrialProperties()));

        failure.persistBeforePause(SESSION_ID, new ArrayList<>(repository.rows));

        assertEquals(2, countType(repository.rows, EventType.ASSISTANT, "规则稿保持不变"),
                "紧挨着的同一帧只留一次，后面新访次的同文正文仍要保留：" + repository.rows.stream()
                        .map(row -> row.getEventType() + "=" + row.getContentText()).toList());
        assertEquals(1, countType(repository.rows, EventType.REASONING, "检查后又交回，按新要求重写"),
                "中间的过程不能被正文去重带走");
    }

    /**
     * @param type 事件类型
     * @param text 正文
     * @return 直播快照里的一条事件（只带补写需要的字段）
     */
    private static com.agenthub.runtime.api.dto.EventResp liveEvent(EventType type, String text) {
        com.agenthub.runtime.api.dto.EventResp event = new com.agenthub.runtime.api.dto.EventResp();
        event.setEventType(type.code());
        event.setSummary(text);
        event.setContentText(text);
        return event;
    }

    /**
     * 用户已停止时走取消封口，本类不再补写，避免同一段过程出现两份。
     */
    @Test
    void skipsWhenCancelled() {
        TrialLiveBuffer live = new TrialLiveBuffer();
        live.begin(SESSION_ID, 1, "做个五子棋");
        live.recorder(SESSION_ID).reasoning("已经开始思考");
        live.sealCancelled(SESSION_ID);

        FakeRunEventRepository repository = new FakeRunEventRepository();
        repository.seed(1, EventType.USER, "做个五子棋", "做个五子棋");
        TrialFailureRecorder failure = new TrialFailureRecorder(live, repository,
                new TrialEventWriter(repository, new TrialProperties()));

        int next = failure.persistPartial(SESSION_ID, new ArrayList<>(repository.rows));

        assertEquals(2, next);
        assertEquals(1, repository.rows.size(), "取消路径不补写");
    }

    /**
     * 没有内存快照（窄测 / 未镜像）时只返回下一序号，不报错。
     */
    @Test
    void noSnapshotIsNoop() {
        TrialLiveBuffer live = new TrialLiveBuffer();
        FakeRunEventRepository repository = new FakeRunEventRepository();
        repository.seed(1, EventType.USER, "你好", "你好");
        TrialFailureRecorder failure = new TrialFailureRecorder(live, repository,
                new TrialEventWriter(repository, new TrialProperties()));

        int next = failure.persistPartial(SESSION_ID, new ArrayList<>(repository.rows));

        assertEquals(2, next);
        assertEquals(1, repository.rows.size());
    }

    /** @return 指定类型与正文在已落库事件里的条数 */
    private static long countType(List<RunEvent> rows, EventType type, String content) {
        return rows.stream()
                .filter(row -> type.code().equals(row.getEventType()))
                .filter(row -> content.equals(row.getContentText()))
                .count();
    }

    /** @return 文件事件正文；与落库 / 快照共用同一份字段形状 */
    private static String filePayload(GeneratedFile file) {
        return GeneratedFileMarker.payload(file.fileName(), file.size(),
                file.participantId(), file.participantName());
    }

    /** 内存仓储：按 seq 自增插入，够窄测断言补写顺序与去重。 */
    private static final class FakeRunEventRepository implements RunEventRepository {

        private final List<RunEvent> rows = new ArrayList<>();

        /** 预置一条已落库事件；id 用 seq 代替，窄测不关心真实主键。 */
        private void seed(int seq, EventType type, String summary, String content) {
            RunEvent event = new RunEvent();
            event.setId((long) seq);
            event.setSessionId(SESSION_ID);
            event.setSeq(seq);
            event.setEventType(type.code());
            event.setSummary(summary);
            event.setContentText(content);
            rows.add(event);
        }

        @Override
        public List<RunEvent> listBySessionId(Long sessionId) {
            return List.copyOf(rows);
        }

        @Override
        public List<RunEvent> listSummariesBySessionId(Long sessionId) {
            return List.of();
        }

        @Override
        public List<RunEvent> listClosureMarks(Collection<Long> sessionIds) {
            return List.of();
        }

        @Override
        public int nextSeq(Long sessionId) {
            return rows.stream().mapToInt(RunEvent::getSeq).max().orElse(0) + 1;
        }

        @Override
        public Long insert(RunEvent event) {
            long id = rows.size() + 1L;
            event.setId(id);
            rows.add(event);
            return id;
        }

        @Override
        public void deleteBySessionId(Long sessionId) {
            rows.clear();
        }
    }
}
