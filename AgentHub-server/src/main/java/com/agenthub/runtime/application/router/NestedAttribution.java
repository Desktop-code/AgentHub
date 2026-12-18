package com.agenthub.runtime.application.router;

import com.agenthub.runtime.domain.model.AgentChoice;
import com.agenthub.runtime.domain.model.ChildPlanPendingView;
import com.agenthub.runtime.domain.model.GeneratedFile;
import com.agenthub.runtime.domain.model.ParticipantView;
import com.agenthub.runtime.domain.model.PlanView;
import com.agenthub.runtime.domain.model.StepView;
import com.agenthub.runtime.domain.model.WorkflowRunView;
import com.agenthub.runtime.domain.service.TrialProgress;

/**
 * 嵌套出站的归属闸。所属域：runtime。
 *
 * <p>子专家的增量先经过自己的包装器，再经过外层方案的包装器。
 * 内层已经声明过归属时，外层只负责把同一次调用转出去，不能再改挂成方案。
 * 计数挂在线程上：并行子线程各记各的，不会把别人的归属抢回来。
 * <p>参与者直播包装和参与者身份也在这里：包装器每次转发仍走 {@link #emit}，
 * id / kind 在调用当时的线程上读 {@link MaNestedContext}，直播、落库与续跑共用这一份。
 */
final class NestedAttribution {

    /** 当前线程上，已经有几层包装器正在把这次增量归给自己 */
    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    private NestedAttribution() {
    }

    /**
     * 以当前包装器的身份把一次增量送出去。
     *
     * <p>最外层调用（深度为 0）才声明归属，然后转发。
     * 转发途中再进到外层包装器时深度已经大于 0，只转发、不再声明。
     * 这次调用结束后深度回到调用前的值，下一次增量仍由当时的最内层自己认领。
     *
     * @param claim   声明「这次增量是我的」；外层被挡住时不会执行
     * @param forward 真正把增量交给下游；内外层都会执行
     */
    static void emit(Runnable claim, Runnable forward) {
        int previous = DEPTH.get();
        if (previous > 0) {
            forward.run();
            return;
        }
        DEPTH.set(1);
        try {
            claim.run();
            forward.run();
        } finally {
            DEPTH.set(previous);
        }
    }

    /**
     * 用「已声明的身份」把一组写出夹起来：期间任何参与者包装器都不再改挂归属。
     *
     * <p>为什么要它：方案主短交接是一个自带身份的完整小单元（身份 → 短句 → 判定思考 → 终态），
     * 紧随其后的确认卡也属于这一单元。这个单元从外层方案的参与者包装器里发出时，
     * 包装器会在每次转发的**前面**声明自己的归属（「这段是方案的」），把短句与选项一起改挂回方案：
     * 短句因此读不出说话人、确认卡又对不上任何成员，投影只能把卡丢掉——
     * 直播没有确认卡、刷新却有的根源就在这里。
     *
     * <p>与 {@link #emit} 共用同一份线程计数：进入时把深度抬一层，期间所有包装器的
     * {@code claim} 都被跳过（只转发），退出时恢复到调用前的深度，外层并行子互不影响。
     *
     * @param action 这一单元要写出的全部帧；空值忽略
     */
    static void pin(Runnable action) {
        if (action == null) {
            return;
        }
        int previous = DEPTH.get();
        DEPTH.set(previous + 1);
        try {
            action.run();
        } finally {
            DEPTH.set(previous);
        }
    }

    /**
     * 把一位参与者的增量绑上身份：开跑时先推 begin，之后每次转发前声明归属。
     *
     * <p>为什么不再像旧实现那样在每个增量前重推「路由到」：那条是用户可见文案，
     * 每帧重推会让方案自己的思考与子专家的事件互相打断（页面表现为串块）。
     * 现在身份走独立的 participant 帧（不产生可见文字），文案只推一次。
     *
     * @param progress      下游推送
     * @param participant   本参与者身份
     * @param routeLine     本子路由行；仅用于归属前的可见依据（由调用方单独推一次）
     * @param waitingChoice true 表示本子属于可停等串行链：它产出的选项要标成「等待用户」，
     *                      前端据此把下一句当作回复而不是新一轮提问
     * @return 包装后的推送；progress 为空时返回 null
     */
    static TrialProgress participantBound(TrialProgress progress, ParticipantView participant, String routeLine,
                                           boolean waitingChoice) {
        if (progress == null) {
            return null;
        }
        // 先声明「这一步开始」：前端据此立刻出块，先于任何思考 / 工具
        progress.beginParticipant(participant);
        String id = participant.id();
        // 只有「再跑一层业务方案」才有本轮计划 / 步骤；计划帧是方案段与成员卡的触发点
        boolean schemeLayer = ParticipantView.KIND_SCHEME.equals(participant.kind());
        return new TrialProgress() {
            /**
             * 这次增量归本包装器。内层已经声明过时只转发，不再改挂成自己。
             *
             * @param forward 交给下游的动作
             */
            private void emit(Runnable forward) {
                NestedAttribution.emit(() -> progress.attributeParticipant(id), forward);
            }

            @Override
            public void phase(String phase) {
                progress.phase(phase);
            }

            @Override
            public void route(String summary) {
                emit(() -> progress.route(summary));
            }

            @Override
            public void reasoning(String delta) {
                emit(() -> progress.reasoning(delta));
            }

            /** 汇总这类「先推标记再推思考」的增量同样要带归属，但不再重推泳道文案。 */
            @Override
            public void reasoningPinned(String delta) {
                emit(() -> progress.reasoningPinned(delta));
            }

            /** 更深一层的参与者（方案内部子专家）开始：必须原样透传，否则内层块出不来。 */
            @Override
            public void beginParticipant(ParticipantView nested) {
                progress.beginParticipant(nested);
            }

            /**
             * 内层方案的本轮计划：必须原样转发给直播出口。
             *
             * <p>为什么必须覆写：默认实现是空操作。内层方案的计划帧只走
             * {@code MaRoundPlanJournal} 落库，实时画面完全依赖这一路；漏掉后入口卡之后
             * 不再出本轮方案段，正在跑的成员卡也跟着消失，而刷新回放（读落库事件）却完整——
             * 正是「直播丢段、回放却有」。只对方案参与者转发，单 Agent / 工作流保持原口径。
             *
             * @param plan 计划快照
             */
            @Override
            public void plan(PlanView plan) {
                if (schemeLayer) {
                    progress.plan(plan);
                }
            }

            /**
             * 内层方案的单步推进：与计划同一路，直播里的计划光标与步骤状态才会前进。
             *
             * @param step 单步快照
             */
            @Override
            public void step(StepView step) {
                if (schemeLayer) {
                    progress.step(step);
                }
            }

            /** 更深一层的归属切换：原样透传，重叠的 id 由下游实现去重。 */
            @Override
            public void attributeParticipant(String participantId) {
                progress.attributeParticipant(participantId);
            }

            @Override
            public void toolStart(String name) {
                emit(() -> progress.toolStart(name));
            }

            @Override
            public void tool(String name, String arguments, String result, boolean success) {
                emit(() -> progress.tool(name, arguments, result, success));
            }

            @Override
            public void assistant(String delta) {
                emit(() -> progress.assistant(delta));
            }

            /**
             * 撤回一段已按正文推出去的字：同样先切回本子，前端才知道从哪张卡上抹。
             *
             * <p>漏掉这个覆写，静音包装/参与者包装就会把撤回吞掉，
             * 中途说明会一直留在成员卡正文里，直到收尾才被整段结论盖住。
             *
             * @param text 需要从正文尾部撤回的文本
             */
            @Override
            public void assistantRetracted(String text) {
                emit(() -> progress.assistantRetracted(text));
            }

            /** 参与者整段结论：先切回本子，正文才会挂到这个名字下。 */
            @Override
            public void deliverParticipantConclusion(String conclusionLine, String text) {
                emit(() -> progress.deliverParticipantConclusion(conclusionLine, text));
            }

            /**
             * 参与者终态：原样透传，但先切回本子。
             *
             * <p>为什么必须覆写：默认实现是空操作，漏了它「开过 begin 的块」永远收不了口，
             * 页面只能等整轮 done 才把所有卡一起放下来——正是「汇总落屏、前面空壳同时闪现」。
             * 不在这里补自己的 done：收口时机由上层（成功收尾 / 失败分支）统一给，
             * 避免同一位参与者被推两条终态。
             */
            @Override
            public void endParticipant(ParticipantView finished, String state, String note) {
                ParticipantView who = finished == null ? participant : finished;
                emit(() -> progress.endParticipant(who, state, note));
            }

            /** 内层方案的收口通道不绕过归属控制：外层自己会在需要时再包一层。 */
            @Override
            public TrialProgress conclusionChannel() {
                return progress;
            }

            /**
             * 产物：先切回本子再透传，并在产生处补上作者。
             *
             * <p>工具回调只拿得到文件名与体积；直播帧若不带身份，前端只能按
             * 「最后一位参与者」猜宿主，文件就会先挂到工作流卡上再改挂。
             * 这里补的是同一份身份，落库侧由 {@code stampFileOwners} 再确保一次。
             */
            @Override
            public void file(GeneratedFile file) {
                GeneratedFile owned = file == null ? null : file.withOwner(id, participant.name());
                emit(() -> progress.file(owned));
            }

            /**
             * 结构化选项：与文件同一套归属纪律——先切回本子再透传，
             * chips 才会挂到这一位专家的气泡下面，而不是上位块。
             */
            @Override
            public void choice(AgentChoice choice) {
                choice(choice, null);
            }

            @Override
            public void choice(AgentChoice choice, Long eventId) {
                // 可停等串行链：直播帧也标 waiting，前端才能把下一句识别成对这位专家的回复
                AgentChoice payload = waitingChoice && choice != null ? choice.awaiting() : choice;
                emit(() -> progress.choice(payload, eventId));
            }

            @Override
            public void choiceRetract() {
                emit(progress::choiceRetract);
            }

            /**
             * 工作流执行卡片：先切回本子再透传，卡片才会挂在这一位工作流名下。
             *
             * <p>工作流没有 token，卡片是它在消息流里的**唯一可见载体**；
             * 漏掉这个覆写会让整张卡片在实时流里凭空消失（落库回放却有）。
             */
            @Override
            public void workflow(WorkflowRunView view) {
                emit(() -> progress.workflow(view));
            }

            /** 子计划待批也是本子的事件：先切回本子再透传。 */
            @Override
            public void childPlanPending(ChildPlanPendingView pending) {
                emit(() -> progress.childPlanPending(pending));
            }
        };
    }

    /**
     * 取参与者身份：与开跑时 {@link #participantOf} 同一套 id / kind / routeKey。
     *
     * <p><b>只在执行现场调用</b>（嵌套深度与 begin 当时一致）。子执行结束、{@link MaNestedContext}
     * 已弹出之后不要再调它——那时深度会退化成 0、父键丢成 root，落库就成了 {@code p-0-root-*}。
     * 结果对象请用 {@link ChildOutcome#withParticipant(ParticipantView)} 带上开跑时算好的那一份。
     *
     * <p>跳过、没有候选时返回 null，不给没开跑的人补一张卡。
     *
     * @param intent 子意图；可空
     * @return 参与者身份；无法识别时 null
     */
    static ParticipantView viewOf(RoutedIntent intent) {
        if (intent == null || intent.candidate() == null) {
            return null;
        }
        return participantOf(intent, intent.candidate());
    }

    /**
     * 取一次子调用的参与者身份。
     *
     * <p>类型决定前端角标与分块：方案（MA）单列一块、工作流只报状态、其余按专家。
     *
     * <p>id 必须带「深度 + 父方案路由键 + 本子路由键」：两层方案都分了同名子专家（如 policy）时，
     * 只用 {@code p-policy} 会被实时写侧的 {@code participants.putIfAbsent} 当成同一个人，
     * 第二张卡永远收不到 begin，页面就只能等收尾回放补。同一套算法用于直播、落库与回放，
     * 不在前端补 id。
     *
     * @param intent 子意图（含 route_key）
     * @param hit    命中的候选
     * @return 参与者身份
     */
    static ParticipantView participantOf(RoutedIntent intent, Candidate hit) {
        String key = intent.candidate().route().getRouteKey();
        String trimmedKey = key == null ? "" : key.trim();
        String leaf = !trimmedKey.isEmpty() ? trimmedKey : commonIdOf(hit);
        String id = participantIdOf(MaNestedContext.depth(), MaNestedContext.parentKey(), leaf);
        String name = RouterTexts.childLabel(hit.agent());
        int depth = MaNestedContext.depth();
        if (hit.isMaTarget()) {
            return ParticipantView.scheme(id, name, key, depth);
        }
        if (hit.isWorkflowTarget()) {
            return new ParticipantView(id, name, ParticipantView.KIND_WORKFLOW, key, depth);
        }
        return ParticipantView.agent(id, name, key, depth);
    }

    /**
     * 拼参与者稳定 id：{@code p-<depth>-<父方案键|root>-<叶子键>}。
     *
     * <p>父方案键来自 {@link MaNestedContext} 的栈顶；根层没有父方案时固定写 root，
     * 保证格式统一、可复现，也避免出现 {@code p-0--policy} 这种双横线。
     *
     * <p>公开给停等补写复用：续跑 / 停等时要用<b>同一个</b>函数算出方案卡 id，
     * 否则回放里会多出一张挂不上父的方案卡。
     *
     * @param depth     嵌套层数
     * @param parentKey 当前层方案路由键；根层为空
     * @param leafKey   本子路由键（没有 route_key 时用 Agent 主键）
     * @return 同一轮内唯一的参与者 id
     */
    static String participantIdOf(int depth, String parentKey, String leafKey) {
        int safeDepth = Math.max(0, depth);
        String parent = parentKey == null || parentKey.isBlank() ? "root" : parentKey.trim();
        String leaf = leafKey == null || leafKey.isBlank() ? "unknown" : leafKey.trim();
        return "p-" + safeDepth + "-" + parent + "-" + leaf;
    }

    /**
     * 没有 route_key 时的叶子键：Agent 主键优先，保证直播与回放算出同一个 id。
     *
     * @param hit 命中的候选
     * @return 非空叶子键
     */
    static String commonIdOf(Candidate hit) {
        Long agentId = hit.agent() == null ? null : hit.agent().getId();
        return agentId == null ? "unknown" : String.valueOf(agentId);
    }
}
