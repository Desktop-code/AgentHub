/**
 * 把试跑事件收成对话时间线。所属域：runtime。
 * 同一轮的思考、工具和回答进同一张助手卡片。没有正文的思考不生成块。
 */
import type {
  AssistantBlock,
  ChatTurn,
  TrialChoiceView,
  TrialEvent,
  TrialFileView,
  TrialPlanCursor,
  TrialPlanJoin,
  TrialPlanMember,
  TrialPlanView,
  TrialPreprocessView,
  TrialStepView,
  TrialWorkflowLimitsView,
  TrialWorkflowNodeView,
  TrialWorkflowStepView,
  TrialWorkflowView,
  TrialWorkspaceConflictView
} from '@/types/runtime'
import { readUserMessage } from './userMessageImages.ts'
import { nextBlockId } from './trialTimeline.ts'
import { readSandboxMarker } from './sandboxMarker.ts'
import { workspaceConflictReceiptOf } from './workspaceConflictContext.ts'
import {
  isChildDispatchLine,
  isMainJudgmentLine,
  isMemberHandoffLine,
  isReworkHandoffLine,
  parseChildTitle as parseFixedChildTitle,
  parseRouteParticipant,
  reworkHandoffTargetOf
} from './workbench/workbenchRouteText.ts'

/**
 * 按 seq 回放。用户单独成气泡，其后的步骤并进一张助手卡片。
 * @param events 同一会话的事件，顺序不限
 * @return 对话区条目
 */
export function turnsFromEvents(events: TrialEvent[]): ChatTurn[] {
  const ordered = [...events].sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
  const turns: ChatTurn[] = []
  let assistant: ChatTurn | undefined
  // 上一条 begin 身份：其后的思考 / 工具 / 正文归它，直到下一条身份行。没有身份行就不认人。
  let active: ReplaySpeaker | undefined
  /*
   * 本轮出现过的 begin 身份（按展示名登记）。
   *
   * <p>回放只有 begin 帧带身份；同一 id 的再次上场后端不再重发 begin，
   * 打回 / 复检的过程块就只剩「上一条 begin 的人」。路由行里点名了真正上场的那位
   * （「本轮计划 n/m · X」「交回 X」「交给 Y 复检」），据此找回它的 id / 名字，
   * 后续正文才不会全被挂到闸门那位身上，再上场的成员卡也就不会是空壳。
   */
  const speakers = new Map<string, ReplaySpeaker>()
  // 本轮是否已经出现过入口身份：没出现过却先来一位专家 / 工作流，说明这是断点续作，不是又判了一次入口
  let turnHasEntry = false
  for (const item of ordered) {
    if (item.eventType === 'user') {
      // 附图在摘要清单里，正文仍是原话。只发图时正文为空，气泡仍要留下。
      const message = readUserMessage(item.contentText, item.summary)
      assistant = undefined
      active = undefined
      turnHasEntry = false
      if (message.text || message.images.length || message.attachments.length) {
        turns.push(userTurn(item.id, message.text, message.images, message.attachments))
      }
      continue
    }
    if (item.eventType === 'participant') {
      const who = readParticipantEvent(item)
      // 只认 begin 建块：begin=false 是「后续正文归谁」，不新建成员卡
      if (who?.begin) {
        active = who
        /*
         * 只登记「能被交回 / 复检点名的执行成员」：入口、方案主、汇总与工作流都不是
         * 机械交接的目标，登记进来只会在最长名匹配里抢人。
         */
        const speakerName = (who.name || '').trim()
        const speakerKind = who.kind || ''
        if (speakerName && speakerKind !== 'gateway' && speakerKind !== 'scheme'
          && speakerKind !== 'scheme-main' && speakerKind !== 'conclusion'
          && speakerKind !== 'workflow') {
          speakers.set(speakerName, who)
        }
        if (who.kind === 'gateway') {
          turnHasEntry = true
          assistant = ensureReplayTurn(turns, assistant, item.id)
          assistant.entryParticipantId = who.id
          /*
           * 入口名一并落到轮上：虚拟根试跑只有这一帧带本轮方案名，
           * 方案身份块不会出现；协调人卡片标题靠它兜底（主页入口名不会被误用，投影会比对方案主键）。
           */
          assistant.entryParticipantName = who.name
        } else if (who.kind === 'workflow' && replayHasWaitingCard(assistant, who)) {
          /*
           * 等待回复的续跑（库里没有新的用户消息可作分隔）：这条身份紧跟上一轮的等待卡。
           * 必须另起一张续作轮，不能并回等待那一轮：并回去旧卡就无法被
           * {@link absorbWaitingWorkflowCards} 收走，等待正文也会留在同一条消息里。
           */
          assistant = ensureReplayTurn(turns, undefined, item.id)
          assistant.continuation = true
        } else if (who.kind !== 'conclusion' && !assistant) {
          /*
           * 本轮第一条身份就是专家 / 工作流：这是「等待回复续跑」或「点选项续作」。
           * 后端不会为这种轮次推入口身份，也没有入口判定；回放同样不能凭一条 begin 占位
           * 反推出「智能网关 → X」。标记续作轮，投影层据此不合成入口块。
           */
          assistant = ensureReplayTurn(turns, assistant, item.id)
          if (!turnHasEntry) {
            assistant.continuation = true
          }
        }
      } else {
        /*
         * 参与者终态（begin=false + state）：把「这一位已经结束」落到它自己的 route 块上。
         * 进行中一轮的内存快照现在带这一帧；缺了它，刷新后所有成员只能等整轮收尾才停转。
         * 只收口已经存在的助手轮，不凭一条终态凭空造轮。
         */
        const end = readParticipantEnd(item)
        if (end && assistant) {
          appendParticipantEnd(assistant, end)
        } else {
          /*
           * 纯归属切换（begin=false 且无 state）：并行两路交替流式时，快照 / 落库
           * 会在正文前补一帧「后面这段归谁」。回放必须跟着换人，否则后到的增量
           * 会整段挂到最近一次 begin 的那位名下，另一路只剩碎片。
           * 只换 active，不建块、不登记交接目标。
           */
          const switched = readParticipantSwitch(item)
          if (switched) {
            active = switched
          }
        }
      }
      const block = participantBeginBlock(item)
      if (!block) {
        continue
      }
      assistant = ensureReplayTurn(turns, assistant, item.id)
      pushBlock(assistant, block, item.sessionId)
      continue
    }
    const block = blockFromEvent(item)
    if (!block) {
      continue
    }
    /*
     * 路由行里点名的那一位就是接下来说话的人（MA 计划每步的上场行、打回 / 复检交接行）。
     * 回放的正文没有身份列，同一 id 再次上场也不会重发 begin：不在这里换人，
     * 打回后的修复正文会全挂到闸门那位身上，再上场的成员卡就只剩一个空标题。
     */
    const announced = replayRouteSpeaker(block, active, speakers)
    if (announced) {
      active = announced
      applyReplaySpeaker(block, announced)
    } else {
      // 落库的思考 / 正文不带身份列：跟着上一条 participant 行走，不从路由文案猜作者
      carryReplayIdentity(block, active)
    }
    assistant = ensureReplayTurn(turns, assistant, item.id)
    pushBlock(assistant, block, item.sessionId)
    if (block.kind === 'error') {
      assistant.status = 'error'
      assistant.phase = 'error'
    }
  }
  // 等待回复续跑：把上一轮那张「停在询问」的卡收到续跑轮这一张上，避免同一条运行出现两张卡
  absorbWaitingWorkflowCards(turns)
  return turns
}

/**
 * 续跑轮接管上一轮的等待卡：同一条工作流只保留续跑轮这一张执行卡。所属域：runtime（前端）。
 *
 * <p>为什么必须跨轮收口：用户回答后时间线多了一轮（先是用户气泡，再是助手轮），
 * 助手轮里的工作流快照是**同一条运行**的完整节点表（含已经结束的询问节点）。
 * 若两轮各画一张卡，页面上就是「旧的还在问、下面又起一条从第一个条件节点开始的执行流」，
 * 看起来像入口新分发了一条运行——实际并没有。
 *
 * <p>接管条件（缺一不可）：
 * <ul>
 *   <li>本轮是续作轮（{@code continuation=true}）；</li>
 *   <li>本轮确有工作流卡；</li>
 *   <li>更早的某轮有一张**同编码且仍在等待回复**的卡（卡片头或任一节点 WAITING_REPLY）。</li>
 * </ul>
 * 已完成 / 失败 / 取消的旧卡不动；单专家的选项续作没有工作流卡，也不会被接管。
 *
 * <p>接管的动作只是「把旧卡拿掉」，不搬动新卡：新卡本来就带着完整节点表与续跑种子正文
 * （问句在种子里），因此执行卡仍在续跑轮上继续往下长，旧选项随旧卡一起消失。
 * 旧轮里那段等待正文一同去掉，避免问句在两处重复；旧轮其余内容（入口卡、身份行）原样保留。
 *
 * @param turns 时间线（原地修改）
 * @return true 表示确实接管过，调用方需要刷新这一轮之外的投影
 */
export function absorbWaitingWorkflowCards(turns: ChatTurn[]): boolean {
  let changed = false
  for (let i = 0; i < turns.length; i += 1) {
    const turn = turns[i]
    if (!turn || turn.role !== 'assistant' || turn.continuation !== true) {
      continue
    }
    const fresh = (Array.isArray(turn.blocks) ? turn.blocks : [])
      .filter((block) => block?.kind === 'workflow' && !!block.workflow)
    for (const card of fresh) {
      const target = card.workflow as TrialWorkflowView
      const hostIndex = findWaitingCardHost(turns, i, target)
      if (hostIndex < 0) {
        continue
      }
      const host = turns[hostIndex]
      const waiting = waitingCardOf(host, target)
      /*
       * 只有「等待的那个节点在新卡里已经结束 / 正在跑」才算同一条运行续上了。
       * 若它变成 SKIPPED / PENDING，说明这句回复被当成新问题、新开了一条运行并跳过了询问；
       * 这时绝不能收旧卡，否则会把「真的又开了一条运行」藏起来。
       */
      if (!waiting || !continuedSameRun(waiting, target, hasUserTurnBetween(turns, hostIndex, i))) {
        continue
      }
      const takenAnswer = (target.answer || '').trim()
      const blocks = Array.isArray(host.blocks) ? host.blocks : []
      // 先定位旧卡：只有它之后的等待正文才跟着卡走，卡之前的入口 / 推理块一字不动
      const cardIndex = blocks.findIndex(
        (block) => block?.kind === 'workflow' && block.workflow && sameWorkflow(block.workflow, target)
      )
      if (cardIndex < 0) {
        continue
      }
      host.blocks = blocks.filter((block, index) => {
        if (index === cardIndex) {
          // 只拿掉这一张卡：同轮别的卡（例如入口卡）与后续轮次都不受影响
          return false
        }
        if (index <= cardIndex || block?.kind !== 'assistant') {
          return true
        }
        /*
         * 旧轮的等待正文与旧卡是同一份内容：卡片带正文时投影本来就把这段藏起来，
         * 卡被拿走后它会变成一段孤立正文（问句在续跑种子里已有一份）。
         * 只清卡片之后、且是纯正文的那几块；更早的文本属于入口 / 前序说明，保留。
         */
        if (takenAnswer) {
          return false
        }
        /*
         * 残缺卡没有正文可接：只把「等待你的回复」那句平台提示带走，
         * 否则它会以一条孤立说明的形式留在旧轮里，看起来像还在等。
         */
        return !(target.degraded && (block.text || '').includes('等待你的回复'))
      })
      // 已结算轮次的投影签名被缓存过：改块后必须让投影重算，否则旧卡还会留在页面上
      host.revision = (host.revision ?? 0) + 1
      changed = true
    }
  }
  return changed
}

/**
 * 找本轮之前最近一张「同一工作流、仍在等待回复」的卡所在轮。
 *
 * @param turns  时间线
 * @param before 续跑轮下标（只往前找）
 * @param target 续跑轮上的新卡（按编码 / 名字认同一张）
 * @return 旧卡的轮下标；没有为 -1
 */
function findWaitingCardHost(turns: ChatTurn[], before: number, target: TrialWorkflowView): number {
  for (let i = before - 1; i >= 0; i -= 1) {
    const turn = turns[i]
    if (!turn || turn.role !== 'assistant') {
      continue
    }
    for (const block of Array.isArray(turn.blocks) ? turn.blocks : []) {
      if (block?.kind === 'workflow' && block.workflow
        && sameWorkflow(block.workflow, target) && workflowWaitsReply(block.workflow)) {
        return i
      }
    }
  }
  return -1
}

/**
 * 取某一轮里「同一工作流、仍在等待回复」的那张卡。
 *
 * @param turn   候选轮（只认助手轮）
 * @param target 续跑轮上的新卡（按编码 / 名字认同一张）
 * @return 旧卡视图；没有为 undefined
 */
function waitingCardOf(turn: ChatTurn, target: TrialWorkflowView): TrialWorkflowView | undefined {
  if (!turn || turn.role !== 'assistant') {
    return undefined
  }
  for (const block of Array.isArray(turn.blocks) ? turn.blocks : []) {
    if (block?.kind === 'workflow' && block.workflow
      && sameWorkflow(block.workflow, target) && workflowWaitsReply(block.workflow)) {
      return block.workflow
    }
  }
  return undefined
}

/**
 * 两轮之间是否夹着一条新的用户提问。
 *
 * <p>工作流的「回复」不落用户气泡（点选与输入框续跑都不插 USER 事件），
 * 因此旧等待卡与续跑轮之间不该有用户轮。若真有，说明用户是在这之后重新开了话题——
 * 那时即便新卡上同一个节点也是 SUCCESS，也不能把上一轮那张卡当成「同一条运行的续跑」收掉。
 *
 * @param turns 时间线
 * @param from  旧卡所在轮的下标（不含）
 * @param to    续跑轮下标（不含）
 * @return true 表示中间存在用户轮
 */
function hasUserTurnBetween(turns: ChatTurn[], from: number, to: number): boolean {
  for (let i = from + 1; i < to; i += 1) {
    if (turns[i]?.role === 'user') {
      return true
    }
  }
  return false
}

/**
 * 续跑卡是否确实接着那张等待卡往下走（判定「同一条运行」的可证据化口径）。
 *
 * <p>等待中的节点在续跑后必然被回复收口：状态只会是 SUCCESS（已结束）或 RUNNING（正在跑）。
 * 若在新卡里找不到同编码节点，或它变成 SKIPPED / PENDING，就不是同一条运行的续跑——
 * 多半是这句回复被当成新问题、新运行直接跳过了询问。此时收掉旧卡会把问题藏起来。
 *
 * <p><b>已答复的旧卡同样要认</b>：刷新那一刻读到的骨架可能已被服务端按库里真实状态校准
 * （{@code WorkflowCardRebuilder}：询问节点改成 SUCCESS、卡片级 choice 被清），
 * 于是旧卡上**一个 WAITING_REPLY 节点都不剩**。若只认「还在等」，这条旧卡就收不走，
 * 同一次运行会在时间线上留下两张卡：上面一张停在旧的节点进度上、下面一张是新的运行中卡片。
 * 这类旧卡的证据改成「已被答复」的那几个节点（节点上记着 {@code reply}），
 * 它们在新卡里同样必须是 SUCCESS / RUNNING。
 *
 * <p>已答复旧卡的放行还要求「中间没有新的用户提问」：那条用户轮说明用户已经重新开了话题，
 * 新卡很可能是另一条运行，不能借同编码把上一轮的历史卡收掉。
 *
 * @param waiting      旧卡（同一工作流、卡片头仍停在等待，可能已被校准成「已答复」）
 * @param fresh        续跑轮上的新卡
 * @param userAskedNew true 表示两轮之间夹着新的用户提问（只在「已答复旧卡」这条兜底上生效）
 * @return true 表示同一个等待节点已被答复并继续
 */
function continuedSameRun(waiting: TrialWorkflowView, fresh: TrialWorkflowView, userAskedNew = false): boolean {
  /*
   * 残缺卡（历史事件被截断）没有节点表可用：摘要反推出的终态就是证据——
   * 这一条运行确实已经结束在后续状态，同一条运行就被这句话续上了。
   * 不放行的话，上一轮的等待卡会留在页面上，看起来像又问了一遍。
   */
  if (fresh.degraded) {
    const status = (fresh.status || '').toUpperCase()
    return status === 'SUCCESS' || status === 'FAILED' || status === 'CANCELLED'
  }
  const oldNodes = Array.isArray(waiting.nodes) ? waiting.nodes : []
  const waitingCodes = oldNodes
    .filter((node) => (node?.status || '').toUpperCase() === 'WAITING_REPLY')
    .map((node) => (node?.code || '').trim())
    .filter(Boolean)
  /*
   * 旧卡已被校准成「已答复」：改认它上面记着回复的节点。
   * 先看仍在等待的节点（原始骨架），没有再退到已答复节点（校准过的骨架）。
   */
  const answeredCodes = userAskedNew
    ? []
    : oldNodes
        .filter((node) => (node?.reply || '').trim().length > 0)
        .map((node) => (node?.code || '').trim())
        .filter(Boolean)
  const codes = waitingCodes.length ? waitingCodes : answeredCodes
  if (!codes.length) {
    return false
  }
  const freshNodes = Array.isArray(fresh.nodes) ? fresh.nodes : []
  return codes.every((code) => {
    const node = freshNodes.find((item) => (item?.code || '').trim() === code)
    const status = (node?.status || '').toUpperCase()
    return status === 'SUCCESS' || status === 'RUNNING'
  })
}

/**
 * 卡片是否仍停在「等待用户回复」：卡片头 WAITING_REPLY，或任一节点 WAITING_REPLY。
 *
 * <p>直播里节点先落等待、卡片头稍后才收口，只看卡片头会漏掉那一拍。
 *
 * @param view 工作流卡片视图
 * @return true 表示这张卡还在等人回复
 */
function workflowWaitsReply(view: TrialWorkflowView | undefined): boolean {
  if (!view) {
    return false
  }
  if ((view.status || '').toUpperCase() === 'WAITING_REPLY') {
    return true
  }
  return (Array.isArray(view.nodes) ? view.nodes : [])
    .some((node) => (node?.status || '').toUpperCase() === 'WAITING_REPLY')
}

/**
 * 本轮是否已有一张「同一工作流、仍停在等待回复」的卡。所属域：runtime（前端回放）。
 *
 * <p>工作流停等的回复不再落成用户消息，回放时续跑身份会紧跟在旧等待卡之后。
 * 用它识别这个轮边界：另起一张续作轮，旧卡才能被 {@link absorbWaitingWorkflowCards} 收走，
 * 等待正文也不会和续跑结果挤在同一条消息里。
 *
 * @param turn 当前助手轮；可空
 * @param who  刚读到的 participant begin 身份
 * @return true 表示这条身份是同一工作流的续跑，应当另起一轮
 */
function replayHasWaitingCard(turn: ChatTurn | undefined, who: ReplaySpeaker & { routeKey?: string }): boolean {
  if (!turn) {
    return false
  }
  const code = (who.routeKey || '').trim()
  const name = (who.name || '').trim()
  return (Array.isArray(turn.blocks) ? turn.blocks : []).some((block) => {
    if (block?.kind !== 'workflow' || !block.workflow || !workflowWaitsReply(block.workflow)) {
      return false
    }
    return code
      ? (block.workflow.code || '').trim() === code
      : (block.workflow.name || '').trim() === name
  })
}

/**
 * 本轮真正代表「入口判了一次路由」的文案。所属域：runtime（前端）。
 *
 * <p>为什么不能把所有 `route` 块都算进来：participant begin 帧也会被投影成一条
 * 「路由到 X」占位块（见 {@link participantBeginBlock}），它只负责把卡片挂到参与者，
 * 不是入口判定。等待回复续跑 / 点选项续作时，后端只推这条身份 begin，
 * 若把它当成入口路线，投影层就会凭空合成「智能网关 → X」「已分发给 X」——
 * 页面上看起来像是入口又新开了一条运行，实际仍是同一条。
 *
 * <p>新问题轮保留 begin 占位：那一轮本来就有入口身份帧，占位只是把目标名提前带出来，
 * 不会多造一次入口判定；续作轮才必须排除，因为整轮根本没有入口。
 *
 * @param blocks       本轮聊天块；可空
 * @param continuation 是否断点续作轮（等待回复续跑 / 点选项续作）
 * @return 入口投影可用的路由文案；续作轮排除 begin 占位
 */
export function entryRouteTextsOf(blocks: AssistantBlock[] | undefined, continuation = true): string[] {
  return (Array.isArray(blocks) ? blocks : [])
    .filter((block) => block && block.kind === 'route' && (!continuation || block.begin !== true))
    .map((block) => block.text)
}

/** 回放里当前说话人：来自 event_type=participant 的 begin 帧。depth 随帧保留，缺了不补。 */
type ReplaySpeaker = { id: string; name: string; kind: string; depth?: number }

/**
 * 回放轮次不存在时补一张已结束的助手卡。
 *
 * @param turns     已收好的对话
 * @param assistant 当前助手轮；已有则原样返回
 * @param eventId   用来生成卡片 key 的事件 id
 * @return 当前助手轮
 */
function ensureReplayTurn(turns: ChatTurn[], assistant: ChatTurn | undefined, eventId: number): ChatTurn {
  if (assistant) {
    return assistant
  }
  // 历史回放已是终态，phase 必须 done，禁止一直显示「任务规划中」
  const created = assistantTurn(`e-${eventId}`, 'done')
  created.phase = 'done'
  turns.push(created)
  return created
}

/**
 * 把上一条参与者身份贴到本块上。
 *
 * <p>入口身份可以贴到随后的判定推理上（入口块按 id 认领）。
 * 汇总身份不贴：那一段靠「方案结论：」标记进结论卡，贴到专家上会串块。
 * 路由行只在名字对得上当前参与者时贴，避免把上一位的 id 盖到下一位的「路由到」上；
 * 例外是方案主的短交接（scheme-main）：它那句不是「路由到 X」，解析不出名字，
 * 但这一句就是它的 route，直接按上一条身份认领，思考才挂得上去。
 *
 * @param block  本事件转出的块
 * @param active 上一条 begin 身份；没有则本块保持无身份
 */
function carryReplayIdentity(block: AssistantBlock, active: ReplaySpeaker | undefined) {
  if (!active || block.participantId || active.kind === 'conclusion') {
    return
  }
  if (block.kind === 'route') {
    if (active.kind === 'gateway') {
      return
    }
    /*
     * 主及时纠错的短交接：后端用独立参与者推「身份 → 短句 → 判定思考」，短句没有成员名。
     *
     * <p>但「方案主身份还亮着、下一位成员已经开始」的机械行不能跟着它走：
     * 「修复完成，交给 X 复检」「未通过检查，交回 X」「重新检查 · X」都是成员自己的上场行，
     * 交给这条短句后，后续正文会全并进上一位成员的旧卡（补人之后的检查因此并进回执上面那张旧卡）。
     * 只有判定短句（「无严重偏离，交给 X」等）才算这条主身份的话。
     */
    if (active.kind === 'scheme-main') {
      if (isMemberHandoffLine(block.text) && !isMainJudgmentLine(block.text)) {
        return
      }
      applyReplaySpeaker(block, active)
      return
    }
    const name = parseRouteParticipant(block.text)?.name || ''
    if (!name || name !== active.name) {
      return
    }
    applyReplaySpeaker(block, active)
    return
  }
  // 工作流快照跟着当时的 begin 走；对不上卡片时投影再按名字 / 编码对
  if (block.kind === 'workflow') {
    applyReplaySpeaker(block, active)
    if (!block.participantKind) {
      block.participantKind = 'workflow'
    }
    return
  }
  if (
    block.kind !== 'reasoning' &&
    block.kind !== 'tool' &&
    block.kind !== 'assistant' &&
    block.kind !== 'file' &&
    block.kind !== 'choice' &&
    block.kind !== 'error'
  ) {
    return
  }
  applyReplaySpeaker(block, active)
}

/**
 * 路由行里点名的上场成员（回放专用）。所属域：runtime（前端回放）。
 *
 * <p>为什么需要：后端的身份帧只在某位成员**第一次**上场时落一条 begin；
 * 打回 / 复检让同一位再次上场时不再重发 begin。回放只认 begin 换人，
 * 于是这次修复的思考、工具与正文全贴在闸门那位名下——再上场的成员卡只剩空标题。
 *
 * <p>只认两种真实写法，都是平台自己写的「这一位开始作答」：
 * <ul>
 *   <li>派工上场行：`本轮计划 2/5 · 游戏实现（game_implement）`（见 {@link parseRouteParticipant}）；</li>
 *   <li>机械交回行：`未通过检查，交回游戏实现`、`修复完成，交给游戏体验检查复检`；
 *       目标名从已登记的 begin 身份里取最长匹配，不在本层另写文案规则。</li>
 * </ul>
 * 主及时纠错的短句不在此列：那句是方案主自己的 note，成员的上场由随后的路由行带出。
 *
 * @param block    本事件转出的块
 * @param active   当前说话人
 * @param speakers 本轮已登记的 begin 身份（展示名 → 身份）
 * @return 接下来说话的人；不是换人路由行、或目标就是当前说话人时 undefined
 */
function replayRouteSpeaker(
  block: AssistantBlock,
  active: ReplaySpeaker | undefined,
  speakers: Map<string, ReplaySpeaker>
): ReplaySpeaker | undefined {
  if (block.kind !== 'route' || !speakers.size) {
    return undefined
  }
  const text = (block.text || '').trim()
  if (!text) {
    return undefined
  }
  /*
   * 方案主的判定短句不是成员上场行，不能拿它换人（会把整轮纠错当成二次上场）。
   * 只挡这三句：派工 / 交回 / 复检行虽然也常紧跟在判定短句后面、块上还沿用着方案主身份，
   * 但它们确实是「这一位开始作答」——补人之后的检查正是因为这里被挡住，
   * 才把正文并进了回执上面那张旧检查卡。
   */
  if ((active?.kind || '') === 'scheme-main' && isMainJudgmentLine(text)) {
    return undefined
  }
  const name = (parseRouteParticipant(text)?.name || '').trim()
    || reworkHandoffTargetOf(text, speakers.keys())
  if (!name) {
    return undefined
  }
  const who = speakers.get(name)
  if (!who || who.name === (active?.name || '')) {
    return undefined
  }
  return who
}

/**
 * 把 begin 帧上的身份、kind、depth 贴到块上。已有的不覆盖。
 *
 * @param block  本事件转出的块
 * @param active 上一条 begin 身份
 */
function applyReplaySpeaker(block: AssistantBlock, active: ReplaySpeaker) {
  block.participantId = active.id
  block.participantName = active.name
  if (!block.participantKind && active.kind) {
    block.participantKind = active.kind
  }
  if (block.participantDepth == null && typeof active.depth === 'number') {
    block.participantDepth = active.depth
  }
}

/** 收尾事件类型：助手正文或失败说明。出现任一即表示这一轮已结束 */
const CLOSED_EVENT_TYPES = new Set(['assistant', 'error'])

/**
 * 计划事件里的「本轮已收束」状态。
 * 待批准（PENDING）、已取消（REJECTED）、已完成（DONE）都不会再有后续助手正文；
 * 只有 EXECUTING / FAILED 仍可能跟着步骤与终答，故不在此列。
 * 不加这条判断时，停在待批准的轮次会被当成「还在跑」而一直空转轮询。
 */
const CLOSED_PLAN_STATES = new Set(['PENDING', 'REJECTED', 'DONE'])

/**
 * 事件流是否还有未收尾的一轮。
 * 后端在本轮开始时只落 user；思考、工具、助手正文都要等本轮跑完才入库。
 * 因此判据是「最后一条 user 之后还没有 assistant / error」，而不是只看末尾事件类型——
 * 末尾若再跟一条 system（装配说明、子 Agent 失败提示），用末尾判断会把已结束的轮次误判成进行中。
 * @param events 同一会话已落库事件，顺序不限
 * @return true 表示还应继续续订
 */
export function hasOpenTurn(events: TrialEvent[]): boolean {
  const ordered = [...events].sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
  let open = false
  for (const item of ordered) {
    if (item.eventType === 'user') {
      open = true
    } else if (CLOSED_EVENT_TYPES.has(item.eventType)) {
      open = false
    } else if (item.eventType === 'plan' && CLOSED_PLAN_STATES.has(parsePlan(item.contentText)?.state || '')) {
      // 计划停在待批准/已取消/已完成：这一轮没有后续正文，不能再续订
      open = false
    }
  }
  return open
}

/**
 * 这张工作流卡此刻是否**真的**还在等用户回复（判定口径，不是历史识别口径）。所属域：runtime（前端）。
 *
 * <p>为什么不能只看卡片头：刷新回放补全（{@code WorkflowCardRebuilder.fill}）会按库里
 * 真实状态校准节点，但**卡片头保留骨架里那一刻的 {@code WAITING_REPLY}**——
 * 它当时确实在等，改它会让「同一条运行的续跑」认不出来。于是刷新落在续跑中途时，
 * 卡片头说「等待输入」，节点却已经全部走过询问、选项也已被清掉：
 * <ul>
 *   <li>任一节点仍是 {@code WAITING_REPLY}：用户确实还没答，必须按「等回复」处理；</li>
 *   <li>卡片头不是 {@code WAITING_REPLY}：本来就不在等；</li>
 *   <li>卡片头写等待、没有任何节点表（历史事件被截断的残缺卡）：没有反证，仍按等待处理；</li>
 *   <li>其余（节点都已非等待、选项已清）：这一拍是「已答复、正在续跑」，不算在等。</li>
 * </ul>
 *
 * <p>与 {@link workflowWaitsReply} 的区别：那一条要认「这是一张等待卡」（历史卡接管用），
 * 所以保留卡片头口径；这一条只回答「现在还要不要用户回答」，
 * 供续订判定与输入框「下一句是答复还是新问题」使用。
 *
 * @param view 工作流卡片视图；可空
 * @return true 表示仍需用户回复
 */
export function workflowStillWaitingForReply(view: TrialWorkflowView | undefined): boolean {
  if (!view) {
    return false
  }
  const nodes = Array.isArray(view.nodes) ? view.nodes : []
  // 任一节点在等待：不论卡片头写什么，都必须按「等回复」处理
  if (nodes.some((node) => (node?.status || '').toUpperCase() === 'WAITING_REPLY')) {
    return true
  }
  if ((view.status || '').toUpperCase() !== 'WAITING_REPLY') {
    return false
  }
  // 卡片头写等待但没有节点表：拿不到反证，按仍在等处理（不把残缺卡当成已答复）
  if (!nodes.length) {
    return true
  }
  // 卡片头停在等待、节点都不在等：只要选项还在，就说明用户还没答
  return !!view.choice
}

/**
 * 这一轮上还有没有**真的在等回复**的方案选项。所属域：runtime（前端判定）。
 *
 * <p>为什么要判「轮次是否已收口」：失败 / 中断收口的那一轮可能仍残留
 * {@code waiting=true} 的旧选项块（选择没被答复就撞了轮数上限、或被停止）。
 * 只看选项标记的话，下一句提问会被当成「答复」发出去——前端不插用户气泡、
 * 正文落进那张旧卡，页面上就只剩右上角会话标题，中栏看不到用户那句话；
 * 刷新回放也不会补出来（那一次答复后端不落 USER 事件）。
 *
 * <p>入口与工作流不受影响：它们没有这种选项块，仍走各自既有判定。
 *
 * <p>回执已经写下、后端仍在等下一条内容时，选项块会同时带 reply 与 waiting。
 * 这一拍仍算等待：下一句是对这次询问的补充，不能另起一轮。
 *
 * @param turn 助手轮；可空
 * @return true 表示这一轮确实还在等用户回复
 */
export function turnStillWaitingChoice(turn: ChatTurn | undefined): boolean {
  if (!turn || turn.role !== 'assistant') {
    return false
  }
  // 已收口的失败 / 中断轮：轮上的 waiting 是历史残留，不再接回复
  if (turn.status === 'error' || turn.phase === 'error') {
    return false
  }
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  return blocks.some((block) => block?.kind === 'choice' && block.choice?.waiting === true)
}

/**
 * 这一轮是否停在「下一条再给内容」的回执之后，仍等用户把内容补上。
 *
 * <p>只认结构：询问卡已有回执，并且仍标 waiting。不看回执或下一句的固定文字。
 *
 * @param turn 助手轮；可空
 * @return true 表示下一句应作为补上的内容挂回这一轮
 */
export function turnAwaitingBroughtContent(turn: ChatTurn | undefined): boolean {
  if (!turnStillWaitingChoice(turn) || !turn) {
    return false
  }
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  return blocks.some((block) => block?.kind === 'choice'
    && !!(block.choice?.reply || '').trim()
    && block.choice?.waiting === true)
}

/**
 * 这张卡是否处于「询问已被答复、后续正在续跑」这一拍。所属域：runtime（前端判定）。
 *
 * <p>证据链（缺一不可，全部来自刀 B 校准后的骨架）：
 * <ol>
 *   <li>卡片头仍是骨架里的 {@code WAITING_REPLY}（历史语义，刀 B 有意不改它）；</li>
 *   <li>卡片不再带 {@code choice}、也没有任何节点在 {@code WAITING_REPLY}——询问已被答复；</li>
 *   <li>至少有节点表，且其中至少一个节点记着 {@code reply}（「我答了什么」的持久真源）。</li>
 * </ol>
 *
 * <p>为什么不要求「还有节点在跑」：运行刚收口、终态卡还没落库的那一拍，
 * 节点可能已经全部结束，但库里仍是这张等待骨架。若此时提前停轮询，页面就会
 * 停在「等待输入」上不再自愈。真正跑完的那张卡由后端写成 {@code SUCCESS} / {@code FAILED}，
 * 卡片头不再是 {@code WAITING_REPLY}，本条判据自然失效；轮询另有 21 分钟硬顶兜底。
 *
 * @param view 工作流卡片视图；可空
 * @return true 表示询问已答复、这一轮还没落终态
 */
export function workflowReplyAnswered(view: TrialWorkflowView | undefined): boolean {
  if (!view || (view.status || '').toUpperCase() !== 'WAITING_REPLY' || view.choice) {
    return false
  }
  const nodes = Array.isArray(view.nodes) ? view.nodes : []
  if (!nodes.length) {
    return false
  }
  if (nodes.some((node) => (node?.status || '').toUpperCase() === 'WAITING_REPLY')) {
    return false
  }
  return nodes.some((node) => (node?.reply || '').trim().length > 0)
}

/** 卡片头已经收口的状态：这些状态下运行不会再往下走，一律不算「在跑」 */
const WF_HEAD_CLOSED = new Set(['SUCCESS', 'FAILED', 'CANCELLED', 'UNKNOWN'])

/**
 * 这张工作流卡**看起来**还在跑。所属域：runtime（前端判定）。
 *
 * <p>为什么需要它：刷新把本页对一轮的「接管」弄丢了（{@code sending} / {@code resuming} 都归零），
 * 而右上角状态与输入区停止 / 发送恰好只看这两个信号，于是卡片还在动、按钮却报「已完成」。
 * 卡片自己从不看这两个信号（它读节点状态），所以两处会各说各话。这里把「卡片自己的判断」
 * 提取成一条可复用判定，让按钮与卡片对齐。
 *
 * <p>取值全部复用本文件已有的谓词，不另写一套节点判定：
 * <ul>
 *   <li>卡片头已收口（SUCCESS / FAILED / CANCELLED / UNKNOWN）→ 否；</li>
 *   <li>{@link workflowStillWaitingForReply} 为真 → 否。这一拍归 {@code waitingReply} 管
 *       （停止与发送同现）；这里若也算「在跑」，{@code runBlocksSending} 会把那句答复一起拦掉；</li>
 *   <li>{@link workflowReplyAnswered} 为真（已答复、正在续跑）→ 是。这一拍卡片头仍是骨架里的
 *       历史 {@code WAITING_REPLY}，但运行确实在往下走；</li>
 *   <li>卡片头仍是未收口状态（{@code RUNNING} / {@code CREATED} 等）→ 是；</li>
 *   <li>卡片头停在等待 / 人工处理、节点却已有 {@code RUNNING}（快照落后一拍）→ 是。</li>
 * </ul>
 *
 * <p>与 {@link workflowReplyResuming} 的区别：那一条是**续订**的证据链（要求询问节点带 reply），
 * 断一条就停止续订；这一条是**展示**口径（卡片此刻看着还在动），reply 缺失时仍按节点判，
 * 免得「卡片在转、按钮说已完成」。两条互不替代。
 *
 * @param view 工作流卡片视图；可空
 * @return true 表示卡片看起来仍在运行
 */
export function workflowCardRunning(view: TrialWorkflowView | undefined): boolean {
  if (!view) {
    return false
  }
  const status = (view.status || '').trim().toUpperCase()
  // 终态 / 详情不可用：卡片已经不会再动
  if (WF_HEAD_CLOSED.has(status)) {
    return false
  }
  // 真的还在等用户答：归 waitingReply，不算「在跑」
  if (workflowStillWaitingForReply(view)) {
    return false
  }
  // 已答复、正在续跑：卡片头是历史语义，运行在推进
  if (workflowReplyAnswered(view)) {
    return true
  }
  // 卡片头仍是未收口状态（RUNNING / CREATED 等）
  if (status !== 'WAITING_REPLY' && status !== 'PAUSED_HUMAN') {
    return true
  }
  /*
   * 卡片头停在等待 / 人工处理，节点却已有 RUNNING：骨架比库落后一拍。
   * 不认这一步的话，正是「节点在转、按钮已完成」的那一拍。
   */
  const nodes = Array.isArray(view.nodes) ? view.nodes : []
  return nodes.some((node) => (node?.status || '').toUpperCase() === 'RUNNING')
}

/**
 * 时间线上最后一条助手轮里的工作流卡是否还在跑。所属域：runtime（前端判定）。
 *
 * <p>只看**最近一条助手轮**，与 {@code detectWaitingReply} 同口径：更早轮次里已经收过的卡
 * 不该再影响输入区与右上角状态。
 *
 * <p>已收口的两类助手轮直接返回否：
 * <ul>
 *   <li>{@code status === 'error'}：用户停止（{@code markHaltedTurn} 会补一条「已中断」）
 *       或本轮失败说明落在了这里，卡片停在那一刻；</li>
 *   <li>轮里没有工作流卡：MA / 单 Agent 轮走的就是这一支，本信号对它们恒为假。</li>
 * </ul>
 *
 * @param turns 当前时间线
 * @return true 表示最后一条助手轮的工作流卡看起来仍在运行
 */
export function lastWorkflowCardRunning(turns: ChatTurn[]): boolean {
  for (let i = turns.length - 1; i >= 0; i -= 1) {
    const turn = turns[i]
    if (turn?.role !== 'assistant') {
      continue
    }
    // 这一轮已收口（已中断 / 失败说明）：卡片不会再有增量，不能再占停止按钮
    if (turn.status === 'error') {
      return false
    }
    const cards = (Array.isArray(turn.blocks) ? turn.blocks : [])
      .filter((block) => block?.kind === 'workflow' && !!block.workflow)
    // 同名同编码的卡在同一轮只有一张，取最后一张
    return workflowCardRunning(cards[cards.length - 1]?.workflow)
  }
  return false
}

/**
 * 最后一条助手轮的**任一种**执行卡是否看起来还在跑（工作流 / MA / 单 Agent 同一套闸）。
 * 所属域：runtime（前端判定）。
 *
 * <p>为什么不能只认工作流卡：F1 / F2 只在工作流块上补了「还在跑」的证据，
 * MA 与单 Agent 的轮里没有工作流块，那条证据吃不到——刷新后卡片（专家 / Agent 的
 * 思考与工具）仍在动，右上角却写「已完成」、输入区还允许发送。这里把同一份事实
 * （卡片渲染用的 {@code turn.status === 'streaming'}）接进同一个信号，
 * 不另做一套投影或时间线。
 *
 * <p>判定顺序与 {@link lastWorkflowCardRunning} 一致：只看最近一条助手轮，已收口
 * （{@code status === 'error'}，含用户停止补的「已中断」）一律为假。分两支：
 * <ul>
 *   <li>本轮带工作流卡：交给 {@link workflowCardRunning}（卡头终态 / 等待回复 / 节点状态都在那里，
 *       反向闸不在这里重写）；</li>
 *   <li>本轮没有工作流卡（MA / 单 Agent）：与消息流卡片动画同源的 {@code turn.status === 'streaming'}。
 *       刷新前快照、续订重放都会把在跑的一轮标成 streaming，纯回放（已结束）是 done。</li>
 * </ul>
 *
 * @param turns 当前时间线
 * @return true 表示最后一条助手轮的执行卡看起来仍在运行
 */
export function lastAssistantCardRunning(turns: ChatTurn[]): boolean {
  for (let i = turns.length - 1; i >= 0; i -= 1) {
    const turn = turns[i]
    if (turn?.role !== 'assistant') {
      continue
    }
    // 本轮已收口（已中断 / 失败）：卡片不会再动
    if (turn.status === 'error') {
      return false
    }
    const cards = (Array.isArray(turn.blocks) ? turn.blocks : [])
      .filter((block) => block?.kind === 'workflow' && !!block.workflow)
    if (cards.length) {
      // 工作流轮：反向闸（终态 / 等待回复）全在 workflowCardRunning 里
      return workflowCardRunning(cards[cards.length - 1]?.workflow)
    }
    /*
     * MA / 单 Agent：卡片动画只看整轮是否 streaming（buildParticipantFeed 的 streaming 入参同源）。
     * 这里不另判节点 / 参与者状态，避免与卡片各说各话。
     */
    return turn.status === 'streaming'
  }
  return false
}

/**
 * 最后一条用户消息之后、最后一张工作流卡的视图。
 *
 * <p>按「最后一条 user」切段是这套判定的共同前提：更早轮次的卡不能把新一轮当成续跑。
 *
 * @param events 同一会话已落库事件（可含内存增量），顺序不限
 * @return 卡片视图；没有工作流卡时为 undefined
 */
function lastWorkflowCardOf(events: TrialEvent[]): TrialWorkflowView | undefined {
  const ordered = [...events].sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
  let lastUser = -1
  for (let i = 0; i < ordered.length; i += 1) {
    if (ordered[i].eventType === 'user') {
      lastUser = i
    }
  }
  let card: TrialWorkflowView | undefined
  for (let i = lastUser + 1; i < ordered.length; i += 1) {
    const item = ordered[i]
    if (item.eventType !== 'workflow') {
      continue
    }
    // 同一条运行可能留下多张骨架：取最后一张，即刀 B 校准过的那张
    const view = parseWorkflowEvent(item.contentText, item.sessionId)
    if (view) {
      card = view
    }
  }
  return card
}

/**
 * 落库事件末尾是否处于「工作流点选已答复、运行仍在续跑」。所属域：runtime（前端续订判定）。
 *
 * <p>为什么需要它：{@link hasOpenTurn} 只认 assistant / error 收口。工作流点选的续跑
 * **不落 USER 事件**，续跑期间也不落任何事件，于是落库末尾正是那条
 * 「工作流正在等待你的回复」的 assistant —— 刷新后会被判成「这一轮已写完」，
 * 不续订 {@code /live-events}，页面停在回放上不会自愈。
 *
 * <p>只看工作流卡：MA 的方案 / 子专家停等不会命中，收口口径保持原样。
 *
 * @param events 同一会话已落库事件（可含内存增量），顺序不限
 * @return true 表示应当继续续订这一轮的后续进度
 */
export function workflowReplyResuming(events: TrialEvent[]): boolean {
  return workflowReplyAnswered(lastWorkflowCardOf(events))
}

/**
 * 最后一张工作流卡是否还有没收口的执行内容（F2 放宽后的续订证据）。所属域：runtime（前端续订判定）。
 *
 * <p>为什么在 {@link workflowReplyResuming} 之外再放宽：那一条只认「询问已答复」这一种续跑。
 * 刷新落在循环体 / 点评仍在执行时，或把落库骨架与内存快照合路之后，最后一张卡的头是
 * {@code RUNNING}（不是骨架里的 {@code WAITING_REPLY}），询问节点也可能还没留下 reply——
 * 「reply 真相」脱空，续订落进纯回放，卡片不再往前走、停止也停不住。
 *
 * <p>取值全部复用 {@link workflowCardRunning}，不另写节点判定：
 * <ul>
 *   <li>卡片头已收口（SUCCESS / FAILED / CANCELLED / UNKNOWN）→ 否；</li>
 *   <li>仍在等用户回复 → 否（这一拍归输入区的 {@code waitingReply} 管）；</li>
 *   <li>已答复续跑、卡片头仍是未收口的 RUNNING / CREATED、或等待头但节点已有 RUNNING → 是。</li>
 * </ul>
 *
 * <p>本函数只答「卡片看起来还在跑」，不含终态闸：用户已停止的一轮由调用方用
 * 「已中断」闭环另判（见 {@link stoppedClosure} 与 {@link resumeTurnOpen}），不要在这里猜。
 *
 * @param events 同一会话已落库事件（可含内存增量），顺序不限
 * @return true 表示最后一张工作流卡看起来仍在跑
 */
export function workflowCardResuming(events: TrialEvent[]): boolean {
  return workflowCardRunning(lastWorkflowCardOf(events))
}

/**
 * 已答复的续跑卡上是否还有节点在跑（PENDING / RUNNING）。
 *
 * <p>用途只有一个：轮询侧据此区分「运行确实在推进」与「运行刚结束、终态卡还没落库」。
 * 后者不该把整段 {@code RESUME_MAX_MS} 全耗在短轮询上。
 * 与 {@link workflowCardProgressing} 的区别：本条额外要求 reply 证据，只覆盖「点选续跑」。
 *
 * @param events 同一会话已落库事件
 * @return true 表示卡上还有未结束的节点
 */
export function workflowReplyProgressing(events: TrialEvent[]): boolean {
  return workflowReplyAnswered(lastWorkflowCardOf(events)) && workflowCardProgressing(events)
}

/**
 * 最后一张工作流卡上是否还有没结束的节点（PENDING / RUNNING）。所属域：runtime（前端续订判定）。
 *
 * <p>供续订轮询调速：卡片头可以是 {@code RUNNING}（合路后的内存快照），不要求 reply 证据。
 * 节点已全部结束、只差终态卡落库的这一拍返回 false，调用方据此放慢节奏。
 *
 * @param events 同一会话已落库事件（可含内存增量）
 * @return true 表示卡上还有未结束的节点
 */
export function workflowCardProgressing(events: TrialEvent[]): boolean {
  const card = lastWorkflowCardOf(events)
  if (!workflowCardRunning(card)) {
    return false
  }
  return (card?.nodes || []).some((node) => {
    const status = (node?.status || '').toUpperCase()
    return status === 'PENDING' || status === 'RUNNING'
  })
}

/**
 * 最后一条 user 之后是否还有**没有终态**的参与者（MA / 单 Agent 的「卡还在跑」证据）。
 * 所属域：runtime（前端续订判定）。
 *
 * <p>证据形状与工作流卡对称：内存快照里 `beginParticipant` 写开始帧、
 * `endParticipant` 写 `begin=false + state` 终态帧。某一参与者只有开始、没有终态，
 * 说明它这一步还在思考 / 跑工具；卡片据此转圈，续订也要据此继续。
 *
 * <p>只认这两类帧，不新造协议：{@link readParticipantEvent} 认开始，
 * {@link readParticipantEnd} 认终态；都不是的身份行（纯归属切换）忽略。
 *
 * <p>两类参与者不参与本判据：
 * <ul>
 *   <li>{@code workflow}：它的进行态由工作流卡片自己的节点状态负责
 *       （{@link workflowCardResuming}），两套信号叠加会让终态卡被别的证据续起来；</li>
 *   <li>{@code gateway}：入口卡从不渲染进行态（{@code toCard} 对入口恒 {@code pending=false}），
 *       拿它当「卡在跑」会让刷新的普通单 Agent 轮永远续订。</li>
 * </ul>
 *
 * @param events 同一会话事件（可含内存增量），顺序不限
 * @return true 表示还有参与者没收口
 */
export function participantCardResuming(events: TrialEvent[]): boolean {
  const ordered = [...events].sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
  let lastUser = -1
  for (let i = 0; i < ordered.length; i += 1) {
    if (ordered[i].eventType === 'user') {
      lastUser = i
    }
  }
  const opened = new Set<string>()
  const closed = new Set<string>()
  for (let i = lastUser + 1; i < ordered.length; i += 1) {
    const item = ordered[i]
    if (item.eventType !== 'participant') {
      continue
    }
    const begin = readParticipantEvent(item)
    if (begin) {
      const kind = (begin.kind || '').toLowerCase()
      if (kind !== 'workflow' && kind !== 'gateway') {
        opened.add(begin.id)
      }
      continue
    }
    const end = readParticipantEnd(item)
    if (end) {
      closed.add(end.id)
    }
  }
  for (const id of opened) {
    if (!closed.has(id)) {
      return true
    }
  }
  return false
}

/**
 * 这一轮是否已经留下「用户已停止」的闭环。所属域：runtime（前端续订判定）。
 *
 * <p>为什么不能只看 session.status：工作台会话在多轮期间一直是 RUNNING，
 * 用户停止后也不会把整条会话改成 CANCELLED（要能接着聊）。停止必须落一条
 * 「已中断」闭环事件，刷新 / 回放据此判定这一轮已经结束；只看状态会把
 * 已停止的一轮重新续订成运行中。
 *
 * <p>只认最后一条 user 之后的 error：上一轮的停止说明不能挡住下一轮。
 *
 * @param events 已落库事件与内存快照的合并结果
 * @return true 表示这一轮已由用户停止
 */
export function stoppedClosure(events: TrialEvent[]): boolean {
  const ordered = [...events].sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
  let lastUser = -1
  for (let i = 0; i < ordered.length; i += 1) {
    if (ordered[i].eventType === 'user') {
      lastUser = i
    }
  }
  for (let i = lastUser + 1; i < ordered.length; i += 1) {
    const item = ordered[i]
    if (item.eventType !== 'error') {
      continue
    }
    const text = `${item.contentText || ''} ${item.summary || ''}`
    if (/已?中断|已?停止|已?取消/.test(text)) {
      return true
    }
  }
  return false
}

/**
 * 刷新 / 续订时，这一轮是否还没收口（F2 / F3 统一口径）。所属域：runtime（前端续订判定）。
 *
 * <p>四层，按顺序短路：
 * <ol>
 *   <li>末尾还有未写明的轮（{@link hasOpenTurn}）→ 是；</li>
 *   <li>已落「已中断」闭环（{@link stoppedClosure}）→ 否。这是卡片证据的反向闸：
 *       停止时快照里可能还留着 RUNNING 卡，不能再把它续起来；</li>
 *   <li>最后一张工作流卡看起来还在跑（{@link workflowCardResuming}）→ 是。
 *       兼容「点选已答复续跑」与「合路后卡头仍是 RUNNING」两种证据；</li>
 *   <li><b>合并了内存快照时</b>，最后一条 user 之后还有没终态的参与者
 *       （{@link participantCardResuming}）→ 是。MA / 单 Agent 的专家卡就是靠这一条。</li>
 * </ol>
 *
 * <p>为什么参与者证据必须带 {@code live}：落库回放只有开始帧（终态帧只写进内存快照），
 * 已结束的 MA 轮在纯回放里「所有参与者都没终态」。不看 {@code live} 就会把它们
 * 一直续到 {@code RESUME_MAX_MS} 硬顶；带上门槛后，回放与改前完全一致。
 *
 * @param events 已落库事件（可含内存增量），顺序不限
 * @param live   true 表示 events 里合并了内存快照（{@code fetchResumeEvents} 的 live 分支）
 * @return true 表示还应继续续订
 */
export function resumeTurnOpen(events: TrialEvent[], live = false): boolean {
  if (hasOpenTurn(events)) {
    return true
  }
  if (stoppedClosure(events)) {
    return false
  }
  /*
   * 已落「已答复」回执、但这一轮还没有收口：多实例 / `/live-events` 读不到内存快照时，
   * 末尾就是那条回执 CHOICE，随后已落库的成员过程还没有终答。只认 live 会停在这里，
   * 刷新后页面一直停在「您的选择」。按「回执之后还没有 assistant / error 收口」继续续订。
   */
  if (replyReceiptOpen(events)) {
    return true
  }
  if (workflowCardResuming(events)) {
    return true
  }
  return live && participantCardResuming(events)
}

/**
 * 这一轮是否停在「已答复」回执之后、还没有收口。
 *
 * <p>只看落库事件：最后一条 CHOICE 带回复文案，且它之后没有 assistant / error。
 * 用户点选续跑后后端先写回执，再跑成员；多实例或直播接口失败时前端只有落库事件，
 * 这一条让续订继续，已落库的后续过程能出来。整轮结束后 assistant / error 会写在后面，
 * 这里自然返回 false，不会把已完成的一轮重新标成进行中。
 *
 * @param events 已落库事件
 * @return true 表示回执之后仍可能有落库过程 / 终态
 */
function replyReceiptOpen(events: TrialEvent[]): boolean {
  const ordered = [...events].sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
  let lastReplySeq = -1
  let lastClosedSeq = -1
  for (const item of ordered) {
    const seq = item.seq ?? 0
    if (item.eventType === 'assistant' || item.eventType === 'error') {
      lastClosedSeq = seq
      continue
    }
    if (item.eventType === 'choice' && (parseChoiceEvent(item.contentText)?.reply || '').trim()) {
      lastReplySeq = seq
    }
  }
  return lastReplySeq >= 0 && lastReplySeq > lastClosedSeq
}

/**
 * 续订这一拍是否还有可跟的进度（决定 2 秒拍还是放慢拍）。所属域：runtime（前端续订判定）。
 *
 * <p>与 {@link resumeTurnOpen} 同源，只多一层「末尾仍开口」：常规轮一旦开口，
 * 哪怕还没有卡片（只有 user），也应保持常规节奏等增量。
 * 节点 / 参与者全部停下、只差终态卡或终态事件落库时返回 false，调用方据此放慢轮询。
 *
 * @param events 已落库事件（可含内存增量）
 * @param live   是否合并了内存快照
 * @return true 表示运行确实在推进
 */
export function turnProgressing(events: TrialEvent[], live = false): boolean {
  if (hasOpenTurn(events)) {
    return true
  }
  if (stoppedClosure(events)) {
    return false
  }
  if (workflowCardProgressing(events)) {
    return true
  }
  return live && participantCardResuming(events)
}

/**
 * 把重进取回的时间线标成「进行中」：末尾是用户气泡就补一张进行中的助手卡，
 * 否则把最后一张助手卡改成 streaming。阶段按末尾事件类型推断，不新造协议。
 * @param turns   {@link turnsFromEvents} 回放结果
 * @param events  同一批落库事件，用来推断阶段与等待起点
 * @return 新的数组（末尾卡片被改为 streaming）
 */
export function markLiveTail(turns: ChatTurn[], events: TrialEvent[]): ChatTurn[] {
  const phase = phaseOfTail(tailEvent(events)?.eventType)
  const startTime = lastUserTime(events)
  const list = [...turns]
  const last = list[list.length - 1]
  if (!last || last.role !== 'assistant') {
    // 只有 user 落库时还没有助手卡，补一张空卡让粘性状态条有挂载点
    const live = assistantTurn('live-tail', 'streaming')
    live.phase = phase
    live.startTime = startTime
    list.push(live)
    return list
  }
  last.status = 'streaming'
  last.phase = phase
  last.startTime = startTime
  return list
}

/** seq 最大的一条；空数组返回 undefined。 */
function tailEvent(events: TrialEvent[]): TrialEvent | undefined {
  let tail: TrialEvent | undefined
  for (const item of events) {
    if (!tail || (item.seq ?? 0) >= (tail.seq ?? 0)) {
      tail = item
    }
  }
  return tail
}

/** 末尾事件换成粘性状态条文案的阶段码。 */
function phaseOfTail(type?: string) {
  if (type === 'tool') {
    return 'tool'
  }
  if (type === 'vision') {
    // 图片文字已提取、主模型还没开始：状态条应显示「识别图片文字」而不是「规划中」
    return 'vision'
  }
  if (type === 'preprocess') {
    return 'preprocess'
  }
  if (type === 'reasoning' || type === 'route') {
    return 'reasoning'
  }
  if (type === 'assistant') {
    return 'answering'
  }
  if (type === 'plan') {
    return 'planning'
  }
  if (type === 'step') {
    return 'tool'
  }
  return 'planning'
}

/**
 * 未收尾的一轮是否已经太旧。库里遗留的僵尸 RUNNING 不该让重进一直转，
 * 因此只在末尾事件足够新时自动续订；时间缺失或解析出未来时间（时区差异）时按「新」处理。
 * @param events   已落库事件
 * @param maxAgeMs 允许的最大静默时长
 * @return true 表示过旧，不要自动续订
 */
export function openTurnStale(events: TrialEvent[], maxAgeMs: number): boolean {
  const tail = tailEvent(events)
  const at = parseEventTime(tail?.createTime)
  if (!at) {
    return false
  }
  return Date.now() - at > maxAgeMs
}

/**
 * 等待起点：本轮最后一条 user 事件的落库时间。
 * 每轮轮询都会重放时间线，用落库时间当锚点，避免「已等待」每次刷新归零。
 */
function lastUserTime(events: TrialEvent[]): number {
  let best = 0
  let at = 0
  for (const item of events) {
    if (item.eventType !== 'user') {
      continue
    }
    const seq = item.seq ?? 0
    if (seq >= best) {
      best = seq
      at = parseEventTime(item.createTime)
    }
  }
  return at || Date.now()
}

/** 服务端时间可能是「yyyy-MM-dd HH:mm:ss」，统一成毫秒。 */
function parseEventTime(value?: string): number {
  if (!value) {
    return 0
  }
  const time = new Date(value.replace(' ', 'T')).getTime()
  return Number.isNaN(time) ? 0 : time
}

/** 发送时先放一张进行中的助手卡片，等内容到达后再填。 */
export function assistantTurn(key: string, status: ChatTurn['status']): ChatTurn {
  return {
    key,
    role: 'assistant',
    text: '',
    blocks: [],
    phase: 'planning',
    status,
    startTime: Date.now()
  }
}

/**
 * 记下这一轮的结束说明。同一句不重复插。
 *
 * @param turn 助手轮
 * @param text 给人看的结束说明，例如「已中断」
 */
export function appendError(turn: ChatTurn, text: string) {
  const message = (text || '').trim()
  if (!message) {
    return
  }
  if (turn.blocks.some((block) => block.kind === 'error' && block.text === message)) {
    return
  }
  turn.blocks.push({ id: nextBlockId(turn), kind: 'error', text: message })
}

/**
 * 判断一块是不是方案收口 JSON。所属域：runtime（前端）。
 *
 * <p>收口正文是一条完整 JSON（{@code {"roundClosing":true,...}}），不是流式 token。
 * 只做最小识别：助手块、以左花括号开头、含 {@code "roundClosing"} 键。
 * 它不能被后续正文合并，否则 JSON 尾部被粘字，投影解析失败、结束汇总消失。
 *
 * @param block 候选块
 * @return true 表示这是收口文档，不应再往里拼字
 */
function isRoundClosingBlock(block: AssistantBlock): boolean {
  if (block.kind !== 'assistant') {
    return false
  }
  const text = (block.text || '').trim()
  return text.startsWith('{') && text.includes('"roundClosing"')
}

/**
 * 连续的思考或回答拼进同一块，避免每个 token 一块。
 *
 * <p>{@code conclusion} 只在回放助手事件带了 {@code memberConclusion} 时传入。
 * 直播 token 不带这个参数，合并时不能把已经写下的一句清掉。
 *
 * @param turn            目标助手轮
 * @param kind            reasoning 或 assistant
 * @param text            增量或整段正文；可空（只有结论、正文为空时仍要留下这一句）
 * @param participantId   参与者 id
 * @param participantName 参与者展示名
 * @param conclusion      独立的一句话结论；空表示这次增量没有结论
 * @param identity        身份帧（参与者种类 / 层级）；主纠错的判定思考靠它挂回短句
 */
export function appendText(
  turn: ChatTurn,
  kind: 'reasoning' | 'assistant',
  text: string,
  participantId?: string,
  participantName?: string,
  conclusion?: string,
  identity?: { participantKind?: string; participantDepth?: number }
) {
  const line = (conclusion || '').trim()
  if (!text && !line) {
    return
  }
  const last = turn.blocks[turn.blocks.length - 1]
  /*
   * 同类型且同一位参与者才合并：并行 / 交错时两位参与者的 token 会相邻到达，
   * 只按类型合并会把 B 的话接进 A 的块里（串块）。身份不同就另起一块。
   *
   * 方案收口块显式排除：它是完整 JSON，后面若再来一句同参与者正文（例如入口结论），
   * 拼进去会让 roundClosing 解析失败，结束汇总整张消失。宁可另起一块，也不拼坏收口。
   */
  if (last && last.kind === kind && !isRoundClosingBlock(last)
    && (last.participantId || '') === (participantId || '')) {
    if (text) {
      last.text += text
    }
    // 回放补上的一句只写一次；直播后续 token 没有这个字段，不能把已有结论擦掉
    if (line) {
      last.conclusion = line
    }
    carryPendingVisitConclusion(turn, last)
    /*
     * 身份帧只补不擦：直播先到、回放后补都可能，已有种类以先写下的为准，
     * 否则后续 token 用空身份把主纠错思考的 scheme-main 标记冲掉。
     */
    if (!last.participantKind && identity?.participantKind) {
      last.participantKind = identity.participantKind
    }
    if (last.participantDepth === undefined && identity?.participantDepth !== undefined) {
      last.participantDepth = identity.participantDepth
    }
    return
  }
  const created: AssistantBlock = {
    id: nextBlockId(turn),
    kind,
    text: text || '',
    participantId,
    participantName,
    conclusion: line || undefined,
    participantKind: identity?.participantKind,
    participantDepth: identity?.participantDepth
  }
  turn.blocks.push(created)
  carryPendingVisitConclusion(turn, created)
}

/**
 * 从正文末尾撤回一段已经流出来的字（`assistant_retract`）。
 *
 * <p>为什么只按尾部删：后端撤回的是「刚才那段中途说明」，它一定是正文块的最后一段。
 * 跨块时从后往前逐块摘（流式合批后可能已经被并进同一块）。对不上就停手，
 * 宁可让正文多一句说明，也绝不能按前缀模糊匹配误删真正的终答。
 *
 * <p>身份过滤与 {@link appendText} 同一口径：并行时只摘当前这一位参与者自己的块，
 * 不碰相邻的别人。摘空的块直接移除，避免留下只有头像的空壳。
 *
 * @param turn            目标助手轮
 * @param text            需要撤回的整段文本（不是增量）
 * @param participantId   该段归属的参与者 id；可空（单 Agent / 历史流）
 * @param participantName 该段归属的参与者展示名；没有 id 时用于兜底匹配
 */
export function retractAssistantText(
  turn: ChatTurn,
  text: string,
  participantId?: string,
  participantName?: string
) {
  let remaining = text || ''
  if (!remaining) {
    return
  }
  const ownerId = (participantId || '').trim()
  const ownerName = (participantName || '').trim()
  for (let i = turn.blocks.length - 1; i >= 0 && remaining; i -= 1) {
    const block = turn.blocks[i]
    if (block.kind !== 'assistant') {
      continue
    }
    // 有 id 就严格按 id；没有 id 时退到展示名；两者都没有才认为是本轮唯一正文
    if (ownerId && (block.participantId || '').trim() !== ownerId) {
      continue
    }
    if (!ownerId && ownerName && (block.participantName || '').trim() !== ownerName) {
      continue
    }
    const body = block.text || ''
    if (!body) {
      continue
    }
    if (body.endsWith(remaining)) {
      block.text = body.slice(0, body.length - remaining.length)
      remaining = ''
    } else if (remaining.endsWith(body)) {
      // 这一整块都属于要撤回的那段：摘掉后继续往前找
      remaining = remaining.slice(0, remaining.length - body.length)
      block.text = ''
    } else {
      break
    }
    if (!block.text.trim()) {
      turn.blocks.splice(i, 1)
    }
  }
}

/**
 * 参与者「开始」帧：该步一开始就补一条占位路由块，块随 begin 立刻出现，不等思考 / 工具。
 *
 * <p>为什么入口与汇总不在这里建块：入口块由判定推理 / 判定句建立，汇总由「方案结论：X」
 * 建立；给它们补占位路由行反而会多出一位不存在的专家。
 *
 * <p>方案主的主及时纠错（{@code scheme-main}）同样不造占位：它不发「路由到某成员」，
 * 唯一的一条 route 是那句短交接。给它补「路由到 方案名」会把短句挤成两条路由，
 * 思考反而挂不上。真实短句到达时由 {@link appendRoute} 按同一身份贴到这条块上。
 *
 * <p>真实路由行随后到达时由 {@link appendRoute} 原位补全这条块（补上「依据」），
 * 因此页面上不会出现同一参与者的两块。
 *
 * @param turn  目标助手轮
 * @param chunk 身份帧（只处理 begin=true）
 */
export function appendParticipantBegin(
  turn: ChatTurn,
  chunk: { id?: string; name?: string; kind?: string; routeKey?: string; depth?: number; begin?: boolean }
) {
  if (!chunk || chunk.begin !== true) {
    return
  }
  const id = (chunk.id || '').trim()
  const name = (chunk.name || '').trim()
  const kind = (chunk.kind || '').trim()
  if (!id || !name || kind === 'gateway' || kind === 'conclusion' || kind === 'scheme-main') {
    return
  }
  // depth 只在帧上真有数字时保留。缺了不猜，投影就不会给它认父
  const depth = typeof chunk.depth === 'number' ? chunk.depth : undefined
  // 同一位参与者重复 begin（重连 / 回放）：保留第一块，不重复出块
  const existing = turn.blocks.find(
    (block) => block.kind === 'route' && (block.participantId === id || routeNameOf(block.text) === name)
  )
  if (existing) {
    // 该参与者的路由行已经先到（单意图会在开跑前先推一条）：只补身份，不再造占位块
    existing.participantId = existing.participantId || id
    existing.participantName = existing.participantName || name
    if (!existing.participantKind && kind) {
      existing.participantKind = kind
    }
    if (existing.participantDepth == null && depth != null) {
      existing.participantDepth = depth
    }
    return
  }
  const key = (chunk.routeKey || '').trim()
  turn.blocks.push({
    id: nextBlockId(turn),
    kind: 'route',
    text: key ? `路由到 ${name}（${key}）` : `路由到 ${name}`,
    participantId: id,
    participantName: name,
    participantKind: kind || undefined,
    participantDepth: depth,
    begin: true
  })
}

/**
 * 参与者终态：把「这一步结束了」落到时间线上。所属域：runtime（前端）。
 *
 * <p>为什么必须落块：进行态是按参与者算的，而身份写在 route 块上。没有终态，投影只能拿
 * 「整轮是否还在流式」当进行态——一位已经跑完的专家仍会被画成「正在作答」，一直转到整轮结束。
 *
 * <p>落法：
 * <ul>
 *   <li><b>done</b>：只给这条 route 块打上 closed；有终态说明（一个字都没产出时后端会给）才补一条正文；</li>
 *   <li><b>failed / aborted</b>：打 closed，并写一条带身份的错误行，卡片据此收口而不是继续转圈。</li>
 * </ul>
 * 同一参与者重复收到终态（并行多路 / 重连）只认第一次，避免错误行叠两条。
 *
 * @param turn  目标助手轮
 * @param chunk 终态身份帧（id / name / state / note）
 */
export function appendParticipantEnd(
  turn: ChatTurn,
  chunk: { id?: string; name?: string; state?: string; note?: string; conclusion?: string }
) {
  if (!turn || !chunk || !chunk.state) {
    return
  }
  const state = participantStateOf(chunk.state)
  const id = (chunk.id || '').trim()
  if (!state || !id) {
    return
  }
  const name = (chunk.name || '').trim()
  // 优先收还没 closed 的那张（补课 / 复检的新路由行）。全收过口才退回最后一张，避免把新结论写回第一次
  const routeBlock = openRouteBlock(turn, id, name)
  const conclusion = (chunk.conclusion || '').trim()
  if (routeBlock?.closed) {
    /*
     * 同一位已经收过口：不再补错误行，也不把后一次的结论盖到第一次的 route 块上。
     * 新的一句只挂这次上场自己的正文；正文还没到就先记下，等它到达再带走。
     */
    if (conclusion) {
      applyAppearanceConclusion(turn, id, name, conclusion)
    }
    return
  }
  if (routeBlock) {
    routeBlock.participantId = routeBlock.participantId || id
    routeBlock.participantName = routeBlock.participantName || name || undefined
    routeBlock.closed = state
    /*
     * 不在这里按参与者 id 把结论写上这条路由：未收口的常常是更早一次的占位。
     * 落到哪一次上场，由下面按这次的边界决定。
     */
  }
  if (conclusion) {
    applyAppearanceConclusion(turn, id, name, conclusion)
  }
  const note = (chunk.note || '').trim()
  if (state === 'done') {
    /*
     * 正常结束：正文已经流过时什么都不补（终答就在卡上）。
     * 一个字都没产出才补一句终态说明——空结论也要终态，不能留一个一直转圈的空壳。
     */
    if (note) {
      turn.blocks.push({
        id: nextBlockId(turn),
        kind: 'assistant',
        text: note,
        participantId: id,
        participantName: name || undefined
      })
    }
    return
  }
  turn.blocks.push({
    id: nextBlockId(turn),
    kind: 'error',
    text: note || (state === 'aborted' ? '本轮已中止' : '本轮执行失败'),
    participantId: id,
    participantName: name || undefined
  })
}

/**
 * 这位参与者还没收口的 route 块；都收过口时返回最后一张，调用方据此知道不能再改第一次。
 *
 * @param turn 助手轮
 * @param id   参与者 id
 * @param name 展示名
 * @return 要收口的 route 块；没有匹配时 undefined
 */
function openRouteBlock(turn: ChatTurn, id: string, name: string): AssistantBlock | undefined {
  let open: AssistantBlock | undefined
  let last: AssistantBlock | undefined
  for (const block of turn.blocks) {
    if (block.kind !== 'route') {
      continue
    }
    if (block.participantId !== id && routeNameOf(block.text) !== name) {
      continue
    }
    last = block
    if (!block.closed) {
      open = block
    }
  }
  return open || last
}

/**
 * 把一句话结论写到这一次上场上，不回写更早一次。
 *
 * <p>同一位多次上场共用参与者 id。终态常常先于这次正文到达，按 id 或名字从后往前
 * 找「最后一段同名正文」会把后一次的结论盖到前一次的卡上。这里只认这次上场边界
 * 之后的正文；正文还没进块时先记下，等它到达再带走。
 *
 * @param turn       助手轮
 * @param id         参与者 id
 * @param name       展示名
 * @param conclusion 一句话；调用方已去掉空白
 */
function applyAppearanceConclusion(turn: ChatTurn, id: string, name: string, conclusion: string) {
  const anchor = appearanceAnchor(turn, id, name)
  let stamped = false
  for (let index = turn.blocks.length - 1; index > anchor.floor; index -= 1) {
    const block = turn.blocks[index]
    if (block.kind !== 'assistant' || isOtherMember(block, id, name)) {
      continue
    }
    block.conclusion = conclusion
    stamped = true
    break
  }
  const routeAt = anchor.routeIsStart ? anchor.floor : routeAfter(turn, anchor.floor, name)
  if (routeAt >= 0 && turn.blocks[routeAt]?.kind === 'route') {
    turn.blocks[routeAt].conclusion = conclusion
  }
  if (stamped) {
    turn.pendingVisitConclusion = undefined
    return
  }
  const afterId = anchor.floor >= 0 ? (turn.blocks[anchor.floor]?.id || '') : ''
  turn.pendingVisitConclusion = { afterId, text: conclusion }
}

/**
 * 正文晚于终态到达时，把暂存的结论带到这次上场的正文上。
 *
 * <p>只认边界之后的新正文。更早一次的正文即使 id 相同也不写。
 * 块上已经有自己的结论时不覆盖（回放摘要里的那句优先）。
 *
 * @param turn  助手轮
 * @param block 刚写入或刚合并的块
 */
function carryPendingVisitConclusion(turn: ChatTurn, block: AssistantBlock) {
  if (block.kind !== 'assistant') {
    return
  }
  const pending = turn.pendingVisitConclusion
  if (!pending || (block.conclusion || '').trim()) {
    return
  }
  const index = turn.blocks.indexOf(block)
  if (pending.afterId) {
    const after = turn.blocks.findIndex((item) => item.id === pending.afterId)
    if (after < 0 || index <= after) {
      return
    }
  }
  block.conclusion = pending.text
  turn.pendingVisitConclusion = undefined
}

/**
 * 这一次上场的边界。
 *
 * <p>从块列表末尾往前，停在上一次上场已经结束的地方：已经写过结论的正文、
 * 询问、点名这一位的上场路由，或另一位的块。没有结论的正文还属于这次，继续往前找边界。
 * 不按参与者 id 把更早的正文当成这次的。
 *
 * @param turn 助手轮
 * @param id   参与者 id
 * @param name 展示名
 * @return floor 是边界下标（-1 表示从开头算）；routeIsStart 表示边界本身就是这次的上场路由
 */
function appearanceAnchor(turn: ChatTurn, id: string, name: string): { floor: number; routeIsStart: boolean } {
  const blocks = turn.blocks
  for (let index = blocks.length - 1; index >= 0; index -= 1) {
    const block = blocks[index]
    if (block.kind === 'assistant') {
      if (isOtherMember(block, id, name) || (block.conclusion || '').trim()) {
        return { floor: index, routeIsStart: false }
      }
      continue
    }
    if (block.kind === 'choice') {
      return { floor: index, routeIsStart: false }
    }
    if (block.kind === 'route') {
      if (isMainJudgmentLine(block.text || '')) {
        continue
      }
      if (routeOpensMember(turn, block, name)) {
        return { floor: index, routeIsStart: true }
      }
      if (routeNamesOtherMember(turn, block, name)) {
        return { floor: index, routeIsStart: false }
      }
    }
    if (isOtherMember(block, id, name)) {
      return { floor: index, routeIsStart: false }
    }
  }
  return { floor: -1, routeIsStart: false }
}

/**
 * 边界之后、属于这一位的上场路由。正文未到时，投影靠它把结论留在这次访次上。
 *
 * @param turn  助手轮
 * @param floor 边界下标
 * @param name  展示名
 * @return 路由下标；没有时 -1
 */
function routeAfter(turn: ChatTurn, floor: number, name: string): number {
  for (let index = turn.blocks.length - 1; index > floor; index -= 1) {
    const block = turn.blocks[index]
    if (block.kind === 'route' && routeOpensMember(turn, block, name)) {
      return index
    }
  }
  return -1
}

/**
 * 这条路由是不是把这一位带上场。派工行和机械交回都算，方案主判定短句不算。
 *
 * <p>认的是路由正文里的上场对象，或块上已经写好的展示名。
 * 不拿参与者 id 去碰更早一次的占位路由。
 *
 * @param turn  助手轮（交回句要从已出现的名字里认人）
 * @param block 路由块
 * @param name  展示名
 * @return true 表示这次上场从这里开始
 */
function routeOpensMember(turn: ChatTurn, block: AssistantBlock, name: string): boolean {
  const text = (block.text || '').trim()
  if (!text || isMainJudgmentLine(text)) {
    return false
  }
  const parsed = (parseRouteParticipant(text)?.name || '').trim()
  if (parsed) {
    return !!name && parsed === name
  }
  if (name && isReworkHandoffLine(text)) {
    return reworkHandoffTargetOf(text, memberNamesOn(turn, name)) === name
  }
  return !!name && (block.participantName || '').trim() === name
}

/**
 * 这条路由点的是不是另一位。点不到名字的说明行不算边界。
 *
 * @param turn  助手轮
 * @param block 路由块
 * @param name  当前这位的展示名
 * @return true 表示这是别人的上场行
 */
function routeNamesOtherMember(turn: ChatTurn, block: AssistantBlock, name: string): boolean {
  const text = (block.text || '').trim()
  if (!text || isMainJudgmentLine(text)) {
    return false
  }
  const parsed = (parseRouteParticipant(text)?.name || '').trim()
  if (parsed && parsed !== name) {
    return true
  }
  if (isReworkHandoffLine(text)) {
    const target = reworkHandoffTargetOf(text, memberNamesOn(turn, name))
    return !!target && target !== name
  }
  return false
}

/**
 * 本轮已经出现过的展示名，再加上当前这位。交回句靠最长名字认人。
 *
 * @param turn 助手轮
 * @param name 当前展示名
 * @return 名字列表
 */
function memberNamesOn(turn: ChatTurn, name: string): string[] {
  const names: string[] = []
  const current = (name || '').trim()
  if (current) {
    names.push(current)
  }
  for (const block of turn.blocks) {
    const one = (block.participantName || '').trim()
    if (one && !names.includes(one)) {
      names.push(one)
    }
  }
  return names
}

/**
 * 这块是不是明确属于另一位。没有身份的块不算别人：它可能就是这次还没贴上名字的正文。
 *
 * @param block 候选块
 * @param id    当前参与者 id
 * @param name  当前展示名
 * @return true 表示这是别人的块
 */
function isOtherMember(block: AssistantBlock, id: string, name: string): boolean {
  const blockId = (block.participantId || '').trim()
  const blockName = (block.participantName || '').trim()
  if (!blockId && !blockName) {
    return false
  }
  if (id && blockId === id) {
    return false
  }
  if (name && blockName === name) {
    return false
  }
  return true
}

/**
 * 规范化参与者终态：只认三个值，其它（含历史数据）一律丢弃，不猜。
 *
 * @param raw 后端帧上的 state
 * @return 合法终态；不合法时 undefined
 */
function participantStateOf(raw: string): 'done' | 'failed' | 'aborted' | undefined {
  const value = (raw || '').trim().toLowerCase()
  if (value === 'done' || value === 'failed' || value === 'aborted') {
    return value
  }
  return undefined
}

/**
 * 图片文字提取结果。每轮只有一条，整段插入；重复到达时以最新为准（避免刷新后续订重复堆叠）。
 * @param turn 目标助手轮
 * @param text 识别文本
 */
export function appendVision(turn: ChatTurn, text: string) {
  const body = (text || '').trim()
  if (!body) {
    return
  }
  const existing = turn.blocks.find((block) => block.kind === 'vision')
  if (existing) {
    existing.text = body
    return
  }
  // 识别结果排在所有块之前：它是本轮的事实素材，读起来应当在思考与终答之前
  turn.blocks.unshift({ id: nextBlockId(turn), kind: 'vision', text: body })
}

/**
 * 入口预处理步骤。每轮只有一块，进行中 / 完成 / 失败原位覆盖，刷新后仍是同一份快照。
 *
 * @param turn 目标助手轮
 * @param view 预处理快照
 */
export function appendPreprocess(turn: ChatTurn, view: TrialPreprocessView) {
  if (!view) {
    return
  }
  const text = preprocessDisplayText(view)
  const existing = turn.blocks.find((block) => block.kind === 'preprocess')
  if (existing) {
    existing.text = text
    existing.preprocess = view
    return
  }
  turn.blocks.unshift({ id: nextBlockId(turn), kind: 'preprocess', text, preprocess: view })
}

/**
 * 过程里回显的短句：进行中用 hint，完成后用识别正文或摘要。
 *
 * <p>这是块上的原文，给回放解析用。对话框里的可读排版走 {@link presentPreprocess}，
 * 不把 PDF 抽出来的单字换行原样铺开。
 *
 * @param view 预处理快照
 * @return 展示文本
 */
export function preprocessDisplayText(view: TrialPreprocessView): string {
  if (view.status === 'running') {
    return (view.hint || '正在识别').trim()
  }
  return (view.text || view.summary || '').trim()
}

/** 回传摘要默认露出的前段字数。整份正文仍可展开，不一次铺满对话框 */
const PREPROCESS_PREVIEW_CHARS = 280

/** 默认露出的行数。和字数一起卡，长票面只留前段 */
const PREPROCESS_PREVIEW_LINES = 6

/**
 * 入口预处理在对话框里的样子。直播和回放都读这一份，不按页面各写一套。
 *
 * <p>title 是一行状态（正在抽字 / 已抽字并回传）。preview 是收起时的前段，
 * full 是横排后的全文。原文仍留在块上，这里只改给人看的换行。
 */
/** 识别框里的一条。按附件名排列，正文默认折叠 */
export interface PreprocessItem {
  /** 附件名，或图片序号、语音 */
  name: string
  /** 横排后的识别正文 */
  body: string
}

export interface PreprocessPresentation {
  /** 一行标题：正在抽字 / 已抽字并回传 / 已识图并回传 / 已转写并回传 / 失败 */
  title: string
  /** 收起时的前段；进行中为空 */
  preview: string
  /** 横排后的全文；进行中为空 */
  full: string
  /** 按附件拆开的条目。同一个框里按这个顺序排 */
  items: PreprocessItem[]
  /** 前段短于全文时才出现展开 */
  expandable: boolean
  /** 失败：正文是错误说明，不按抽字排版 */
  failed: boolean
  /** 还在抽字 / 识图 / 转写 */
  running: boolean
}

/**
 * 把预处理快照收成对话框里的一行标题 + 可展开前段。
 *
 * <p>只改展示。发给意图模型的原文、落库正文都不经过这里。
 * 没有快照时返回空，调用方不画空步骤。
 *
 * @param view 预处理快照；空则不展示
 * @return 展示结构；进行中只有标题
 */
export function presentPreprocess(view?: TrialPreprocessView | null): PreprocessPresentation | undefined {
  if (!view) {
    return undefined
  }
  const running = view.status === 'running'
  const failed = view.status === 'failed'
  const title = preprocessTitleOf(view)
  if (running) {
    return { title, preview: '', full: '', items: [], expandable: false, failed: false, running: true }
  }
  const raw = failed ? (view.summary || view.text || '').trim() : (view.text || view.summary || '').trim()
  const full = failed ? raw : reflowExtractedText(raw)
  const preview = clipPreprocessPreview(full)
  const items = failed
    ? (full ? [{ name: '识别失败', body: full }] : [])
    : splitPreprocessItems(raw)
  return {
    title,
    preview,
    full,
    items,
    expandable: preview !== full,
    failed,
    running: false
  }
}

/**
 * 一行标题。任务类型决定用抽字 / 识图 / 转写哪一句，不把摘要整段当标题。
 *
 * @param view 预处理快照
 * @return 标题
 */
function preprocessTitleOf(view: TrialPreprocessView): string {
  if (view.status === 'running') {
    return (view.hint || '正在识别附件').trim()
  }
  if (view.status === 'failed') {
    return '附件识别失败'
  }
  const tasks = Array.isArray(view.tasks) ? view.tasks : []
  const file = tasks.includes('file')
  const vision = tasks.includes('vision')
  const speech = tasks.includes('speech')
  if (file && !vision && !speech) {
    return '已抽字并回传'
  }
  if (vision && !file && !speech) {
    return '已识图并回传'
  }
  if (speech && !file && !vision) {
    return '已转写并回传'
  }
  if (tasks.length) {
    return '已识别并回传'
  }
  const summary = view.summary || ''
  if (summary.startsWith('已抽字')) {
    return '已抽字并回传'
  }
  if (summary.startsWith('已识图')) {
    return '已识图并回传'
  }
  if (summary.startsWith('已转写')) {
    return '已转写并回传'
  }
  return '已识别并回传'
}

/**
 * 把抽字碎片收成横排段落。
 *
 * <p>PDF 常把「备注销售方」抽成一行一字。这里把连续单字行拼回一句话，
 * 空行仍作段落。机器头【附件正文】不进预览，标题已经说明这是回传。
 *
 * @param raw 识别原文
 * @return 横排后的正文
 */
export function reflowExtractedText(raw: string): string {
  const lines = (raw || '').replace(/\r\n/g, '\n').split('\n')
  const out: string[] = []
  let singles: string[] = []
  const flush = () => {
    if (!singles.length) {
      return
    }
    out.push(singles.join(''))
    singles = []
  }
  for (const line of lines) {
    const trimmed = line.trim()
    if (!trimmed) {
      flush()
      if (out.length && out[out.length - 1] !== '') {
        out.push('')
      }
      continue
    }
    if (trimmed === '【附件正文】' || trimmed === '【语音转写】' || trimmed === '【图片文字】') {
      flush()
      continue
    }
    // 一个字一行是抽字碎片，先攒起来再横排；正常句子原样留
    if ([...trimmed].length === 1) {
      singles.push(trimmed)
      continue
    }
    flush()
    out.push(trimmed)
  }
  flush()
  return out.join('\n').replace(/\n{3,}/g, '\n\n').trim()
}

/**
 * 把回传正文拆成按附件名排列的条目。
 *
 * <p>只认「文件「名」」、[图N内容] 和【语音转写】。这些标记前面的手打文字不进识别框。
 * 没有标记时收成一条，避免整段铺开。正文经过横排，不保留单字换行。
 *
 * @param raw 预处理原文
 * @return 按出现顺序的条目；空原文为空数组
 */
export function splitPreprocessItems(raw: string): PreprocessItem[] {
  const text = (raw || '').replace(/\r\n/g, '\n')
  const marks: { index: number; end: number; name: string }[] = []
  const fileRe = /文件「([^」]+)」：/g
  let match: RegExpExecArray | null
  while ((match = fileRe.exec(text))) {
    marks.push({
      index: match.index,
      end: match.index + match[0].length,
      name: match[1].trim() || '未命名文件'
    })
  }
  const imageRe = /\[图(\d+)内容\]:\s*/g
  while ((match = imageRe.exec(text))) {
    marks.push({
      index: match.index,
      end: match.index + match[0].length,
      name: `图片${match[1]}`
    })
  }
  const speechAt = text.indexOf('【语音转写】')
  if (speechAt >= 0) {
    marks.push({ index: speechAt, end: speechAt + '【语音转写】'.length, name: '语音' })
  }
  marks.sort((left, right) => left.index - right.index)
  if (!marks.length) {
    const body = reflowExtractedText(text)
    return body ? [{ name: '识别结果', body }] : []
  }
  const items: PreprocessItem[] = []
  for (let i = 0; i < marks.length; i += 1) {
    const stop = i + 1 < marks.length ? marks[i + 1].index : text.length
    const body = reflowExtractedText(text.slice(marks[i].end, stop))
    items.push({ name: marks[i].name, body })
  }
  return items
}

/**
 * 按用户发送顺序重排识别条目。直播和回放都拿用户消息上的附件清单，不另记一份顺序。
 *
 * <p>文件按名字对上；图片按出现次序对上「图片N」；录音对上「语音」。
 * 对不上的条目留在后面，不丢掉。
 *
 * @param items       从正文拆出的条目
 * @param attachments 本轮用户附件，按发送顺序
 * @return 排好的条目
 */
export function orderPreprocessItems(
  items: PreprocessItem[],
  attachments: { kind: string; name?: string }[]
): PreprocessItem[] {
  const source = Array.isArray(items) ? items : []
  const list = Array.isArray(attachments) ? attachments : []
  if (!source.length || !list.length) {
    return source
  }
  const pool = source.slice()
  const take = (match: (item: PreprocessItem) => boolean) => {
    const index = pool.findIndex(match)
    if (index < 0) {
      return undefined
    }
    return pool.splice(index, 1)[0]
  }
  const ordered: PreprocessItem[] = []
  let imageSeq = 0
  for (const attachment of list) {
    const name = (attachment.name || '').trim()
    if (attachment.kind === 'image') {
      imageSeq += 1
      const hit = take((item) => item.name === `图片${imageSeq}` || (!!name && item.name === name))
      if (hit) {
        ordered.push(name ? { ...hit, name } : hit)
      }
      continue
    }
    const ext = name.includes('.') ? name.slice(name.lastIndexOf('.') + 1).toLowerCase() : ''
    const audio = ['webm', 'wav', 'mp3', 'm4a', 'ogg', 'opus'].includes(ext)
    const hit = audio
      ? take((item) => item.name === name || item.name === '语音')
      : take((item) => item.name === name)
    if (hit) {
      ordered.push(name ? { ...hit, name } : hit)
    }
  }
  return [...ordered, ...pool]
}

/**
 * 把预处理挂到已有的入口卡上，不另起一张。
 *
 * <p>首页网关卡、MA 路由卡都走这里：先识别回传，再在同一张卡上留意图摘要。
 * 还没有入口卡时不造壳，调用方自己决定要不要补一张入口卡。
 *
 * @param cards     已有卡片
 * @param view      预处理快照；没有则原样返回
 * @param entryKind 入口卡的 kind（gateway / router）
 * @return 挂好的卡片，以及给人看的投影；shown 为空表示本轮没有预处理
 */
export function attachPreprocessToCard<T extends { kind: string; preprocess?: PreprocessPresentation }>(
  cards: T[],
  view: TrialPreprocessView | null | undefined,
  entryKind: string
): { cards: T[]; shown?: PreprocessPresentation } {
  const shown = presentPreprocess(view)
  if (!shown) {
    return { cards }
  }
  const index = cards.findIndex((card) => card.kind === entryKind)
  if (index < 0) {
    return { cards, shown }
  }
  const next = cards.slice()
  next[index] = { ...next[index], preprocess: shown }
  return { cards: next, shown }
}

/**
 * 前段截取。超行或超字才截，并补省略号，和全文区分开以便出现「展开」。
 *
 * @param full 横排全文
 * @return 默认露出的前段
 */
function clipPreprocessPreview(full: string): string {
  if (!full) {
    return ''
  }
  const lines = full.split('\n')
  const head = lines.slice(0, PREPROCESS_PREVIEW_LINES).join('\n')
  if (lines.length <= PREPROCESS_PREVIEW_LINES && head.length <= PREPROCESS_PREVIEW_CHARS) {
    return full
  }
  const cut = head.length > PREPROCESS_PREVIEW_CHARS ? head.slice(0, PREPROCESS_PREVIEW_CHARS) : head
  return `${cut.replace(/\n+$/, '')}…`
}

/**
 * 工具按一次调用一块。参数行和结果分开。
 *
 * @param turn            目标助手轮
 * @param line            调用行（含参数）
 * @param result          结果正文；可空
 * @param participantId   归属参与者 id
 * @param participantName 归属参与者展示名
 * @param sandbox         本次调用是否走容器；缺省时从正文标记识别
 */
export function appendTool(
  turn: ChatTurn,
  line: string,
  result?: string,
  participantId?: string,
  participantName?: string,
  sandbox?: 'container'
) {
  // 容器标记可能来自实时字段，也可能藏在回放正文里；两处都认，旧数据没有就不标
  const lineScan = readSandboxMarker(line)
  const resultScan = readSandboxMarker(result)
  const text = lineScan.text.trim()
  const detail = resultScan.text.trim()
  if (!text && !detail) {
    return
  }
  const container = sandbox === 'container' || lineScan.container || resultScan.container
  turn.blocks.push({
    id: nextBlockId(turn),
    kind: 'tool',
    text: text || detail,
    detail: detail && detail !== text ? detail : undefined,
    participantId,
    participantName,
    ...(container ? { sandbox: 'container' as const } : {})
  })
}

/**
 * 工具**开始**执行：追加一条占位块，等结果到达时原位补全。
 *
 * @param turn 目标助手轮
 * @param name 工具名
 * @param participantId   该工具属于哪一位参与者（可空：历史流）
 * @param participantName 参与者展示名（可空）
 */
export function appendToolStart(
  turn: ChatTurn,
  name: string,
  participantId?: string,
  participantName?: string
) {
  const tool = (name || '').trim()
  if (!tool) {
    return
  }
  turn.blocks.push({
    id: nextBlockId(turn),
    kind: 'tool',
    text: '',
    toolName: tool,
    toolState: 'running',
    participantId,
    participantName
  })
}

/**
 * 工具执行结束：把最近一条同名「正在调用」块补成成功 / 失败。
 *
 * <p>为什么按名字找最近一条 running：同一轮里同名工具可能被连续调用多次，
 * 用「最后一条还在跑的」才对应得上引擎的完成顺序；找不到就退回追加一条普通结果块。
 *
 * @param turn     目标助手轮
 * @param name     工具名
 * @param line     展示行（含参数）
 * @param result   结果正文；可空
 * @param success  是否成功
 * @param sandbox  本次调用是否走容器；缺省时从正文标记识别
 * @return true 表示已就地补全
 */
export function completeTool(
  turn: ChatTurn,
  name: string,
  line: string,
  result: string | undefined,
  success: boolean,
  sandbox?: 'container'
): boolean {
  const tool = (name || '').trim()
  const lineScan = readSandboxMarker(line)
  const resultScan = readSandboxMarker(result)
  const text = lineScan.text.trim()
  const detail = resultScan.text.trim()
  const container = sandbox === 'container' || lineScan.container || resultScan.container
  for (let i = turn.blocks.length - 1; i >= 0; i -= 1) {
    const block = turn.blocks[i]
    if (block.kind !== 'tool' || block.toolState !== 'running') {
      continue
    }
    if (tool && (block.toolName || '').trim() !== tool) {
      continue
    }
    block.toolState = success ? 'done' : 'error'
    block.text = text || block.text || tool
    block.detail = detail && detail !== text ? detail : undefined
    block.toolArgsText = block.toolArgsText || text
    if (container) {
      block.sandbox = 'container'
    }
    return true
  }
  return false
}

/**
 * 产物块：同一访次里同一位参与者重复写同名文件只保留最新一条。
 *
 * <p>为什么要去重：Agent 常分多次写同一个文件（先写骨架再追加正文），
 * 每次都会推一条 file_generated。若逐条追加，聊天区会刷出一排指向同一文件的卡片，
 * 用户既看不出区别、也点不到「正确」的那个。
 * 覆盖更新还能同步刷新体积——最终卡片展示的必然是最后一次写入后的大小。
 *
 * <p>为什么去重范围只到「本访次」：同一位成员重新上场再交一版同名文件，
 * 那是这一访次的产物，必须有自己的一张卡。按整轮去重会把第一次上场的卡原地改大，
 * 页面上只剩一张、体积还是最后一次的，看起来像第一次上场从未交过文件。
 *
 * <p>去重键必须带参与者：两位专家各写一份「报告.md」是两份产物，不能互相覆盖，
 * 否则卡片会先挂 A 再改挂 B。身份也在这里落到块上，投影层不再按「最后一位」猜作者。
 *
 * @param turn            目标助手轮
 * @param file            产物视图（含后端拼好的 downloadUrl）
 * @param participantId   写出该文件的参与者 id（可空：旧事件 / 单专家轮次）
 * @param participantName 写出该文件的参与者展示名（可空）
 */
export function appendFile(
  turn: ChatTurn,
  file: TrialFileView,
  participantId?: string,
  participantName?: string
) {
  const name = (file.fileName || '').trim()
  if (!name) {
    return
  }
  const ownerId = (participantId || '').trim()
  const ownerName = (participantName || '').trim()
  const next: TrialFileView = { fileName: name, size: file.size, downloadUrl: file.downloadUrl }
  /*
   * 本访次边界 = 这位成员最近一条「新一次上场」路由行。
   *
   * <p>从尾部往前找：遇到自己这次上场的路由行就停，遇到同名同作者的文件块就用它。
   * 别人的访次 / 计划帧 / 询问块都不算边界——两路并行时产物会交错到达，
   * 按「数组里上一块是谁」判边界会把同一访次截断成两张卡。
   */
  let existing: AssistantBlock | undefined
  for (let i = turn.blocks.length - 1; i >= 0; i -= 1) {
    const block = turn.blocks[i]
    if (opensVisitOf(block, ownerId, ownerName)) {
      break
    }
    if (block.kind === 'file' && block.file?.fileName === name
      && (block.participantId || '').trim() === ownerId) {
      existing = block
      break
    }
  }
  if (existing) {
    // 原位覆盖：位置不变，用户已看到的卡片不会跳到别处
    existing.file = next
    existing.text = fileNameOf(next.fileName)
    // 身份只补不改：后续帧没带身份时保留首次落下的作者
    if (ownerId) {
      existing.participantId = ownerId
      existing.participantName = ownerName || existing.participantName
    }
    return
  }
  const block: AssistantBlock = { id: nextBlockId(turn), kind: 'file', text: fileNameOf(name), file: next }
  if (ownerId) {
    block.participantId = ownerId
    block.participantName = ownerName || undefined
  }
  turn.blocks.push(block)
}

/**
 * 这条路由行是不是某位成员「又一次上场」的起点。
 *
 * <p>用途只有一个：把产物去重收在本访次内。判据按身份优先，身份缺失时按正文点名——
 * 直播里的派工句 / 交回句常常不带参与者字段，不按正文认就永远找不到访次边界。
 *
 * @param block     待判块
 * @param ownerId   参与者 id；可空
 * @param ownerName 参与者展示名；可空
 * @return true 表示此块之后是该成员新一版上场
 */
function opensVisitOf(block: AssistantBlock, ownerId: string, ownerName: string): boolean {
  if (!block || block.kind !== 'route') {
    return false
  }
  const id = (block.participantId || '').trim()
  const name = (block.participantName || '').trim()
  if (ownerId && id && id === ownerId) {
    return true
  }
  if (ownerName && name && name === ownerName) {
    return true
  }
  // 派工 / 交回 / 复检行按正文点名这位成员
  return !!ownerName && (block.text || '').includes(ownerName)
}

/**
 * 结构化选项块：本轮需要用户拍板时补一条，chips 由它渲染。
 *
 * <p>为什么单独成块而不是塞回正文：正文里不能出现裸 JSON；而且它必须在刷新 / 回放
 * 时有确定位置（紧跟助手正文之后），投影层据此把 chips 挂到同一位参与者的气泡下方。
 *
 * <p>「一条询问一张卡」：同一张询问的重连 / 重复回放帧原位覆盖，不叠加空栏；
 * 同一访次里出现第二次询问（问题不同 / 主键不同）时另起一条，
 * 前面那张已答复卡的选择回执留在原位，不被后一张顶掉。
 *
 * @param turn        目标助手轮
 * @param choice      结构化选项（question + 2~6 项）
 * @param participantId   该选项属于哪一位参与者（可空：续作轮没有身份帧）
 * @param participantName 参与者展示名（可空）
 */
export function appendChoice(
  turn: ChatTurn,
  choice: TrialChoiceView,
  participantId?: string,
  participantName?: string
) {
  const options = Array.isArray(choice?.options) ? choice.options.filter((one) => !!one?.id && !!one?.label) : []
  const reply = (choice?.reply || '').trim()
  const waiting = choice?.waiting === true
  // 普通选项少于两项不出 chips；回复态没有选项但有「已答复」文案，必须留下这条记录
  if (options.length < 2 && !reply) {
    return
  }
  const text = (choice.question || '').trim()
  const eventId = typeof choice?.eventId === 'number' ? choice.eventId : undefined
  const view: TrialChoiceView = reply
    ? { question: text, options: [], reply, waiting, ...(eventId != null ? { eventId } : {}) }
    : { question: text, options, waiting, ...(eventId != null ? { eventId } : {}) }
  /*
   * 同一轮里可能有多位专家先后询问（方案续跑复用等待那一轮）：
   * 有身份时只覆盖**同一位**的旧选项块，不能把上一位已答复的「您的选择」抹掉。
   * 没有身份时沿用旧口径（只认第一块），单专家 / 工作流行为不变。
   */
  const ownerName = (participantName || '').trim()
  const ownerId = (participantId || '').trim()
  const sameOwner = (block: AssistantBlock) =>
    (!ownerName && !ownerId)
      ? true
      : (!!ownerName && (block.participantName || '').trim() === ownerName)
        || (!!ownerId && (block.participantId || '').trim() === ownerId)
  /*
   * 合并只在「同一次询问」内发生：同一个问题才可能是同一张卡。
   *
   * <p>为什么必须加这一层：同一访次里这位成员可能先后问两次（先问范围、再问风格），
   * 旧逻辑只按作者找「同一位的第一张选项块」，后一次询问会原地把那前一张的选择回执顶掉，
   * 页面上只剩最后一次。同一问题才是同一张卡的重复帧 / 回执帧。
   */
  const sameQuestion = (block: AssistantBlock) =>
    !text || (block.choice?.question || '').trim() === text
  /*
   * 带落库主键时先按主键找：同一轮可能保留多张旧卡，只按 owner 会改到最早那张。
   * 找不到主键时才认「同一位 + 尚未绑定主键」的直播块，避免直播等待卡与回执分家。
   * 已绑定另一条主键的块绝不覆盖——那是另一张卡。
   */
  /*
   * 「已答复」帧兜底：直播里的等待卡还没落库、没有 eventId，先被前端就地改成
   * 回执后也一样。此时主键对不上，就退到本轮最后一张「没有主键」的选项块
   * （等待中或刚收口的都要），否则会多长出一张回执，直播与刷新回放不一致。
   */
  const liveAnchor = reply
    ? [...turn.blocks].reverse().find((block) => block.kind === 'choice'
      && block.choice?.eventId == null && (block.choice?.waiting === true || !!block.choice?.reply)
      && sameQuestion(block))
    : undefined
  const unkeyedSameOwner = (stillWaitingOnly: boolean) =>
    [...turn.blocks].reverse().find((block) => block.kind === 'choice'
      && block.choice?.eventId == null && sameOwner(block) && sameQuestion(block)
      && (!stillWaitingOnly || block.choice?.waiting === true))
  const existing = turn.blocks.find((block) => block.kind === 'choice'
    && eventId != null && block.choice?.eventId === eventId)
    ?? (reply
      // 已答复帧：先认同一位的无主键卡（可能刚被就地收口），再认跨作者的直播卡
      ? (unkeyedSameOwner(false) ?? liveAnchor
        ?? turn.blocks.find((block) => block.kind === 'choice' && sameOwner(block) && sameQuestion(block)))
      // 新的等待卡：没有主键时只并同一张仍在等待的重复帧；有主键时并它自己的直播卡
      : (unkeyedSameOwner(eventId == null)
        ?? (eventId != null ? unkeyedSameOwner(false) : undefined)))
  if (existing) {
    existing.text = text
    existing.choice = view
    /*
     * 归属只补不改：这张卡原先归谁，回执就留在谁那儿。
     * 动态补人的确认卡挂在方案主短句下，点选后回执帧带的是「最近一条成员路由」的身份；
     * 若把卡改挂到成员名下，随后重新挂回的到顶询问（同一成员身份）会原地覆盖掉回执，
     * 直播看起来像没选过。回放按参与者 id 归属，两边口径必须一致。
     */
    if (ownerId && !existing.participantId) {
      existing.participantId = ownerId
    }
    if (ownerName && !existing.participantName) {
      existing.participantName = ownerName
    }
    return
  }
  turn.blocks.push({
    id: nextBlockId(turn),
    kind: 'choice',
    text,
    choice: view,
    participantId,
    participantName
  })
}

/**
 * 把等待中的选项块收口成「您的选择」：清空选项、写入所选文案、取消 waiting。
 *
 * <p>为什么优先按事件主键找：同一轮可能保留多张旧卡（旧卡不挪位），只改第一块会出现
 * 「点中间那张，最上面的旧卡变了、被点那张仍在等待」。没有主键的旧投影退化为
 * 「最后一张仍在等待的卡」——当前等待总是最后出现的那条。
 *
 * @param turn          助手轮
 * @param replyText     用户选择 / 输入原文
 * @param choiceEventId 被点选项卡的落库主键；可空（旧帧 / 单 Agent）
 * @return true 表示确实改写了一块
 */
export function markWaitingChoiceReplied(
  turn: ChatTurn,
  replyText: string,
  choiceEventId?: number
): boolean {
  const text = (replyText || '').trim()
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  const target = choiceEventId != null
    ? blocks.find((block) => block.kind === 'choice'
      && block.choice?.eventId === choiceEventId)
    : undefined
  const waitingBlocks = blocks.filter((block) => block.kind === 'choice' && block.choice?.waiting === true)
  const block = target && target.choice?.waiting === true
    ? target
    : (choiceEventId == null ? waitingBlocks[waitingBlocks.length - 1] : undefined)
  if (!block || !block.choice) {
    return false
  }
  block.choice = {
    question: block.choice.question || '',
    options: [],
    reply: text,
    waiting: false,
    ...(block.choice.eventId != null ? { eventId: block.choice.eventId } : {})
  }
  // 块被就地改写：已结算轮的签名缓存过，换代次让投影立刻重算
  turn.revision = (turn.revision ?? 0) + 1
  return true
}

/**
 * 取全轮最后一张仍在等待的选项卡块。
 *
 * <p>为什么是「最后一张」：旧卡按发生顺序留在原位，当前等待总是最后出现的
 * 那一条。点选收口要以它为准，不能用第一块。
 *
 * @param turns 助手轮（按时间顺序）
 * @return 最后一张 waiting 选项卡；没有时 undefined
 */
export function choiceBlockByEventId(turns: ChatTurn[], choiceEventId?: number): AssistantBlock | undefined {
  if (choiceEventId == null) {
    return undefined
  }
  for (const turn of turns) {
    for (const block of Array.isArray(turn?.blocks) ? turn.blocks : []) {
      if (block?.kind === 'choice' && block.choice?.eventId === choiceEventId) {
        return block
      }
    }
  }
  return undefined
}

export function latestWaitingChoiceBlock(turns: ChatTurn[]): AssistantBlock | undefined {
  for (let i = turns.length - 1; i >= 0; i -= 1) {
    const blocks = Array.isArray(turns[i]?.blocks) ? turns[i].blocks : []
    for (let j = blocks.length - 1; j >= 0; j -= 1) {
      const block = blocks[j]
      if (block?.kind === 'choice' && block.choice?.waiting === true) {
        return block
      }
    }
  }
  return undefined
}

/**
 * 被点的选项卡是否就是当前等待的那一张。
 *
 * <p>没有主键的旧投影无法区分，按当前位置放行（仍走旧行为）；带主键时只认
 * 最后一张 waiting 卡的主键，旧卡 / 已失效卡不会被误标成「您的选择」。
 *
 * @param turns     助手轮
 * @param choiceEventId 被点选项卡主键；可空
 * @return true 表示可以按「当前等待」收口
 */
export function isCurrentWaitingChoice(turns: ChatTurn[], choiceEventId?: number): boolean {
  if (choiceEventId == null) {
    return true
  }
  return latestWaitingChoiceBlock(turns)?.choice?.eventId === choiceEventId
}

/**
 * 撤回最后一张仍在等待的选项卡（后端动态补人成功时推 `choice_retract`）。
 *
 * <p>停等并没有真正发生：那张卡不能留在直播里，否则会出现一张没有等待行、
 * 夹在中间又点不动的卡。只删等待态，已答复的回执保留。
 *
 * @param turn 助手轮
 * @return true 表示确实撤掉了一块
 */
export function retractWaitingChoice(turn: ChatTurn): boolean {
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  for (let i = blocks.length - 1; i >= 0; i -= 1) {
    const block = blocks[i]
    if (block?.kind === 'choice' && block.choice?.waiting === true) {
      blocks.splice(i, 1)
      turn.revision = (turn.revision ?? 0) + 1
      return true
    }
  }
  return false
}

/**
 * 工作流执行卡片：把一份状态快照收成 `workflow` 块。
 *
 * <p>为什么原位覆盖而不是追加：卡片是**状态快照**（同一份时间轴从「运行中」变成
 * 「已完成」），追加会让页面上出现两遍同样的流程，刷新回放更是一串互相矛盾的旧状态。
 *
 * <p>识别同一个工作流按「编码优先、名字兜底」：同一轮里同名同编码只会有一条。
 *
 * @param turn 目标助手轮
 * @param raw  SSE 帧 / 落库正文解析出的快照；结构不完整时整块丢弃（不画空卡片）
 */
export function appendWorkflow(
  turn: ChatTurn,
  raw: WorkflowSnapshotInput | undefined,
  participantId?: string,
  participantName?: string,
  sessionId?: number
) {
  const workflow = normalizeWorkflow(raw, sessionId)
  if (!workflow) {
    return
  }
  const existing = turn.blocks.find((block) => block.kind === 'workflow' && sameWorkflow(block.workflow, workflow))
  if (existing) {
    /*
     * 正文只增不减：正文是从源端按节点增量长出来的，一份不带正文的旧快照
     * （收尾期乱序到达 / 重连重放）不得把已经流出的文字就地清空。
     * 只在「新快照确实带来了文字」时替换，避免「有文件就清空文字」互相打架。
     */
    const previousAnswer = (existing.workflow?.answer || '').trim()
    const nextAnswer = (workflow.answer || '').trim()
    if (!nextAnswer && previousAnswer) {
      workflow.answer = existing.workflow?.answer || ''
    }
    /*
     * 可点选项与正文同一纪律：只在「这一拍确实带了选项」时替换。
     * 停等之后的节点状态拍（引擎每迁一次节点就推一份快照）不会重复带 choice，
     * 若按整份覆盖，chips 会在问句下面闪一下就消失——用户只看到问句、点不到选项。
     * 反过来，续跑后卡片转 SUCCESS / RUNNING 时必须能清掉：那两态由后端显式不带 choice，
     * 且没有任何节点还在 WAITING_REPLY，再保留就是一组点不动的旧按钮。
     */
    const keepChoice = !workflow.choice && existing.workflow?.choice
    if (keepChoice) {
      const status = (workflow.status || '').toUpperCase()
      const waitingNode = (Array.isArray(workflow.nodes) ? workflow.nodes : []).some(
        (node) => (node?.status || '').toUpperCase() === 'WAITING_REPLY'
      )
      // 只认「仍在等待回复」：卡片头或任一节点处于 WAITING_REPLY 才留 chips
      if (status === 'WAITING_REPLY' || waitingNode) {
        workflow.choice = existing.workflow?.choice
      }
    }
    /*
     * 节点内过程同样只增不减：收尾期的旧快照 / 重连重放可能不带 steps/output/files，
     * 若整份覆盖，用户正在看的思考会闪空。只在旧节点确实有该字段时补齐。
     *
     * <p>对位必须带上轮次：同一节点在循环里会出现多行，只按编码对位会让第 2 轮
     * 拿到第 1 轮的正文，回放看起来就是「上一轮被覆盖了」。
     */
    const previousNodes = new Map(
      (existing.workflow?.nodes || []).map((node) => [
        `${(node.code || node.name || '').trim()}#${node.attempt && node.attempt > 0 ? node.attempt : 1}`,
        node
      ])
    )
    for (const node of workflow.nodes) {
      const previous = previousNodes.get(
        `${(node.code || node.name || '').trim()}#${node.attempt && node.attempt > 0 ? node.attempt : 1}`
      )
      if (!previous) {
        continue
      }
      if (!(node.output || '').trim() && (previous.output || '').trim()) {
        node.output = previous.output
      }
      if (!node.steps?.length && previous.steps?.length) {
        node.steps = previous.steps
      }
      if (!node.files?.length && previous.files?.length) {
        node.files = previous.files
      }
      // 用户回复同理：不带 reply 的后续快照不得把询问节点里已经记下的选择冲掉
      if (!(node.reply || '').trim() && (previous.reply || '').trim()) {
        node.reply = previous.reply
      }
    }
    /*
     * 时限同理：某些补帧（取消补状态 / 反向合并）不带 limits，
     * 直接整份覆盖会把卡片上的「上限 / 剩余」抹掉。只有新帧没带时限时才沿用上一份。
     */
    const previousLimits = existing.workflow?.limits
    existing.workflow = workflow
    if (!workflow.limits && previousLimits) {
      workflow.limits = previousLimits
    }
    if (!existing.participantId && participantId) {
      existing.participantId = participantId
    }
    existing.participantName = existing.participantName || participantName || workflow.name
    if (!existing.participantKind) {
      existing.participantKind = 'workflow'
    }
    return
  }
  turn.blocks.push({
    id: nextBlockId(turn),
    kind: 'workflow',
    text: workflow.name || workflow.code,
    workflow,
    participantId: participantId || undefined,
    participantName: participantName || workflow.name || workflow.code,
    participantKind: 'workflow'
  })
}

/**
 * 两个卡片快照是否指向同一次工作流运行。
 *
 * @param left  已有块上的视图
 * @param right 新到的视图
 * @return true 表示同一块，应原位覆盖
 */
function sameWorkflow(left: TrialWorkflowView | undefined, right: TrialWorkflowView) {
  const code = (right.code || '').trim()
  if (code) {
    return (left?.code || '').trim() === code
  }
  return (left?.name || '').trim() === (right.name || '').trim()
}

/**
 * 卡片快照的**输入**形状：SSE 帧 / 落库 JSON / 内存快照回放都可能只带部分字段，
 * 因此这里按 unknown 收、逐字段校验，不信任任何上游。
 */
export interface WorkflowSnapshotInput {
  name?: unknown
  code?: unknown
  status?: unknown
  answer?: unknown
  nodes?: unknown
  /** 停等询问的可点选项（与 CHOICE 事件同形：question + options[{id,label}]） */
  choice?: unknown
  /** 节点上的可选字段（归一化时逐个校验） */
  type?: unknown
  note?: unknown
  output?: unknown
  steps?: unknown
  files?: unknown
  /** 用户对询问节点的回复（续跑后才有） */
  reply?: unknown
  /** 同一节点的第几轮（循环再次进入时每一轮各占一条） */
  attempt?: unknown
  /** 所属循环节点编码；不在循环体里为空串 */
  group?: unknown
  /** 循环节点已进入的第几轮 */
  loopRound?: unknown
  /** 循环节点配置的总次数 */
  loopTotal?: unknown
  /** 循环节点最近一次判定：BODY / EXIT / FAIL */
  loopDecision?: unknown
  /** 运行时限（整段 / 当前节点上限与各自截止，绝对时刻） */
  limits?: unknown
}

/**
 * 归一化卡片快照：只接受真实字段，状态一律大写，节点按图顺序。
 *
 * <p>边界：名字与编码都为空时整块丢弃——一张没有名字的卡片无法归属到任何工作流。
 *
 * @param raw 原始快照（SSE 帧 / 落库 JSON / 快照回放）
 * @return 归一化视图；不可用时为 undefined
 */
export function normalizeWorkflow(
  raw: WorkflowSnapshotInput | undefined,
  sessionId?: number
): TrialWorkflowView | undefined {
  if (!raw || typeof raw !== 'object') {
    return undefined
  }
  const name = typeof raw.name === 'string' ? raw.name.trim() : ''
  const code = typeof raw.code === 'string' ? raw.code.trim() : ''
  if (!name && !code) {
    return undefined
  }
  const rawNodes = Array.isArray(raw.nodes) ? raw.nodes : []
  const nodes: TrialWorkflowNodeView[] = rawNodes
    .filter((node) => !!node && typeof node === 'object')
    .map((node) => {
      const one = node as WorkflowSnapshotInput
      return {
        code: typeof one.code === 'string' ? one.code.trim() : '',
        name: typeof one.name === 'string' ? one.name.trim() : '',
        type: typeof one.type === 'string' ? one.type.trim().toUpperCase() : '',
        status: typeof one.status === 'string' && one.status.trim() ? one.status.trim().toUpperCase() : 'PENDING',
        note: typeof one.note === 'string' ? one.note.trim() : '',
        output: typeof one.output === 'string' ? one.output : '',
        steps: normalizeWorkflowSteps(one.steps),
        files: normalizeWorkflowNodeFiles(one.files, sessionId),
        // 续跑后询问节点上的用户回复；首次发起 / 非询问节点没有该字段
        reply: typeof one.reply === 'string' ? one.reply.trim() : '',
        /*
         * 循环展示字段：轮次与所属循环只用于把同一循环的多轮圈进一个框。
         * 缺省按「第 1 轮 / 不在循环里」，旧快照因此仍按原来那样平铺。
         */
        attempt: typeof one.attempt === 'number' && one.attempt > 0 ? Math.floor(one.attempt) : undefined,
        group: typeof one.group === 'string' ? one.group.trim() : '',
        loopRound: typeof one.loopRound === 'number' && one.loopRound > 0 ? Math.floor(one.loopRound) : 0,
        loopTotal: typeof one.loopTotal === 'number' && one.loopTotal > 0 ? Math.floor(one.loopTotal) : 0,
        loopDecision: typeof one.loopDecision === 'string' ? one.loopDecision.trim().toUpperCase() : ''
      }
    })
  return {
    name,
    code,
    status: typeof raw.status === 'string' && raw.status.trim() ? raw.status.trim().toUpperCase() : 'RUNNING',
    answer: typeof raw.answer === 'string' ? raw.answer : '',
    nodes,
    choice: normalizeWorkflowChoice(raw.choice),
    limits: normalizeWorkflowLimits(raw.limits)
  }
}

/**
 * 归一化卡片上的运行时限。
 *
 * <p>只要「整段截止」这一个硬条件：没有它就无法算剩余，整块丢弃（卡片退回不展示时限）。
 * 其余字段逐个校验类型，避免前端拿字符串做减法得出 NaN 分钟。
 *
 * @param raw limits 原始字段（SSE 帧 / 落库 JSON）
 * @return 时限视图；没有或不合格时为 undefined
 */
function normalizeWorkflowLimits(raw: unknown): TrialWorkflowLimitsView | undefined {
  if (!raw || typeof raw !== 'object') {
    return undefined
  }
  const one = raw as Record<string, unknown>
  const num = (value: unknown): number | undefined =>
    typeof value === 'number' && Number.isFinite(value) ? value : undefined
  const runDeadlineAt = num(one.runDeadlineAt)
  if (!runDeadlineAt || runDeadlineAt <= 0) {
    return undefined
  }
  const text = (value: unknown): string | undefined => {
    const str = typeof value === 'string' ? value.trim() : ''
    return str || undefined
  }
  return {
    runLimitMs: num(one.runLimitMs),
    runDeadlineAt,
    waitingAt: num(one.waitingAt),
    nodeCode: text(one.nodeCode) ?? null,
    nodeName: text(one.nodeName) ?? null,
    nodeLimitMs: num(one.nodeLimitMs) ?? null,
    nodeDeadlineAt: num(one.nodeDeadlineAt) ?? null
  }
}

/**
 * 归一化节点过程步：只认 REASONING / TOOL，空内容丢弃，顺序保持后端给的先后。
 *
 * @param raw 节点 steps 字段
 * @return 过程步；没有或结构不合格时为空表
 */
function normalizeWorkflowSteps(raw: unknown): TrialWorkflowStepView[] {
  if (!Array.isArray(raw)) {
    return []
  }
  const steps: TrialWorkflowStepView[] = []
  for (const item of raw) {
    if (!item || typeof item !== 'object') {
      continue
    }
    const one = item as { type?: unknown; name?: unknown; content?: unknown; state?: unknown }
    const type = typeof one.type === 'string' ? one.type.trim().toUpperCase() : ''
    if (type !== 'REASONING' && type !== 'TOOL') {
      continue
    }
    const content = typeof one.content === 'string' ? one.content : ''
    if (type === 'REASONING' && !content.trim()) {
      continue
    }
    const state = typeof one.state === 'string' ? one.state.trim().toLowerCase() : ''
    steps.push({
      type,
      name: typeof one.name === 'string' ? one.name.trim() : '',
      content,
      state: state === 'running' || state === 'error' || state === 'done' ? state : type === 'TOOL' ? 'done' : undefined
    })
  }
  return steps
}

/**
 * 归一化节点文件行：只存文件名 / 体积，下载地址按当前会话现拼。
 *
 * <p>不把 downloadUrl 写进快照：会话复制或迁移后旧地址会失效，回放应读当前会话。
 * 工作台回放与画布调试（调试传 run 主键）共用这一份口径，避免两处各拼一套地址。
 *
 * @param raw       节点 files 字段
 * @param sessionId 会话主键（调试传运行主键）；缺失时地址为空串，FileCard 会置灰
 * @return 文件视图；没有或结构不合格时为空表
 */
export function normalizeWorkflowNodeFiles(raw: unknown, sessionId?: number): TrialFileView[] {
  if (!Array.isArray(raw)) {
    return []
  }
  const files: TrialFileView[] = []
  const seen = new Set<string>()
  for (const item of raw) {
    if (!item || typeof item !== 'object') {
      continue
    }
    const one = item as { fileName?: unknown; size?: unknown }
    const fileName = typeof one.fileName === 'string' ? one.fileName.trim() : ''
    if (!fileName || seen.has(fileName)) {
      continue
    }
    seen.add(fileName)
    const size = typeof one.size === 'number' && Number.isFinite(one.size) ? one.size : -1
    files.push({
      fileName,
      size,
      downloadUrl: sessionId ? buildDownloadUrl(sessionId, fileName) : ''
    })
  }
  return files
}

/**
 * 归一化卡片上的可点选项。
 *
 * <p>与 CHOICE 事件同一套边界（2~6 项、id / label 非空、id 不重复），不合格整份丢弃：
 * 宁可这一张卡没有芯片，也不渲染一组点了会对错人的按钮。
 *
 * @param raw 原始选项字段（SSE 帧 / 落库 JSON）
 * @return 选项视图；没有或不合格时为 undefined
 */
function normalizeWorkflowChoice(raw: unknown): TrialChoiceView | undefined {
  if (!raw || typeof raw !== 'object') {
    return undefined
  }
  const data = raw as { question?: unknown; options?: unknown }
  if (!Array.isArray(data.options)) {
    return undefined
  }
  const options: { id: string; label: string }[] = []
  for (const item of data.options) {
    if (!item || typeof item !== 'object') {
      return undefined
    }
    const one = item as { id?: unknown; label?: unknown }
    const id = typeof one.id === 'string' ? one.id.trim() : ''
    const label = typeof one.label === 'string' ? one.label.trim() : ''
    if (!id || !label) {
      return undefined
    }
    if (options.some((row) => row.id.toLowerCase() === id.toLowerCase())) {
      return undefined
    }
    options.push({ id, label })
  }
  if (options.length < 2 || options.length > 6) {
    return undefined
  }
  return { question: typeof data.question === 'string' ? data.question.trim() : '', options }
}

/**
 * 卡片标题用的文件名：只取末段，避免子目录把卡片撑宽。
 *
 * @param fileName 相对工作区根的路径
 * @return 末段文件名
 */
export function fileNameOf(fileName: string) {
  const normalized = (fileName || '').replace(/\\/g, '/')
  const slash = normalized.lastIndexOf('/')
  return slash >= 0 ? normalized.slice(slash + 1) : normalized
}

/**
 * 体积展示。与服务端 GeneratedFile#humanSize 口径一致，避免前后端两套数字。
 *
 * @param size 字节数；< 0 表示未知
 * @return 如 {@code 2.0 KB} / {@code 大小未知}
 */
export function formatFileSize(size: number) {
  if (!Number.isFinite(size) || size < 0) {
    return '大小未知'
  }
  if (size < 1024) {
    return `${size} B`
  }
  const kb = size / 1024
  if (kb < 1024) {
    return `${kb.toFixed(1)} KB`
  }
  return `${(kb / 1024).toFixed(1)} MB`
}

/**
 * 思考过程折叠区内的片段：路由 + 推理 + 工具，保持事件顺序。
 * 展示层合成一个「思考过程」头，不再按片段拆多个同名头。
 */
export function processBlocks(blocks: AssistantBlock[]): AssistantBlock[] {
  return blocks.filter((block) => block.kind === 'route' || block.kind === 'reasoning' || block.kind === 'tool')
}

/** 思考时间线一步。连续 reasoning 在入库/追加时已合并，这里不再按 token 拆。 */
export type ProcessStep = {
  type: 'route' | 'reasoning' | 'tool_call' | 'tool_result'
  title: string
  text: string
  /**
   * 工具块状态（仅 tool_call）：`running` 表示引擎已开始、结果还没回来。
   *
   * <p>缺省＝已完成。前端据此把「正在调用」画成蓝色胶囊，而不是等结果才出现。
   */
  state?: 'running' | 'done' | 'error'
  /**
   * 本次工具调用是否实际走容器后端（仅 tool_call）。
   *
   * <p>缺省＝目录隔离或旧回放未采集；胶囊据此决定是否在句尾显示【容器】。
   */
  sandbox?: 'container'
}

/**
 * 多 Agent 思考分块。进行中与结束后同一结构，禁止收束拍扁成单时间线。
 * decision：父级完整路由列表；agent：标题固定「路由到 {名}」+ route_key，块内仅该子步骤。
 */
export type ProcessLane = {
  kind: 'decision' | 'agent' | 'note'
  /** 块标题。agent 为「路由到 {显示名}」 */
  title: string
  routeKey?: string
  /** 该泳道对应的参与者身份（begin 帧给的 id）；历史数据为空 */
  participantId?: string
  /**
   * begin 帧的 kind。方案 / 工作流 / 专家的父子只认它，不认候选池类型。
   * 历史泳道没有该字段时不回填。
   */
  participantKind?: string
  /**
   * begin 帧的 depth。更深的 scheme 才是父块。没有数字就不认父。
   */
  participantDepth?: number
  /** 决策 JSON / 依据 / 其它路由说明 */
  body?: string
  /**
   * 该参与者是否已经结束：done / failed / aborted（来自后端 participant 终态帧）。
   *
   * <p>缺省＝仍在进行。投影据此按人放进行态，而不是跟着整轮 streaming 一起转。
   */
  closed?: 'done' | 'failed' | 'aborted'
  steps: ProcessStep[]
}

/**
 * 调试皮肤把「没有参与者身份、又没被任何泳道接住」的推理和工具收成的那一条标题。
 *
 * <p>只给 {@link lanesForDebugSkin} 使用。工作台投影不读它，因此不会多出一张匿名卡。
 */
export const DEBUG_THINK_TITLE = '思考过程'

/**
 * 多路由按子 Agent 分块；单路由仍一块。
 * 一条事件里用分号拼起来的多段「路由到」，仍按段切开。
 *
 * <p>参与者卡只从带身份的 begin / 路由行建立。一个 begin id 全程只有一条泳道。
 * 思考和工具只追加到这条已有泳道上；begin 还没到的增量按 id 暂存，等这条泳道出现再并进去。
 * 没有 begin 的块不按名字开卡。没有身份的推理 / 工具也不在这里收成匿名「执行」泳道。
 *
 * <p>「方案结论：」之后的增量不进任何参与者泳道。它们属于这一条汇总记录，
 * 不写回方案卡（否则同一段正文会出现两次），也不按块上的名字再开一张。
 *
 * <p>单 Agent 调试皮肤要看见这些被丢掉的过程，走 {@link lanesForDebugSkin}，不要放宽本函数。
 */
export function processLanes(blocks: AssistantBlock[]): ProcessLane[] {
  return projectProcessLanes(blocks).lanes
}

/**
 * 调试皮肤的思考泳道。所属域：runtime（前端投影）。
 *
 * <p>工作台继续用 {@link processLanes}：无身份过程不建卡。
 * 调试皮肤的「思考过程」折叠只认泳道是否非空，单 Agent 又没有 begin 帧，
 * 所以这里在严格投影之后，把被丢掉的无身份推理和工具收成一条，标题固定为
 * {@link DEBUG_THINK_TITLE}。已挂到某位参与者身上的步骤不重复收。
 *
 * @param blocks 一轮助手块（含终答；终答不会进这条泳道）
 * @return 严格泳道；若确有被丢掉的过程，末尾再加一条「思考过程」
 */
/**
 * 调试皮肤里，哪一块才是这一轮的终答。
 * 后面还有工具或推理的助手正文是中途说明，下标为 -1，表示现在还没有终答。
 *
 * @param blocks 一轮助手块
 * @return 终答块下标；没有则 -1
 */
export function finalAnswerIndex(blocks: AssistantBlock[]): number {
  let last = -1
  for (let i = 0; i < blocks.length; i += 1) {
    if (blocks[i].kind === 'assistant' && (blocks[i].text || '').trim()) {
      last = i
    }
  }
  if (last < 0) {
    return -1
  }
  for (let i = last + 1; i < blocks.length; i += 1) {
    const kind = blocks[i].kind
    if (kind === 'tool' || kind === 'reasoning' || kind === 'step') {
      return -1
    }
  }
  return last
}

/**
 * 调试皮肤把工具前的助手正文收进思考。终答那一块保持原样，避免同一段既在推理里又当终稿。
 * 工作台不走这里。
 *
 * @param blocks 一轮助手块
 * @return 给思考泳道用的块；没有中途说明时返回原数组
 */
export function foldInterimAnswers(blocks: AssistantBlock[]): AssistantBlock[] {
  const finalIndex = finalAnswerIndex(blocks)
  let changed = false
  const next = blocks.map((block, index) => {
    if (block.kind === 'assistant' && index !== finalIndex) {
      changed = true
      return { ...block, kind: 'reasoning' as const }
    }
    return block
  })
  return changed ? next : blocks
}

export function lanesForDebugSkin(blocks: AssistantBlock[]): ProcessLane[] {
  const projected = projectProcessLanes(blocks)
  const steps: ProcessStep[] = []
  for (const block of projected.dropped) {
    appendBlockSteps(steps, block)
  }
  if (!steps.length) {
    return projected.lanes
  }
  return [
    ...projected.lanes,
    {
      kind: 'note',
      title: DEBUG_THINK_TITLE,
      steps
    }
  ]
}

/**
 * 与 {@link processLanes} 同一次扫描。`dropped` 只记录没有身份、且没有当前参与者可挂的推理 / 工具。
 * 调用方不得把这份列表再塞回工作台建卡。
 *
 * @param blocks 一轮里会进入思考时间线的块来源
 * @return 严格泳道，以及被严格规则丢掉的过程块（保持到达顺序）
 */
function projectProcessLanes(blocks: AssistantBlock[]): { lanes: ProcessLane[]; dropped: AssistantBlock[] } {
  const lanes: ProcessLane[] = []
  const dropped: AssistantBlock[] = []
  let current: ProcessLane | undefined
  // 身份 → 泳道。思考 / 工具按参与者 id 归位，不按「最后一条 route 文案」认人。
  const byParticipant = new Map<string, ProcessLane>()
  // begin 还没到的思考 / 工具，按 id 暂存。对上 begin 再并进那一条，对不上也不按名字建卡。
  const heldSteps = new Map<string, ProcessStep[]>()
  // 身份帧还没到时先记下的路由依据，对上同名身份泳道后再并进去；对不上就丢掉，不据此建卡。
  const pendingRoutes: ProcessLane[] = []
  /*
   * 是否处于「汇总」阶段：`方案结论：X` 之后的过程事件属于汇总那条独立记录。
   * 不能回填到上一位子专家，也不能因为原泳道被暂停查找就按名字再开一张。
   */
  let conclusionPhase = false

  for (const block of processBlocks(blocks)) {
    if (block.kind === 'route') {
      for (const piece of splitRoutePieces(block.text)) {
        // 汇总标记不是参与者：从这里起，后续过程事件不再归属上一位
        if (piece.startsWith('方案结论：')) {
          conclusionPhase = true
          current = undefined
          continue
        }
        const lane = routeLane(piece)
        if (!lane) {
          continue
        }
        // 终态随身份行一起到达：泳道据此退出进行态（整轮还在跑，但这一位已经结束）
        if (block.closed) {
          lane.closed = block.closed
        }
        // kind / depth 跟 begin 块走，后面归组只读泳道上的这两项
        copyParticipantShape(lane, block)
        if (lane.kind !== 'agent') {
          // 决策 / 说明不是参与者，入列但不成为当前作者
          lanes.push(lane)
          current = undefined
          continue
        }
        conclusionPhase = false
        const existing = findAgentLane(lanes, lane)
        // 同名且是同一位才并进已有泳道。另一位即使展示名碰巧相同，也不能把已贴上的身份改挂过去。
        const samePerson = !!existing?.participantId
          && (!block.participantId || existing.participantId === block.participantId)
        if (existing && samePerson) {
          if (!existing.body && lane.body) {
            existing.body = lane.body
          }
          if (block.participantId) {
            existing.participantId = block.participantId
            byParticipant.set(block.participantId, existing)
            // begin 之前先到的思考 / 工具并进这一张，不另开
            absorbHeldSteps(existing, heldSteps, block.participantId)
          }
          // 终态只增不减：先到的 done 不会被后到的旧数据抹掉
          if (!existing.closed && block.closed) {
            existing.closed = block.closed
          }
          copyParticipantShape(existing, block)
          current = existing
          continue
        }
        if (!block.participantId) {
          // 没有身份：不新建参与者，只暂存依据
          rememberPendingRoute(pendingRoutes, lane)
          continue
        }
        lane.participantId = block.participantId
        copyParticipantShape(lane, block)
        const pending = takePendingRoute(pendingRoutes, lane)
        if (pending?.body && !lane.body) {
          lane.body = pending.body
        }
        absorbHeldSteps(lane, heldSteps, block.participantId)
        lanes.push(lane)
        byParticipant.set(block.participantId, lane)
        current = lane
      }
      continue
    }
    /*
     * 汇总标记之后：思考 / 工具只留给「方案结论：」那一条记录。
     * 不写回已经 begin 的方案或子专家（分流卡保持原样，正文也不会写第二遍），
     * 也不按块上的名字再开泳道。
     */
    if (conclusionPhase) {
      // 汇总之后的过程不进参与者泳道；调试皮肤稍后从 dropped 收成一条思考过程
      dropped.push(block)
      continue
    }
    const id = (block.participantId || '').trim()
    const begun = id ? byParticipant.get(id) : undefined
    if (begun) {
      // 同一个 begin id：后续增量回到这一张，不再新开
      current = begun
      appendBlockSteps(current.steps, block)
      continue
    }
    if (id) {
      // 还没有 begin：按 id 暂存。名字不能单独成为一张卡。
      holdUntilBegin(heldSteps, block)
      current = undefined
      continue
    }
    // 没有身份的过程事件不建卡。只有当前已经是某位参与者时才顺进去，避免挂错人之后又造一张。
    // 丢掉的块交给调试皮肤，不在这里补匿名「执行」泳道。
    if (!current || current.kind !== 'agent') {
      dropped.push(block)
      continue
    }
    appendBlockSteps(current.steps, block)
  }
  // 全程没有 begin 接住的过程：不按名字开卡，只留在最前给入口思考认领
  promoteUnbegunEntry(lanes, heldSteps)
  return { lanes, dropped }
}

/**
 * 把一条思考或工具块写进已有步骤。不新建泳道。
 *
 * @param steps 目标步骤（已有泳道或 begin 前的暂存）
 * @param block 思考 / 工具块
 */
function appendBlockSteps(steps: ProcessStep[], block: AssistantBlock) {
  if (block.kind === 'reasoning') {
    // 同组内连续推理合并为一步（防重推路由把流式拆成一词一步）
    appendReasoningStep(steps, block.text)
    return
  }
  const line = (block.text || '').trim()
  const result = (block.detail || '').trim()
  // 工具开始、结果还没回来：只记一条 running 胶囊，工具名在 toolName 上
  if (block.toolState === 'running' && !line) {
    const name = (block.toolName || '').trim()
    if (name) {
      steps.push({ type: 'tool_call', title: `调用工具 ${name}`, text: '', state: 'running' })
    }
    return
  }
  if (line) {
    steps.push({
      type: 'tool_call',
      title: toolCallTitle(line),
      text: toolCallBody(line),
      state: block.toolState === 'error' ? 'error' : 'done',
      ...(block.sandbox === 'container' ? { sandbox: 'container' as const } : {})
    })
  }
  if (result) {
    steps.push({ type: 'tool_result', title: '工具结果', text: result })
  }
}

/**
 * begin 还没出现时，按参与者 id 暂存思考 / 工具。
 *
 * @param held  id → 暂存步骤
 * @param block 带身份、但还没有泳道的块
 */
function holdUntilBegin(held: Map<string, ProcessStep[]>, block: AssistantBlock) {
  const id = (block.participantId || '').trim()
  if (!id) {
    return
  }
  const bucket = held.get(id) || []
  appendBlockSteps(bucket, block)
  if (bucket.length) {
    held.set(id, bucket)
  }
}

/**
 * 把某 id 在 begin 之前暂存的步骤并进它的唯一泳道，然后清掉暂存。
 *
 * @param lane 已经按 begin 建立的泳道
 * @param held 暂存
 * @param id   begin id
 */
function absorbHeldSteps(lane: ProcessLane, held: Map<string, ProcessStep[]>, id: string) {
  const steps = held.get(id)
  if (!steps?.length) {
    return
  }
  lane.steps.push(...steps)
  held.delete(id)
}

/**
 * 没有任何 begin 接住的过程，收成标题不是「路由到」的泳道，放在最前。
 *
 * <p>入口判定没有参与者 begin。这些推理只能给入口块认领，不能变成「路由到 {名}」的参与者卡。
 * 已经 begin 过的 id 不会留在这里。
 *
 * @param lanes 已建立的泳道（就地把入口思考插到最前）
 * @param held  仍未被 begin 接住的步骤
 */
function promoteUnbegunEntry(lanes: ProcessLane[], held: Map<string, ProcessStep[]>) {
  const entryLanes: ProcessLane[] = []
  for (const [id, steps] of held) {
    if (!steps.length) {
      continue
    }
    entryLanes.push({
      kind: 'agent',
      title: '执行',
      participantId: id,
      steps
    })
  }
  if (entryLanes.length) {
    lanes.unshift(...entryLanes)
  }
}

/**
 * 同名同 key 的参与者泳道。身份帧与稍后的「路由到」要并进同一块。
 *
 * @param lanes 已建立的泳道
 * @param lane  待并入的参与者块
 * @return 已有块；没有时为 undefined
 */
function findAgentLane(lanes: ProcessLane[], lane: ProcessLane): ProcessLane | undefined {
  return lanes.find(
    (item) => item.kind === 'agent' && item.title === lane.title && (item.routeKey || '') === (lane.routeKey || '')
  )
}

/**
 * 暂存一条还没有身份的路由依据。同名同 key 只留一份，后到的依据补进空位。
 *
 * @param pending 暂存列表
 * @param lane    本条路由
 */
function rememberPendingRoute(pending: ProcessLane[], lane: ProcessLane) {
  const existing = findAgentLane(pending, lane)
  if (!existing) {
    pending.push(lane)
    return
  }
  if (!existing.body && lane.body) {
    existing.body = lane.body
  }
}

/**
 * 取出并删除与身份泳道同名的暂存依据。
 *
 * @param pending 暂存列表
 * @param lane    已有身份的参与者块
 * @return 暂存依据；没有时为 undefined
 */
function takePendingRoute(pending: ProcessLane[], lane: ProcessLane): ProcessLane | undefined {
  const index = pending.findIndex(
    (item) => item.title === lane.title && (item.routeKey || '') === (lane.routeKey || '')
  )
  if (index < 0) {
    return undefined
  }
  const [found] = pending.splice(index, 1)
  return found
}

/**
 * 旧数据可能把多条「路由到」用中文分号拼成一条；新数据一条事件一段。
 *
 * <p>固定模板 / 串行模板的子块标题是「固定并行 1/2 · 某专家（key）」这一类，
 * 也要按分号切开，否则多个子会被当成一段说明。
 */
function splitRoutePieces(raw: string): string[] {
  const text = (raw || '').trim()
  if (!text) {
    return []
  }
  if (text.startsWith('路由决策')) {
    return [text]
  }
  return text
    .split(/；(?=路由到|固定并行|固定串行|路由后串行|竞争选优)/)
    .map((part) => part.trim())
    .filter(Boolean)
}

/**
 * 固定模板 / 串行模板的子块标题解析。
 *
 * <p>这些子块不是判路由出来的，但同样是「这一位参与者开始作答」的真实事件：
 * 后端写成「固定并行 1/2 · 制度知识专家（policy）」。只把它当说明句，
 * 消息流就会看不见这些专家。这里归一成与「路由到 X」同构的参与者块。
 *
 * <p>必须用**窄口径**（只在「固定并行 / 固定串行 / 路由后串行 / 竞争选优」前缀上匹配）：
 * 宽口径会把「路由到 X（key），依据：…」整句一起吃掉，`依据` 永远进不了 {@code lane.body}，
 * 方案卡的内容框就只剩一句状态话。
 *
 * @param raw 一行路由摘要
 * @return 子块标题解析结果；不是模板子块时为 undefined
 */
function parseChildTitle(raw: string): { name: string; key: string } | undefined {
  return parseFixedChildTitle(raw)
}

/**
 * 把落库/SSE 的路由摘要收成一块：决策 / 子 Agent / 其它说明。
 */
function routeLane(raw: string): ProcessLane | undefined {
  const text = (raw || '').trim()
  if (!text) {
    return undefined
  }
  if (text.startsWith('路由决策')) {
    const body = text.replace(/^路由决策\s*/, '').trim()
    return { kind: 'decision', title: '路由决策', body: body || text, steps: [] }
  }
  // 固定模板 / 串行模板的子块：同样是某位专家开始作答，归一成参与者块
  const child = parseChildTitle(text)
  if (child?.name) {
    return {
      kind: 'agent',
      title: `路由到 ${child.name}`,
      routeKey: child.key || undefined,
      steps: []
    }
  }
  const matched = /^路由到\s*(.+?)(?:（([^）]*)）)?(?:，依据[：:]\s*(.*))?$/s.exec(text)
  if (!matched) {
    return { kind: 'note', title: '路由', body: text, steps: [] }
  }
  const name = (matched[1] || '').trim().replace(/，$/, '')
  const key = (matched[2] || '').trim()
  const reason = (matched[3] || '').trim()
  const title = name ? `路由到 ${name}` : '路由到'
  const lines: string[] = []
  if (reason) {
    lines.push(`依据：${reason}`)
  }
  return {
    kind: 'agent',
    title,
    routeKey: key || undefined,
    body: lines.join('\n') || undefined,
    steps: []
  }
}

/**
 * 流式收到路由事件时追加一块；多意图可连续多条「路由到…」。
 *
 * <p>若该参与者在 begin 时已补过占位路由行（只有名字与 route_key），这里**原位补全**
 * 这条块（补上「依据」），不另起一条——同一个参与者只会出一块。
 *
 * <p>并行子重推本子路由：只要「最近一条路由」已是同文案（中间可夹推理/工具），就跳过，
 * 避免打断 appendText 合并。
 *
 * <p>直播的 route 帧与内存快照都不带落库主键：同一句机械交接再次到达时，
 * 靠「上一版是否已经交过卷」区分「又一次复检」与「同一帧被重复推送」，
 * 见 {@link answeredSince}。刷新后先用回放重建、再接上不带主键的直播帧时，
 * 两边主键不成对，也按同一口径判断；两边都是不同落库主键的回放仍按主键判定。
 *
 * @param turn    目标助手轮
 * @param summary 路由摘要原文
 * @param participantId   当前归属身份（可空：历史流 / 决策块）
 * @param participantName 当前归属展示名（可空）
 * @param begin           true 表示这是 begin 占位行，稍后的真实路由要原位补全
 * @param identity        参与者种类 / 层级（可空）
 * @param sourceEventId   该路由来自哪一条落库事件（仅刷新回放传；直播与内存快照都不传）
 */
export function appendRoute(
  turn: ChatTurn,
  summary: string,
  participantId?: string,
  participantName?: string,
  begin?: boolean,
  identity?: { participantKind?: string; participantDepth?: number },
  sourceEventId?: number
) {
  const text = (summary || '').trim()
  if (!text) {
    return
  }
  /*
   * 身份只在「这条路由确实是这位参与者」时写入，避免把入口的 kind / depth 贴到决策行上。
   * 方案主的短交接（scheme-main）是例外：那一句是口语交接（「存在严重偏离，交回 X」），
   * 解析不出成员名，但它就是这位参与者唯一的路由行；直接认领后，
   * 判定思考才能按同一个 participantId 挂在这条短句下面（回放也走这份块）。
   *
   * 但下一位成员的派工行（「本轮计划 N/M · X」）不是方案主的话：直播里它偶尔仍带着
   * 上一条方案主身份到达，若被 scheme-main 认领，中栏会在判定短句后多出第二条方案主消息。
   * 这类行一律按普通派工处理，让投影按正文认出上场的成员。
   */
  const identityKind = (identity?.participantKind || '').trim()
  const dispatchLine = isChildDispatchLine(text)
  const sameOwner = identityKind === 'scheme-main'
    ? !dispatchLine
    : (routeNameOf(text) !== '' && routeNameOf(text) === (participantName || '').trim())
  // 同一位已经有路由行（begin 占位，或回放里身份已经贴上）：原位补全依据，不另起一块
  const placeholder = text.startsWith('路由到')
    ? [...turn.blocks].reverse().find((block) => block.kind === 'route'
      && sameRouteTarget(block.text, text)
      && (block.begin === true || (!!participantId && block.participantId === participantId)))
    : undefined
  if (placeholder) {
    placeholder.text = text
    placeholder.begin = false
    if (!placeholder.participantId && participantId && sameOwner) {
      placeholder.participantId = participantId
    }
    if (!placeholder.participantName && participantName && sameOwner) {
      placeholder.participantName = participantName
    }
    // 补全后的块换成本条事件的身份：后续同文去重据此判「是不是同一条事件」
    if (sourceEventId !== undefined) {
      placeholder.sourceEventId = sourceEventId
    }
    if (sameOwner) {
      copyParticipantShape(placeholder, identity)
    }
    return
  }
  const active = latestRouteBlock(turn.blocks)
  if (active && (active.text || '').trim() === text) {
    /*
     * 同文重复帧默认吞掉（重连 / 重复推送）。例外只有三种：
     *
     * 1) 「方案主判定短句 → 该成员自己的返工上场行」：两句文案本来就一样（后端把交回句
     *    同时当返工路由行），但说话人不同。吞掉后者会让返工正文并进上一版卡片里，
     *    直播看着像「短句落在返工正文之后」，回放却有两条访次——两边顺序就不一致了。
     *
     * 2) 回放里两条不同落库事件的同一句成员上场行：直播靠「上一条是方案主身份、这一条带了
     *    成员身份」区分；回放里这两条的身份可能都没贴上（机械交接行按规则不继承方案主身份）。
     *    但落库主键不同就说明这是**两次真的上场**，不是重复帧。吞掉它，检查第 N 次上场就少一条
     *    边界，后面的正文与选项卡会并回上一次检查的旧卡。同一条事件被处理后再次到达（主键相同）
     *    仍按重复帧吞掉。
     *
     * 3) 直播 / 内存快照 / 刷新后续上的直播里主键不成对：机械交接句再次到达时，只有
     *    「上一次交接点名的成员已经交过卷」才算又一次上场（见 {@link answeredSince}）。
     *    两条同文复检路由中间隔着一次检查结论时，第二条必须留下，投影才会另开一张检查卡；
     *    中间只有推理 / 工具或什么都没有，就是同一帧重复推送，照旧吞掉。
     *
     *    「主键不成对」既包括两边都没有主键（纯直播 / 内存快照），也包括一边来自落库回放、
     *    另一边是没有主键的直播帧：刷新后页面先用回放重建这一轮，已有路由块带数字主键，
     *    之后再到的直播帧不带主键。此时无法按「是否为同一条落库事件」判定，仍回到
     *    「这一版是否已经交过卷」——交过卷说明上一条交接带来的一次上场已经结束，
     *    这一条是又一次上场；没交过卷就是同一帧被重复推送。两边都是不同数字主键的
     *    回放仍走 2)，同一套判断每轮都走，不按会话、序号或成员名做特例。
     */
    const noteThenMember = (active.participantKind || '') === 'scheme-main'
      && !!participantId && participantId !== (active.participantId || '')
    const laterHandoff = !noteThenMember
      && isMemberHandoffLine(text)
      && sourceEventId !== undefined
      && active.sourceEventId !== undefined
      && active.sourceEventId !== sourceEventId
    /*
     * 主键至少一边缺席（纯直播 / 内存快照 / 刷新后续上的直播）时，才用「是否已交卷」区分。
     * 两边都有主键时不走这里：相同主键是同一事件的重复处理，不同主键已由 laterHandoff 放行。
     */
    const eventIdsUnpaired = sourceEventId == null || active.sourceEventId == null
    const reworkAgainByAnswer = !noteThenMember && !laterHandoff
      && eventIdsUnpaired
      && isReworkHandoffLine(text)
      && answeredSince(turn.blocks, latestRouteIndex(turn.blocks), handoffTargetNameOf(text, turn.blocks))
    if (!noteThenMember && !laterHandoff && !reworkAgainByAnswer) {
      return
    }
  }
  turn.blocks.push({
    id: nextBlockId(turn),
    kind: 'route',
    text,
    participantId: sameOwner ? participantId : undefined,
    participantName: sameOwner ? participantName : undefined,
    participantKind: sameOwner ? identity?.participantKind : undefined,
    participantDepth: sameOwner ? identity?.participantDepth : undefined,
    begin: begin === true ? true : undefined,
    sourceEventId
  })
}

/**
 * 把 begin 上的 kind / depth 补到已有块。已有值不覆盖。
 *
 * @param target 路由块或泳道
 * @param source kind / depth；可空
 */
function copyParticipantShape(
  target: { participantKind?: string; participantDepth?: number },
  source?: { participantKind?: string; participantDepth?: number }
) {
  if (!source) {
    return
  }
  if (!target.participantKind && source.participantKind) {
    target.participantKind = source.participantKind
  }
  if (target.participantDepth == null && typeof source.participantDepth === 'number') {
    target.participantDepth = source.participantDepth
  }
}

/**
 * 两条路由行是否指向同一位参与者（名字相同；双方都有 key 时 key 也必须相同）。
 *
 * @param left  已有路由行
 * @param right 新到的路由行
 * @return true 表示可以原位补全
 */
function sameRouteTarget(left: string, right: string): boolean {
  const a = parseRouteParticipant(left)
  const b = parseRouteParticipant(right)
  if (!a?.name || !b?.name || a.name !== b.name) {
    return false
  }
  const leftKey = (a.key || '').trim()
  const rightKey = (b.key || '').trim()
  return !leftKey || !rightKey || leftKey === rightKey
}

/**
 * 路由行里的展示名；解析不出时为空串（决策块 / 说明行不算参与者）。
 *
 * @param raw 路由行
 * @return 展示名
 */
function routeNameOf(raw: string): string {
  return (parseRouteParticipant(raw)?.name || '').trim()
}

/**
 * 从块列表末尾往前找最近一条路由正文；没有则空串。
 * 中间的推理/工具不改变「当前活动子路由」，供 laneBound 重推去重。
 */
function latestRouteText(blocks: AssistantBlock[]): string {
  return (latestRouteBlock(blocks)?.text || '').trim()
}

/**
 * 最近一条路由块本身（去重要看它的说话人，不能只比正文）。
 *
 * @param blocks 本轮块
 * @return 路由块；没有时 undefined
 */
function latestRouteBlock(blocks: AssistantBlock[]): AssistantBlock | undefined {
  for (let i = blocks.length - 1; i >= 0; i -= 1) {
    const block = blocks[i]
    if (block.kind === 'route') {
      return block
    }
  }
  return undefined
}

/**
 * 最近一条路由块的下标；没有路由块时 -1。
 *
 * <p>同文机械交接再次到达时，要从「那一条」之后看这位成员有没有交过卷，
 * 不能从结尾往前找正文——中间可能还夹着别的路由。
 *
 * @param blocks 本轮块
 * @return 下标；没有时 -1
 */
function latestRouteIndex(blocks: AssistantBlock[]): number {
  for (let i = blocks.length - 1; i >= 0; i -= 1) {
    if (blocks[i].kind === 'route') {
      return i
    }
  }
  return -1
}

/**
 * 从一条机械交接句里找出被点名的成员。
 *
 * <p>直播 / 内存快照的 route 块未必带身份（机械交接行按规则不继承方案主身份），
 * 只能从正文认人：取「本轮块上已经出现过的展示名」里被这句话包含的最长一位，
 * 同名前后缀（「游戏实现」与「游戏实现检查」）互相抢人时长名优先。
 *
 * @param text   路由正文
 * @param blocks 本轮已有的块
 * @return 被点名的展示名；不是交回 / 复检句、或没点到已知成员时为空串
 */
function handoffTargetNameOf(text: string, blocks: AssistantBlock[]): string {
  if (!isReworkHandoffLine(text)) {
    return ''
  }
  let hit = ''
  for (const block of blocks) {
    const name = (block.participantName || '').trim()
    if (name && text.includes(name) && name.length > hit.length) {
      hit = name
    }
  }
  return hit
}

/**
 * 上一条同文机械交接之后，被点名的成员是否已经交过卷。
 *
 * <p>直播的 route 帧与内存快照都不带落库主键，没法像回放那样按主键区分
 * 「又一次复检」和「同一帧被重复推送」。这一版是否已经产出了正文，就是直播里唯一稳定的分界：
 * 交过卷说明上一条交接带来的一次上场已经结束，这一条是在把同一位再次带上场；
 * 若中间只有推理 / 工具（同一次上场的流式过程）或什么都没有，就是同一帧重复到达。
 *
 * <p>只看 assistant 正文，不看 reasoning / tool：后者会在一次上场中途随时出现，
 * 拿它们当分界会把重复帧放大成多张卡。
 *
 * @param blocks    本轮已有的块
 * @param fromIndex 上一条同文路由块的下标
 * @param target    被交接点名的成员展示名
 * @return true 表示这是又一次上场；false 表示应按重复帧吞掉
 */
function answeredSince(blocks: AssistantBlock[], fromIndex: number, target: string): boolean {
  if (!target || fromIndex < 0) {
    return false
  }
  for (let i = fromIndex + 1; i < blocks.length; i += 1) {
    const block = blocks[i]
    if (block.kind !== 'assistant' || !(block.text || '').trim()) {
      continue
    }
    if ((block.participantName || '').trim() === target) {
      return true
    }
  }
  return false
}

/**
 * 同 lane 连续推理追加到上一步；工具/路由边界后开新「推理」步。
 * 空正文忽略；首段 trim 两端，续段保留原增量空白以免吃掉词间空格。
 */
function appendReasoningStep(steps: ProcessStep[], raw: string) {
  if (!(raw || '').trim()) {
    return
  }
  const last = steps[steps.length - 1]
  if (last && last.type === 'reasoning') {
    last.text += raw
    return
  }
  steps.push({ type: 'reasoning', title: '推理', text: raw.trim() })
}

/** 从「调用工具 name，参数 …」里抽出标题，失败后缀仍挂在 name 后。 */
function toolCallTitle(line: string): string {
  const failed = /·\s*失败/.test(line)
  const matched = /^调用工具\s+([^\s，,·]+)/.exec(line)
  if (matched) {
    return failed ? `调用工具 ${matched[1]} · 失败` : `调用工具 ${matched[1]}`
  }
  return failed ? '调用工具 · 失败' : '调用工具'
}

/** 参数正文；没有参数时给一行说明，避免步骤空壳。 */
function toolCallBody(line: string): string {
  const cleaned = line.replace(/\s*·\s*失败\s*$/, '')
  const idx = cleaned.indexOf('，参数 ')
  if (idx >= 0) {
    return cleaned.slice(idx + '，参数 '.length).trim() || '（无参数）'
  }
  const stripped = cleaned.replace(/^调用工具\s+[^\s，,·]+\s*/, '').trim()
  return stripped || '（无参数）'
}

/**
 * 计划执行模式里「一步」的展示结构。
 * steps 只放这一步内部的思考与工具，按事件顺序；不含其它步的内容。
 */
export interface PlanStepSection {
  seq: number
  title: string
  state: string
  text: string
  /** 时间线一行文案，服务端拼好；缺失时由展示层兜底 */
  line?: string
  steps: ProcessStep[]
}

/**
 * 计划执行模式一轮的分段视图。顺序即渲染顺序，不允许再按块位置自由浮排：
 * 计划阶段思考 → 计划卡 → 逐步执行（每步含自己的思考） → 终答。
 */
export interface TurnSections {
  /** 计划卡出现之前的思考（规划阶段的推理） */
  planPhase: ProcessStep[]
  /** 本轮的计划卡；没有计划时为 undefined */
  plan?: TrialPlanView
  /** 按 seq 升序的步骤进度 */
  execution: PlanStepSection[]
  /** 终答正文；可能为空（待批准或失败） */
  answer: string
  /** 本轮生成的可下载文件。渲染在终答之后，是「产物」而不是「过程」 */
  files: TrialFileView[]
  /** 装配说明等非错误提示，排在终答之后 */
  notes: string[]
  /** 失败说明，排在最后 */
  errors: string[]
}

/**
 * 这一轮是否是计划执行模式（含计划卡或步骤块）。
 * 是则走分段渲染，否则沿用 Router/ReAct 的「思考过程 + 块顺序」渲染。
 * @param item 助手轮
 */
export function isPlanFlow(item: ChatTurn): boolean {
  return item.blocks.some((block) => block.kind === 'plan' || block.kind === 'step')
}

/**
 * 把一轮的块切成四段：计划阶段思考 / 计划卡 / 逐步执行 / 终答。
 *
 * 归属规则（与后端落库顺序一一对应）：
 * - 计划卡之前的推理与工具归「计划阶段」；
 * - 某个 STEP 块（RUNNING）之后、下一个 STEP 之前的推理与工具归该步；
 * - 计划卡之后、第一个 STEP 之前的零散推理也归计划阶段，避免被丢掉；
 * - assistant 块一律进终答，绝不插到计划卡之前。
 *
 * @param blocks 该轮的块，按事件顺序
 * @return 分段视图
 */
export function turnSections(blocks: AssistantBlock[]): TurnSections {
  const planPhaseBlocks: AssistantBlock[] = []
  const buckets: { seq: number; title: string; state: string; text: string; line?: string; blocks: AssistantBlock[] }[] = []
  const notes: string[] = []
  const errors: string[] = []
  const files: TrialFileView[] = []
  let plan: TrialPlanView | undefined
  let current: (typeof buckets)[number] | undefined
  let answer = ''
  for (const block of blocks) {
    if (block.kind === 'plan' && block.plan) {
      plan = block.plan
      // 计划卡之后的推理不再算规划阶段；下一条 STEP 会重新开桶
      current = undefined
      continue
    }
    if (block.kind === 'step' && block.step) {
      const view = block.step
      /*
       * 方案本轮计划的 STEP 是派工坐标（planId / memberKey / dispatchId），不是单 Agent P&E
       * 的「某一步执行块」；真正的执行过程在 route / participant 卡里。若照 P&E 建桶，
       * 回放会把所有专家过程都挂到最后一步，并让计划卡下面出现一排空的「第 N 步」。
       */
      if (view.planId) {
        continue
      }
      // 同一 seq 的 RUNNING/DONE 是状态推进，必须合并成一个桶，不能新增行
      let bucket = buckets.find((item) => item.seq === view.seq)
      if (!bucket) {
        bucket = { seq: view.seq, title: view.title, state: view.state, text: view.text, line: view.line, blocks: [] }
        buckets.push(bucket)
      } else {
        bucket.state = view.state
        bucket.text = view.text
        bucket.line = view.line || bucket.line
        bucket.title = view.title || bucket.title
      }
      current = bucket
      continue
    }
    if (block.kind === 'assistant') {
      answer += block.text
      continue
    }
    if (block.kind === 'system') {
      notes.push(block.text)
      continue
    }
    if (block.kind === 'error') {
      errors.push(block.text)
      continue
    }
    if (block.kind === 'vision' || block.kind === 'preprocess') {
      // 识别结果是本轮素材，不属于任何执行步；由模板在卡片顶部单独渲染，这里直接跳过桶分配
      continue
    }
    if (block.kind === 'file') {
      // 产物不属于某一步的思考过程：由模板在卡片下方统一渲染下载卡片，这里不进任何桶
      if (block.file) {
        // 同一文件多次生成时按文件名去重，与 appendFile 的口径一致
        const index = files.findIndex((item) => item.fileName === block.file?.fileName)
        if (index >= 0) {
          files[index] = block.file
        } else {
          files.push(block.file)
        }
      }
      continue
    }
    if (block.kind === 'route' || block.kind === 'reasoning' || block.kind === 'tool') {
      if (current) {
        current.blocks.push(block)
      } else {
        planPhaseBlocks.push(block)
      }
    }
  }
  return {
    planPhase: simpleProcessSteps(planPhaseBlocks),
    plan,
    execution: buckets
      .slice()
      .sort((a, b) => a.seq - b.seq)
      .map((bucket) => ({
        seq: bucket.seq,
        title: bucket.title,
        state: bucket.state,
        text: bucket.text,
        line: bucket.line,
        steps: simpleProcessSteps(bucket.blocks)
      })),
    answer: answer.trim(),
    files,
    notes,
    errors
  }
}

/**
 * 扁平时间线：不生成「路由到 / 执行」这类分块头。
 * 计划阶段的推理与单步内部思考都不含路由语义，套 lane 头只会多出无信息的空标题。
 *
 * @param blocks 思考 / 工具 / 路由块，按事件顺序
 * @return 时间线步骤
 */
export function simpleProcessSteps(blocks: AssistantBlock[]): ProcessStep[] {
  const steps: ProcessStep[] = []
  for (const block of blocks) {
    if (block.kind === 'reasoning') {
      appendReasoningStep(steps, block.text)
      continue
    }
    if (block.kind === 'route') {
      const text = (block.text || '').trim()
      if (text) {
        steps.push({ type: 'route', title: '路由', text })
      }
      continue
    }
    const line = block.text.trim()
    const result = (block.detail || '').trim()
    // 工具开始（无结果）：只画「正在调用」胶囊
    if (block.toolState === 'running' && !line) {
      const name = (block.toolName || '').trim()
      if (name) {
        steps.push({ type: 'tool_call', title: `调用工具 ${name}`, text: '', state: 'running' })
      }
      continue
    }
    if (line) {
      steps.push({
        type: 'tool_call',
        title: toolCallTitle(line),
        text: toolCallBody(line),
        state: block.toolState === 'error' ? 'error' : 'done',
        ...(block.sandbox === 'container' ? { sandbox: 'container' as const } : {})
      })
    }
    if (result) {
      steps.push({ type: 'tool_result', title: '工具结果', text: result })
    }
  }
  return steps
}

/**
 * 就地推进计划卡状态，并同步「待批准」标记。
 *
 * 用于用户点「批准执行」后立刻把卡片从「待批准」改成「执行中」：
 * 批准接口要跑完整轮才返回，若等响应再刷新，界面会长时间停在「待批准」并只转个按钮。
 *
 * @param turn   该轮助手卡片
 * @param planId 目标计划；为空时取最后一个计划块
 * @param state  新状态（EXECUTING / REJECTED / DONE / FAILED）
 * @return 命中的计划块；没有时为 undefined
 */
export function advancePlanState(turn: ChatTurn, planId: string | undefined, state: string) {
  let hit: AssistantBlock | undefined
  for (let i = turn.blocks.length - 1; i >= 0; i -= 1) {
    const block = turn.blocks[i]
    if (block.kind !== 'plan' || !block.plan) {
      continue
    }
    if (!planId || block.plan.planId === planId) {
      hit = block
      break
    }
  }
  if (!hit || !hit.plan) {
    return undefined
  }
  hit.plan = { ...hit.plan, state }
  hit.text = hit.plan.summary || planText(hit.plan)
  // 待批准是唯一需要人工介入的状态；推进到其它状态后按钮必须立刻消失
  turn.planPending = state === 'PENDING'
  return hit
}

/** 左栏时间。空值返回空串。 */
export function formatRelativeTime(value?: string) {
  if (!value) {
    return ''
  }
  const date = new Date(value.replace(' ', 'T'))
  const time = date.getTime()
  if (Number.isNaN(time)) {
    return value
  }
  const delta = Date.now() - time
  if (delta < 60_000) {
    return '刚刚'
  }
  if (delta < 3_600_000) {
    return `${Math.floor(delta / 60_000)} 分钟前`
  }
  if (delta < 86_400_000) {
    return `${Math.floor(delta / 3_600_000)} 小时前`
  }
  if (delta < 7 * 86_400_000) {
    return `${Math.floor(delta / 86_400_000)} 天前`
  }
  const pad = (n: number) => (n < 10 ? `0${n}` : `${n}`)
  return `${date.getMonth() + 1}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}

/**
 * 给助手轮打上「编排调度卡」前端标记（ROUTER_TRACE）。
 *
 * <p>只影响前端时间线：不写入 agent_run_event、不参与 {@link turnsFromEvents} 回放，
 * 刷新后由试跑状态重新判定再挂上。插到块列表最前，保证「调度卡 → 思考 → 终答」的阅读顺序。
 *
 * @param turn 目标助手轮；用户轮直接忽略
 */
export function markRouterTrace(turn: ChatTurn) {
  if (turn.role !== 'assistant') {
    return
  }
  if (turn.blocks.some((block) => block.kind === 'ROUTER_TRACE')) {
    return
  }
  turn.blocks.unshift({ id: nextBlockId(turn), kind: 'ROUTER_TRACE', text: '正在调度…' })
}

/**
 * 这一轮是否带编排调度卡标记。
 * 仅用于展示层判位，不参与任何落库/回放逻辑。
 * @param turn 助手轮
 */
export function hasRouterTrace(turn: ChatTurn): boolean {
  return turn.role === 'assistant' && turn.blocks.some((block) => block.kind === 'ROUTER_TRACE')
}

/**
 * @param id          用户事件 id，用来生成稳定 key
 * @param text        气泡文字，只发图或只发文件时为空串
 * @param images      按发送顺序的图片地址，可空
 * @param attachments 图和文件的添加顺序，可空
 */
function userTurn(
  id: number,
  text: string,
  images: string[] = [],
  attachments: ChatTurn['attachments'] = []
): ChatTurn {
  return {
    key: `u-${id}`,
    role: 'user',
    text,
    images: images.length ? images : undefined,
    attachments: attachments.length ? attachments : undefined,
    blocks: [],
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

function pushBlock(turn: ChatTurn, block: AssistantBlock, sessionId?: number) {
  // 回放与直播共用 appendText / appendRoute：块上已经贴好的身份必须跟着走，不能在这里丢掉
  if (block.kind === 'reasoning' || block.kind === 'assistant') {
    // 回放助手事件的结论在 summary JSON 里，必须跟着正文走；丢掉就会退回去切 content_text
    // 身份帧同理：主纠错的判定思考靠 kind=scheme-main 挂回那条短句
    appendText(turn, block.kind, block.text, block.participantId, block.participantName, block.conclusion, {
      participantKind: block.participantKind,
      participantDepth: block.participantDepth
    })
    return
  }
  if (block.kind === 'route') {
    // 事件主键跟着走：回放里两句话同文但来自不同事件时，不能当成重复帧吞掉
    appendRoute(turn, block.text, block.participantId, block.participantName, block.begin, {
      participantKind: block.participantKind,
      participantDepth: block.participantDepth
    }, block.sourceEventId)
    return
  }
  // 计划与步骤也走 upsert：回放的是一串状态事件，必须原位合并而不是堆多张卡/多行
  if (block.kind === 'plan' && block.plan) {
    upsertPlan(turn, block.plan)
    return
  }
  if (block.kind === 'step' && block.step) {
    upsertStep(turn, block.step)
    return
  }
  // 产物也走去重：同一参与者同一文件多次生成只保留最新一条卡片。
  // 身份直接随块传入，刷新后文件仍挂原参与者，不再事后按「最后一位」回填。
  if (block.kind === 'file' && block.file) {
    appendFile(turn, block.file, block.participantId, block.participantName)
    return
  }
  // 选项也走去重：同一轮只保留一条 chips，重复回放原位覆盖
  if (block.kind === 'choice' && block.choice) {
    appendChoice(turn, block.choice, block.participantId, block.participantName)
    return
  }
  // 工作流卡片同理：同一轮同一工作流只保留最新一份快照
  if (block.kind === 'workflow' && block.workflow) {
    appendWorkflow(turn, block.workflow, block.participantId, block.participantName, sessionId)
    return
  }
  // 其余块（vision / system / error / ROUTER_TRACE）直接入列：补齐稳定 id 再 push，
  // 否则模板只能退回下标 key，插入视觉块时会整表重挂
  turn.blocks.push({ ...block, id: block.id || nextBlockId(turn) })
}

function blockFromEvent(item: TrialEvent): AssistantBlock | undefined {
  if (item.eventType === 'reasoning') {
    const text = displayText(item)
    return text ? { kind: 'reasoning', text } : undefined
  }
  if (item.eventType === 'tool') {
    // 容器标记可能落在调用行或结果段；整段先扫掉再拆分，旧数据没有标记就按原样
    const scan = readSandboxMarker(displayText(item) || (item.summary || '').trim())
    const raw = scan.text.trim()
    if (!raw) {
      return undefined
    }
    const sandbox = scan.container ? { sandbox: 'container' as const } : {}
    const split = raw.indexOf('\n\n')
    if (split < 0) {
      return { kind: 'tool', text: raw, ...sandbox }
    }
    const detail = raw.slice(split + 2).trim()
    return {
      kind: 'tool',
      text: raw.slice(0, split).trim(),
      detail: detail || undefined,
      ...sandbox
    }
  }
  if (item.eventType === 'assistant') {
    const text = displayText(item)
    const conclusion = memberConclusionOf(item.summary)
    // 摘要若是结论 JSON，不能再把它当正文：正文只认 contentText
    const body = (item.contentText || '').trim() ? text : ''
    if (!body && !conclusion) {
      return undefined
    }
    return { kind: 'assistant', text: body, conclusion: conclusion || undefined }
  }
  if (item.eventType === 'vision') {
    const text = displayText(item)
    return text ? { kind: 'vision', text } : undefined
  }
  if (item.eventType === 'preprocess') {
    const view = parsePreprocessEvent(item.contentText)
    if (view) {
      return { kind: 'preprocess', text: preprocessDisplayText(view), preprocess: view }
    }
    const fallback = (item.summary || '').trim()
    return fallback ? { kind: 'preprocess', text: fallback } : undefined
  }
  if (item.eventType === 'route') {
    const text = displayText(item)
    // 落库回放靠主键区分「两条同文事件」；内存快照没有主键（id 为空），appendRoute 按「上一版是否交过卷」区分
    return text ? { kind: 'route', text, sourceEventId: item.id } : undefined
  }
  if (item.eventType === 'plan') {
    // 正文是结构化 JSON；解析失败时退回摘要，至少让时间线知道这里有一份计划
    const plan = parsePlan(item.contentText)
    if (plan) {
      return { kind: 'plan', text: plan.summary || planText(plan), plan }
    }
    const fallback = (item.summary || '').trim()
    return fallback ? { kind: 'system', text: fallback } : undefined
  }
  if (item.eventType === 'step') {
    const step = parseStep(item.contentText)
    if (step) {
      return { kind: 'step', text: step.line || stepText(step), step }
    }
    const fallback = (item.summary || '').trim()
    return fallback ? { kind: 'step', text: fallback } : undefined
  }
  if (item.eventType === 'system') {
    const text = displayText(item)
    return text ? { kind: 'system', text } : undefined
  }
  if (item.eventType === 'file') {
    // 正文是 {"fileName","size","participantId","participantName"}；
    // downloadUrl 落库时不存（会话主键在路径里），故按当前会话现拼
    const file = parseFile(item.contentText, item.sessionId)
    if (!file) {
      const fallback = (item.summary || '').trim()
      return fallback ? { kind: 'system', text: fallback } : undefined
    }
    // 身份以落库字段为准：回放不再靠 carryReplayIdentity 猜作者
    const owner = fileOwnerOf(item.contentText)
    return {
      kind: 'file',
      text: fileNameOf(file.fileName),
      file,
      participantId: owner.id || undefined,
      participantName: owner.name || undefined
    }
  }
  if (item.eventType === 'workspace_conflict') {
    /*
     * 平台冲突选项卡的回执：正文是 {logicalPath,signature,action,receipt,renames}。
     * 解析不出合法结构时整块丢弃——回执不能凭空造，也不能把半截 JSON 当成已处理。
     * 它不是正文块：text 留空，只供冲突投影锚回作出选择的那一轮。
     */
    const view = parseWorkspaceConflictEvent(item.contentText, item.sessionId)
    return view ? { kind: 'workspace_conflict', text: '', workspaceConflict: view } : undefined
  }
  if (item.eventType === 'choice') {
    /*
     * 结构化选项：正文是 {"question","options"}（与 SSE 帧同形），摘要是问题句。
     * 解析不出合法结构时整块丢弃——回放也不能凭空造一组按钮。
     */
    const choice = parseChoiceEvent(item.contentText)
    if (!choice) {
      return undefined
    }
    /*
     * 回放里用事件主键作为卡片身份：同一轮有多张选项卡时，前端才能精确收口
     * 被点的那一张，而不是命中最早一块。正文没带主键（历史帧）时以此为准。
     *
     * 已答复帧例外：历史回执行没有主键，若把「回执行自己的 id」当成卡片身份，
     * 就会和它对应的等待卡分家、多出一张重复卡；保持无主键，按同一位参与者
     * 合并回原卡（新写的回执行由后端带被答复那张卡的主键）。
     */
    if (choice.eventId == null && !choice.reply && typeof item.id === 'number') {
      choice.eventId = item.id
    }
    return { kind: 'choice', text: choice.question, choice }
  }
  if (item.eventType === 'workflow') {
    /*
     * 工作流执行卡片：正文是 {name,code,status,answer,nodes} 的 JSON（与 SSE 帧同形）。
     * 正文残缺（历史截断）时不再整块丢弃：用事件摘要合成一张「已结束」占位卡，
     * 让这一轮仍有收口标记，旧的等待卡也能被接管。
     */
    const workflow = parseWorkflowEvent(item.contentText, item.sessionId)
      || placeholderWorkflow(item.summary)
    return workflow ? { kind: 'workflow', text: workflow.name || workflow.code, workflow } : undefined
  }
  if (item.eventType === 'error') {
    const text = displayText(item)
    return text ? { kind: 'error', text } : undefined
  }
  /*
   * 参与者身份帧：刷新时读的是进行中一轮的内存快照，此刻该步可能还没产出任何思考 / 工具。
   * 补一条占位路由块，页面才能与实时一致地先出块。
   * begin=false 的归属切换不建块，但会在主循环里切换 active（见 {@link readParticipantSwitch}）。
   */
  if (item.eventType === 'participant') {
    return participantBeginBlock(item)
  }
  return undefined
}

/**
 * 身份帧 → 占位路由块。所属域：runtime（前端）。
 *
 * <p>只认 begin=true 且 id / 名字齐全的帧；入口与汇总是「块由内容建立」的两位，
 * 它们不吃占位（补了会多出一位不存在的参与者）。与 {@link appendParticipantBegin} 同口径。
 *
 * @param item 落库 / 快照里的 participant 事件
 * @return 占位路由块；不入列时返回 undefined
 */
function participantBeginBlock(item: TrialEvent): AssistantBlock | undefined {
  const who = readParticipantEvent(item)
  /*
   * 入口、汇总结论与方案主短交接（scheme-main）都不占专家位：
   * 入口靠身份 id 认思考，结论靠「方案结论：」标记，主纠错靠随后那条短句 route 认领。
   */
  if (!who?.begin || who.kind === 'gateway' || who.kind === 'conclusion' || who.kind === 'scheme-main') {
    return undefined
  }
  return {
    kind: 'route',
    text: who.routeKey ? `路由到 ${who.name}（${who.routeKey}）` : `路由到 ${who.name}`,
    participantId: who.id,
    participantName: who.name,
    participantKind: who.kind || undefined,
    participantDepth: who.depth,
    begin: true
  }
}

/**
 * 读一条 participant 事件正文。半截 JSON 直接放弃，不让回放整轮失败。
 *
 * @param item 落库事件
 * @return 身份；不是 begin 或字段不全时为 undefined
 */
function readParticipantEvent(item: TrialEvent): (ReplaySpeaker & { begin: boolean; routeKey: string }) | undefined {
  const raw = (item.contentText || '').trim()
  if (!raw || raw[0] !== '{') {
    return undefined
  }
  let chunk: { id?: string; name?: string; kind?: string; routeKey?: string; begin?: boolean; depth?: number }
  try {
    chunk = JSON.parse(raw)
  } catch {
    return undefined
  }
  const id = (chunk?.id || '').trim()
  const name = (chunk?.name || '').trim()
  if (!chunk || chunk.begin !== true || !id || !name) {
    return undefined
  }
  return {
    id,
    name,
    kind: (chunk.kind || '').trim(),
    routeKey: (chunk.routeKey || '').trim(),
    begin: true,
    depth: typeof chunk.depth === 'number' ? chunk.depth : undefined
  }
}

/**
 * 读一条纯归属切换帧（{@code begin=false} 且没有 {@code state}）。所属域：runtime（前端回放）。
 *
 * <p>为什么必须认：并行两路同时流式时，内存快照 / 失败补写会在每段正文前补一帧归属，
 * 让 A 的增量与 B 的增量各自落到自己的成员卡。回放若只认 begin，后到的正文会按
 * 「最近一次开始的成员」归属，A 的卡上就会出现 B 的句子并切出半截词。
 *
 * <p>与终态帧的区分：带 {@code state} 的是收口，不能拿来切换说话人；这里只认没有 state 的帧。
 *
 * @param item 回放事件
 * @return 切换后的说话人；不是合法归属帧时为 undefined
 */
function readParticipantSwitch(item: TrialEvent): ReplaySpeaker | undefined {
  const raw = (item.contentText || '').trim()
  if (!raw || raw[0] !== '{') {
    return undefined
  }
  let chunk: { id?: string; name?: string; kind?: string; depth?: number; begin?: boolean; state?: string }
  try {
    chunk = JSON.parse(raw)
  } catch {
    return undefined
  }
  const id = (chunk?.id || '').trim()
  const name = (chunk?.name || '').trim()
  // begin=true 是建块帧，带 state 的是终态帧；两者都不是纯归属切换
  if (!chunk || chunk.begin === true || (chunk.state || '').trim() || !id || !name) {
    return undefined
  }
  return {
    id,
    name,
    kind: (chunk.kind || '').trim(),
    depth: typeof chunk.depth === 'number' ? chunk.depth : undefined
  }
}

/**
 * 读一条 participant 终态事件（{@code begin=false} + {@code state}）。
 *
 * <p>为什么要单独解析：{@link readParticipantEvent} 只认 begin 帧，终态帧不能用来换人，
 * 但它必须能把「这一位已结束」落到已有的 route 块上，否则刷新回放（进行中一轮的内存快照）
 * 里所有成员都只能等整轮结束才停转。
 *
 * <p>只认带 state 的帧：{@code begin=false} 但没有 state 的是纯归属切换，不是收口，
 * 老数据 / 老前端都按忽略处理，行为不变。
 *
 * @param item 事件（内存快照 / 落库）
 * @return 终态身份；不是终态帧或字段不全时为 undefined
 */
function readParticipantEnd(
  item: TrialEvent
): { id: string; name: string; state: string; note: string; conclusion: string } | undefined {
  const raw = (item.contentText || '').trim()
  if (!raw || raw[0] !== '{') {
    return undefined
  }
  let chunk: { id?: string; name?: string; state?: string; note?: string; begin?: boolean; conclusion?: string }
  try {
    chunk = JSON.parse(raw)
  } catch {
    return undefined
  }
  const id = (chunk?.id || '').trim()
  const state = (chunk?.state || '').trim()
  // begin=true 是开始帧；没有 state 的是纯归属帧。两者都不是「结束」
  if (!chunk || chunk.begin === true || !id || !state) {
    return undefined
  }
  return {
    id,
    name: (chunk.name || '').trim(),
    state,
    note: (chunk.note || '').trim(),
    conclusion: (chunk.conclusion || '').trim()
  }
}

/**
 * 从助手事件摘要里读一句话结论。
 *
 * <p>只有 {@code {"memberConclusion":"..."}} 才算。旧摘要是截断正文，解析失败就当没有，
 * 不把正文前几个字当成结论。
 *
 * @param summary 事件摘要
 * @return 一句话；没有时为空串
 */
function memberConclusionOf(summary?: string): string {
  const raw = (summary || '').trim()
  if (!raw || raw[0] !== '{') {
    return ''
  }
  try {
    const parsed = JSON.parse(raw) as { memberConclusion?: unknown }
    return typeof parsed.memberConclusion === 'string' ? parsed.memberConclusion.trim() : ''
  } catch {
    return ''
  }
}

/** 展示优先用正文，旧数据没有 contentText 时退回短摘要。 */
function displayText(item: TrialEvent): string {
  const full = (item.contentText || '').trim()
  if (full) {
    return full
  }
  return (item.summary || '').trim()
}

/**
 * 解析落库的工作流卡片事件正文（{@code {"name","code","status","answer","nodes"}}）。
 *
 * <p>与 SSE 帧同形，因此直接复用 {@link normalizeWorkflow}：两条来源一套口径，
 * 不会出现「实时看得到、刷新后字段对不上」。
 *
 * @param raw 事件正文 JSON，可空
 * @return 归一化视图；空正文 / 半截 JSON / 缺名字与编码时为 undefined
 */
/**
 * 解析入口预处理事件正文（与 SSE `preprocess` 帧同一形状）。
 *
 * @param raw 事件正文 JSON，可空
 * @return 快照；半截 JSON 放弃，不让回放整轮失败
 */
export function parsePreprocessEvent(raw: string | undefined): TrialPreprocessView | undefined {
  const text = (raw || '').trim()
  if (!text || text.charAt(0) !== '{') {
    return undefined
  }
  try {
    const node = JSON.parse(text) as {
      status?: unknown
      tasks?: unknown
      hint?: unknown
      summary?: unknown
      text?: unknown
    }
    const tasks = Array.isArray(node.tasks)
      ? node.tasks.filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
      : []
    return {
      status: typeof node.status === 'string' && node.status.trim() ? node.status.trim() : 'running',
      tasks,
      hint: typeof node.hint === 'string' ? node.hint : '',
      summary: typeof node.summary === 'string' ? node.summary : '',
      text: typeof node.text === 'string' ? node.text : ''
    }
  } catch {
    return undefined
  }
}

export function parseWorkflowEvent(
  raw: string | undefined,
  sessionId?: number
): TrialWorkflowView | undefined {
  const text = (raw || '').trim()
  if (!text) {
    return undefined
  }
  try {
    return normalizeWorkflow(JSON.parse(text) as WorkflowSnapshotInput, sessionId)
  } catch {
    // 半截 JSON（列宽截断 / 历史脏数据）：交给 placeholderWorkflow 出占位卡
    return undefined
  }
}

/** 事件摘要里的工作流名：后端摘要固定是「工作流「名字」状态」 */
const WORKFLOW_SUMMARY_NAME = /「([^」]+)」/

/**
 * 由事件摘要合成一张占位卡（回放兜底）。所属域：runtime（前端）。
 *
 * <p>为什么不能继续「解析失败就整块丢弃」：执行卡片是这一轮唯一的收口标记。
 * 丢掉它之后，上一轮停在「等待你的回复」的旧卡就没有新卡来接管，
 * 页面看起来像又退回去问了一遍——这正是历史截断事故的可见症状。
 *
 * <p>只从摘要里取「名字 + 状态」，不猜节点：没有名字时宁可不画卡，
 * 也不画一张无法归属到任何工作流的空卡。
 *
 * @param summary 事件摘要（形如「工作流「X」已完成」）；可空
 * @returns 占位卡；摘要里没有可用名字时为 undefined
 */
export function placeholderWorkflow(summary: string | undefined): TrialWorkflowView | undefined {
  const text = (summary || '').trim()
  if (!text) {
    return undefined
  }
  const matched = WORKFLOW_SUMMARY_NAME.exec(text)
  const name = (matched?.[1] || '').trim()
  if (!name) {
    return undefined
  }
  // 状态只按摘要里的固定短语反推；认不出时给 UNKNOWN（前端按「详情不可用」展示，不转圈）
  let status = 'UNKNOWN'
  if (text.includes('已完成')) {
    status = 'SUCCESS'
  } else if (text.includes('运行失败')) {
    status = 'FAILED'
  } else if (text.includes('已取消') || text.includes('已中断')) {
    status = 'CANCELLED'
  } else if (text.includes('等待你的回复')) {
    status = 'WAITING_REPLY'
  }
  return {
    name,
    code: '',
    status,
    answer: '',
    nodes: [],
    degraded: true
  }
}

/**
 * 解析 CHOICE 事件正文（与 SSE `choice` 帧同一形状）。
 *
 * <p>边界与后端一致：`options` 必须是 2~6 项、每项 id / label 非空且 id 不重复，
 * 任何一条不合格就整份作废——宁可这一轮没有 chips，也不渲染一组点了会对错人的按钮。
 *
 * @param raw 事件正文 JSON，可空
 * @return 结构化选项；解析失败或越界时为 undefined
 */
export function parseChoiceEvent(raw: string | undefined): TrialChoiceView | undefined {
  const text = (raw || '').trim()
  if (!text) {
    return undefined
  }
  let data: { question?: unknown; options?: unknown; reply?: unknown; waiting?: unknown; eventId?: unknown }
  try {
    data = JSON.parse(text) as {
      question?: unknown; options?: unknown; reply?: unknown; waiting?: unknown; eventId?: unknown
    }
  } catch {
    // 半截 JSON（快照写入时被截断）：不出块，正文照常展示
    return undefined
  }
  if (!data) {
    return undefined
  }
  const question = typeof data.question === 'string' ? data.question.trim() : ''
  const reply = typeof data.reply === 'string' ? data.reply.trim() : ''
  const waiting = data.waiting === true
  // 直播「已答复」帧带落库主键：保留下来供页面精确收口被点的那张卡
  const eventId = typeof data.eventId === 'number' ? data.eventId : undefined
  const withId = (view: TrialChoiceView): TrialChoiceView => eventId != null ? { ...view, eventId } : view
  // 回复态允许 options 缺省 / 为空（选项已清掉），但必须有回复文案；普通选项没有 reply
  if (!Array.isArray(data.options)) {
    return reply ? withId({ question, options: [], reply, waiting }) : undefined
  }
  const options: { id: string; label: string }[] = []
  for (const item of data.options) {
    if (!item || typeof item !== 'object') {
      return reply ? withId({ question, options: [], reply, waiting }) : undefined
    }
    const one = item as { id?: unknown; label?: unknown }
    const id = typeof one.id === 'string' ? one.id.trim() : ''
    const label = typeof one.label === 'string' ? one.label.trim() : ''
    if (!id || !label) {
      return reply ? withId({ question, options: [], reply, waiting }) : undefined
    }
    if (options.some((row) => row.id.toLowerCase() === id.toLowerCase())) {
      return reply ? withId({ question, options: [], reply, waiting }) : undefined
    }
    options.push({ id, label })
  }
  if (options.length === 0) {
    return reply ? withId({ question, options: [], reply, waiting }) : undefined
  }
  if (options.length < 2 || options.length > 6) {
    return reply ? withId({ question, options: [], reply, waiting }) : undefined
  }
  return withId({ question, options, reply: reply || undefined, waiting })
}

/**
 * 从 FILE 正文里取「谁写的」。旧事件没有这两个字段，返回空串交给调用方走历史兜底。
 *
 * @param raw 事件正文 JSON
 * @returns 身份；缺失或解析失败时两项都是空串
 */
export function fileOwnerOf(raw: string | undefined): { id: string; name: string } {
  const text = (raw || '').trim()
  if (!text) {
    return { id: '', name: '' }
  }
  try {
    const data = JSON.parse(text) as { participantId?: unknown; participantName?: unknown }
    return {
      id: String(data?.participantId || '').trim(),
      name: String(data?.participantName || '').trim()
    }
  } catch {
    return { id: '', name: '' }
  }
}

/**
 * 解析 FILE 事件正文，并现场拼出下载地址。
 *
 * <p>为什么落库只存 fileName + size：会话主键在下载路径里，
 * 存进正文会随会话复制/迁移而失效；地址是「派生值」，回放时按当前会话现拼更稳。
 *
 * @param raw       事件正文 JSON
 * @param sessionId 事件所属会话；缺失时 downloadUrl 为空串，卡片仍可展示但置灰
 * @return 产物视图；解析失败时为 undefined
 */
export function parseFile(raw: string | undefined, sessionId?: number): TrialFileView | undefined {
  const text = (raw || '').trim()
  if (!text) {
    return undefined
  }
  try {
    const data = JSON.parse(text) as { fileName?: unknown; size?: unknown }
    const fileName = String(data?.fileName || '').trim()
    if (!fileName) {
      return undefined
    }
    const size = Number(data?.size)
    return {
      fileName,
      size: Number.isFinite(size) ? size : -1,
      // 会话主键缺失（异常快照）时不编造地址，交给卡片按「不可下载」渲染
      downloadUrl: sessionId ? buildDownloadUrl(sessionId, fileName) : ''
    }
  } catch {
    return undefined
  }
}

/**
 * 拼下载地址。编码规则与后端 TrialChunkWriter 的 downloadUrl 保持一致，
 * 保证「实时推送的卡片」与「刷新后回放的卡片」点下去打开的是同一个地址。
 *
 * @param sessionId 会话主键
 * @param fileName  相对工作区根的文件名
 * @return 以 /api 开头的下载路径
 */
export function buildDownloadUrl(sessionId: number, fileName: string) {
  return `/api/runtime/workspace/download?sessionId=${sessionId}&fileName=${encodeURIComponent(fileName)}`
}

/**
 * 解析 WORKSPACE_CONFLICT 事件正文。
 *
 * <p>正文是平台冲突回执的 JSON（logicalPath + signature + action + receipt + renames），
 * 与解除接口返回同一份结构。半截 JSON / 字段不全时返回 undefined：
 * 回执缺失只能让选项卡回执画不出来，不能让整轮回放失败。
 *
 * @param raw       content_text
 * @param sessionId 会话主键；用于按 entryId 拼改名文件的下载地址
 * @return 回执视图；解析失败为 undefined
 */
export function parseWorkspaceConflictEvent(
  raw: string | undefined,
  sessionId?: number
): TrialWorkspaceConflictView | undefined {
  const text = (raw || '').trim()
  if (!text || text[0] !== '{') {
    return undefined
  }
  let data: unknown
  try {
    data = JSON.parse(text)
  } catch {
    // 快照 / 历史数据可能被截断：不出块，正文照常展示
    return undefined
  }
  const receipt = workspaceConflictReceiptOf(data, sessionId)
  if (!receipt) {
    return undefined
  }
  return {
    logicalPath: receipt.logicalPath,
    signature: receipt.signature,
    action: receipt.action,
    receipt: receipt.receipt,
    renames: receipt.renames.map((rename) => ({
      fromPath: rename.fromPath,
      toPath: rename.toPath,
      entryId: rename.entryId,
      size: rename.size,
      displayName: rename.displayName,
      downloadUrl: rename.downloadUrl
    }))
  }
}

/**
 * 解析计划成员数组；members 与 replannedRoute 共用同一份字段口径。
 *
 * <p>dependsOn / task 必须一起解析：计划卡画多路、回放还原等待关系都靠它，
 * 只留 key/title/role 会让刷新后的计划退化成没有依赖的单列清单。
 *
 * @param value 原始数组节点；非数组时 undefined
 * @return 成员列表；缺失 / 形状不对时 undefined
 */
function parsePlanMembers(value: unknown): TrialPlanMember[] | undefined {
  if (!Array.isArray(value)) {
    return undefined
  }
  return value.map((item) => ({
    key: String(item?.key || ''),
    title: String(item?.title || ''),
    role: String(item?.role || 'WORK'),
    task: typeof item?.task === 'string' ? item.task : undefined,
    dependsOn: Array.isArray(item?.dependsOn)
      ? item.dependsOn.map((key: unknown) => String(key || '')).filter(Boolean)
      : [],
    barrier: item?.barrier === true
  }))
}

/**
 * 解析 PLAN 事件/SSE 帧的 JSON 正文。
 * 字段与后端 PlanJson 一致；形状不对时返回 undefined，由调用方退回摘要展示。
 *
 * @param raw content_text 或 SSE data
 * @return 计划视图；解析失败为 undefined
 */
export function parsePlan(raw?: string): TrialPlanView | undefined {
  const text = (raw || '').trim()
  if (!text) {
    return undefined
  }
  try {
    const data = JSON.parse(text) as Partial<TrialPlanView>
    if (!data || typeof data !== 'object') {
      return undefined
    }
    const steps = Array.isArray(data.steps) ? data.steps : []
    return {
      planId: String(data.planId || ''),
      state: String(data.state || 'FAILED'),
      summary: typeof data.summary === 'string' ? data.summary : undefined,
      steps: steps.map((item) => ({
        seq: Number(item?.seq) || 0,
        title: String(item?.title || ''),
        detail: String(item?.detail || '')
      })),
      version: Number.isFinite(Number(data.version)) ? Number(data.version) : undefined,
      // dependsOn / task 必须一起解析：计划卡画多路、回放还原等待关系都靠它，
      // 只留 key/title/role 会让刷新后的计划退化成没有依赖的单列清单。
      members: parsePlanMembers(data.members),
      // 动态补人展示：重排路线与补上的人；旧事件没有这两个字段，保持 undefined。
      replannedRoute: parsePlanMembers(data.replannedRoute),
      addedKeys: Array.isArray(data.addedKeys)
        ? data.addedKeys.map((key: unknown) => String(key || '')).filter(Boolean)
        : undefined,
      gates: Array.isArray(data.gates)
        ? data.gates.map((item) => ({
            gateKey: String(item?.gateKey || ''),
            reworkToKey: String(item?.reworkToKey || ''),
            maxRounds: Number(item?.maxRounds) || 1,
            onExhaust: String(item?.onExhaust || 'ACCEPT_CURRENT')
          }))
        : undefined,
      join: data.join && typeof data.join === 'object'
        ? {
            policy: String((data.join as TrialPlanJoin).policy || 'WAIT_ALL'),
            timeoutPolicy: (data.join as TrialPlanJoin).timeoutPolicy,
            partialPolicy: (data.join as TrialPlanJoin).partialPolicy
          }
        : undefined,
      // 兼容旧事件：没有这个字段视为未开启依赖派工，保持原来的列表/光标展示。
      dependencyDispatch: data.dependencyDispatch === true,
      cursor: data.cursor && typeof data.cursor === 'object'
        ? {
            stepIndex: Number((data.cursor as TrialPlanCursor).stepIndex) || 1,
            currentKey: String((data.cursor as TrialPlanCursor).currentKey || ''),
            round: Number((data.cursor as TrialPlanCursor).round) || 1,
            state: String((data.cursor as TrialPlanCursor).state || 'EXECUTING')
          }
        : undefined
    }
  } catch {
    return undefined
  }
}

/**
 * 解析 STEP 事件/SSE 帧的 JSON 正文。
 *
 * @param raw content_text 或 SSE data
 * @return 单步视图；解析失败为 undefined
 */
export function parseStep(raw?: string): TrialStepView | undefined {
  const text = (raw || '').trim()
  if (!text) {
    return undefined
  }
  try {
    const data = JSON.parse(text) as Partial<TrialStepView>
    if (!data || typeof data !== 'object') {
      return undefined
    }
    return {
      seq: Number(data.seq) || 0,
      title: String(data.title || ''),
      state: String(data.state || 'FAILED'),
      text: String(data.text || ''),
      line: typeof data.line === 'string' ? data.line : undefined,
      planId: typeof data.planId === 'string' ? data.planId : undefined,
      memberKey: typeof data.memberKey === 'string' ? data.memberKey : undefined,
      round: Number.isFinite(Number(data.round)) && data.round !== undefined ? Number(data.round) : undefined,
      dispatchId: typeof data.dispatchId === 'string' ? data.dispatchId : undefined,
      // 依赖只为本轮计划的并行展示服务；旧事件没有该字段时保持 undefined
      dependsOn: Array.isArray(data.dependsOn)
        ? data.dependsOn.map((key) => String(key || '')).filter(Boolean)
        : undefined
    }
  } catch {
    return undefined
  }
}

/** 计划块兜底文案：结构化数据在但服务端没给 summary 时用。 */
export function planText(plan: TrialPlanView): string {
  return `计划共 ${plan.steps.length} 步 · ${planStateText(plan.state)}`
}

/** 计划状态中文。未知状态不伪装成完成。 */
export function planStateText(state?: string): string {
  if (state === 'PENDING') return '待批准'
  if (state === 'EXECUTING') return '执行中'
  if (state === 'REJECTED') return '已取消'
  if (state === 'DONE') return '已完成'
  // 用户中断：中性收口，既不写「已完成」也不写「执行失败」
  if (state === 'CANCELLED') return '已结束'
  return '执行失败'
}

/** 单步状态中文。 */
export function stepStateText(state?: string): string {
  if (state === 'RUNNING') return '执行中'
  if (state === 'RETRYING') return '重试中'
  if (state === 'DONE') return '完成'
  return '失败'
}

/** 单步块兜底文案。 */
function stepText(step: TrialStepView): string {
  return `第 ${step.seq} 步 · ${step.title} · ${stepStateText(step.state)}`
}

/**
 * 计划状态帧把已知依赖清空时，沿用上一版同 key 成员的 dependsOn。
 *
 * <p>续跑 / 停等恢复重放的成员表偶尔不带 dependsOn（members 仍在、依赖为空）。
 * 直接覆盖会让中栏算路从两路塌成一段主轴，交接句随后按「上一条消息」拼错线路。
 * 同一 planId、同一版本号的成员键没变时，空依赖只是这帧缺字段，不是计划真的改成无依赖；
 * 新版本（动态重排）仍以新帧为准，不在这里拦。
 *
 * @param next     新帧成员
 * @param existing 上一版成员
 * @param sameVersion 新帧与上一版是否同一版本
 * @return 补齐依赖后的成员；无需补齐时原样返回
 */
function mergePlanMemberDeps(
  next: NonNullable<TrialPlanView['members']>,
  existing: NonNullable<TrialPlanView['members']> | undefined,
  sameVersion: boolean
): NonNullable<TrialPlanView['members']> {
  if (!sameVersion || !existing?.length) {
    return next
  }
  const byKey = new Map(existing.map((member) => [member.key, member]))
  let patched = false
  const merged = next.map((member) => {
    const previous = byKey.get(member.key)
    // 只有新帧确实把依赖清空、上一版有依赖时才补；非空依赖 / 新成员保持原样
    if ((member.dependsOn || []).length || !previous || !(previous.dependsOn || []).length) {
      return member
    }
    patched = true
    return { ...member, dependsOn: [...(previous.dependsOn || [])] }
  })
  return patched ? merged : next
}

/**
 * 合并动态补人键：同一 planId 的第二次补人只带新键，第一次补上的人不能被冲掉。
 *
 * <p>旧事件 / 普通状态帧不带这个字段（undefined），沿用上一版即可；
 * 回放按事件顺序累加，与直播得到同一份「补上的人」集合。
 *
 * @param previous 上一版补人键
 * @param next     新帧补人键；undefined 表示这帧没带
 * @return 合并后的补人键；两版都空时 undefined
 */
function mergeAddedKeys(previous?: string[], next?: string[]): string[] | undefined {
  if (!next?.length) {
    return previous
  }
  const merged = [...(previous || [])]
  const seen = new Set(merged)
  for (const key of next) {
    const value = (key || '').trim()
    if (value && !seen.has(value)) {
      seen.add(value)
      merged.push(value)
    }
  }
  return merged.length ? merged : undefined
}

/**
 * 第一轮规划条的冻结快照：首帧锁定开场名单，确认补人那一帧锁定成员步骤状态。
 *
 * <p>只认通用事实：成员表里出现了开场名单以外的人，就是补人已确认（提议阶段成员表不动，
 * 补上的人只挂在路线里）。状态一旦锁住就返回同一份，后续补人 / 重排 / 继续执行都改不动。
 *
 * @param current 上一版计划（首帧为空）
 * @param next    新到的计划帧
 * @return 冻结快照；还没有任何成员名单时为空
 */
function openingBarOf(
  current: TrialPlanView | undefined,
  next: TrialPlanView
): TrialPlanView['openingBar'] {
  const locked = current?.openingBar
  // 已冻住：第一轮规划条停在确认补人那一刻，不再跟着执行改
  if (locked?.stepStates) {
    return locked
  }
  const openingMembers = locked?.members?.length
    ? locked.members
    : (current?.members?.length ? current.members : next.members)
  if (!openingMembers?.length) {
    return locked
  }
  // 是否已经确认补人：最新成员表里有没有开场名单以外的人
  const openingKeys = new Set(openingMembers
    .map((member) => (member.key || '').trim().toLowerCase())
    .filter(Boolean))
  const members = next.members?.length ? next.members : current?.members
  const grown = (members || []).some((member) => {
    const key = (member.key || '').trim().toLowerCase()
    return !!key && !openingKeys.has(key)
  })
  if (!grown) {
    return { members: openingMembers }
  }
  /*
   * 确认补人：把这一刻各成员已到达的步骤状态与开场名单一起冻结。
   * 检查没通过就触发补人时，它此刻仍是 RUNNING，冻结后就不会被后面的复检改成已完成。
   */
  return {
    members: openingMembers,
    stepStates: { ...(current?.stepStates || next.stepStates || {}) }
  }
}

/**
 * 把计划状态推进写到同一张计划卡上：同一 planId 只保留一份，避免时间线堆出多张矛盾的计划。
 * 状态更新事件不带 steps，此时沿用已有步骤。</br>
 *
 * @param turn 本轮的助手卡片
 * @param next 新到的计划视图
 */
export function upsertPlan(turn: ChatTurn, next: TrialPlanView) {
  const existing = turn.blocks.find((block) => block.kind === 'plan' && block.plan?.planId === next.planId)
  if (existing && existing.plan) {
    const sameVersion = next.version === undefined || next.version === existing.plan.version
    existing.plan = {
      planId: next.planId,
      state: next.state,
      summary: next.summary,
      // 状态事件刻意不带 steps；只有首次计划才写步骤
      steps: next.steps.length ? next.steps : existing.plan.steps,
      // 计划卡是状态快照：新帧缺字段时沿用上一版，避免光标 / 成员被空值冲掉
      version: next.version ?? existing.plan.version,
      // 依赖图在同一版本内不应从有变空：续跑重放帧缺 dependsOn 时保住上一版，
      // 否则计划卡与中栏会一起塌成单列，后续机械交接按上一条消息串到另一路
      members: next.members?.length
        ? mergePlanMemberDeps(next.members, existing.plan.members, sameVersion)
        : existing.plan.members,
      gates: next.gates?.length ? next.gates : existing.plan.gates,
      join: next.join ?? existing.plan.join,
      // 状态推进事件可能不带这些派生字段，原位更新时不能把它们冲掉；
      // 尤其是 stepStates，否则并行时另一路的「执行中」会被下一次 PLAN 帧擦掉。
      dependencyDispatch: next.dependencyDispatch ?? existing.plan.dependencyDispatch,
      stepStates: next.stepStates ?? existing.plan.stepStates,
      // 重排路线只由补人帧写入；后续光标 / 状态帧没带就沿用，不能把第二行冲掉。
      replannedRoute: next.replannedRoute?.length ? next.replannedRoute : existing.plan.replannedRoute,
      // 补人键跨多次补人累加：同一 planId 的第二次补人只带新键，第一轮规划条仍要挡住全部补上的人。
      addedKeys: mergeAddedKeys(existing.plan.addedKeys, next.addedKeys),
      // 第一轮规划条的冻结快照：首帧锁名单，确认补人那一帧锁状态，之后不再改写
      openingBar: openingBarOf(existing.plan, next),
      cursor: next.cursor ?? existing.plan.cursor
    }
    existing.text = existing.plan.summary || planText(existing.plan)
  } else {
    const plan: TrialPlanView = {
      planId: next.planId,
      state: next.state,
      summary: next.summary,
      steps: next.steps,
      version: next.version,
      members: next.members,
      gates: next.gates,
      join: next.join,
      dependencyDispatch: next.dependencyDispatch,
      stepStates: next.stepStates,
      replannedRoute: next.replannedRoute,
      addedKeys: next.addedKeys,
      // 首帧即开场计划：名单就此锁定，之后补人不会把人画进第一轮规划条
      openingBar: openingBarOf(undefined, next),
      cursor: next.cursor
    }
    turn.blocks.push({ id: nextBlockId(turn), kind: 'plan', text: plan.summary || planText(plan), plan })
  }
  turn.planId = next.planId
  // 待批准是唯一需要人工介入的状态；其它状态按钮都应消失
  turn.planPending = next.state === 'PENDING'
}

/**
 * 单步进度：同一 seq 原位更新状态与结果，不追加新块。
 *
 * @param turn 本轮的助手卡片
 * @param next 新到的单步视图
 */
export function upsertStep(turn: ChatTurn, next: TrialStepView) {
  // 单步状态同时回写到计划卡的 member 状态表：并行时没有唯一「当前步」，
  // 计划卡和中栏都要能按成员读出自己在跑还是已完成。
  rememberStepState(turn, next)
  const existing = turn.blocks.find((block) => block.kind === 'step' && block.step?.seq === next.seq)
  if (existing) {
    existing.step = next
    existing.text = next.line || stepText(next)
    return
  }
  turn.blocks.push({ id: nextBlockId(turn), kind: 'step', text: next.line || stepText(next), step: next })
}

/**
 * 把 STEP 状态写进对应计划卡的派生状态表。
 *
 * <p>只改内存视图，不改后端事件；刷新回放时同一串 STEP 事件会重新合并出同样的状态。
 * planId / memberKey 缺失（旧事件或单 Agent 计划）时直接跳过，不影响原有单步卡。
 *
 * @param turn 本轮的助手卡片
 * @param step 新到的单步视图
 */
function rememberStepState(turn: ChatTurn, step: TrialStepView) {
  if (!step.planId || !step.memberKey) {
    return
  }
  const block = turn.blocks.find((item) => item.kind === 'plan' && item.plan?.planId === step.planId)
  if (!block?.plan) {
    return
  }
  const states = { ...(block.plan.stepStates || {}), [step.memberKey]: step.state }
  block.plan = { ...block.plan, stepStates: states }
}
