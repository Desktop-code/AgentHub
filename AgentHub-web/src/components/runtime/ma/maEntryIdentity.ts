/**
 * 入口身份与分发目标的纯解析。所属域：runtime（前端投影，无 UI）。
 *
 * <p>职责：只回答两件事——这一轮是不是从入口网关发出、入口把话交给了哪个方案。
 * 不生成卡片、不读页面展示配置，也不参与方案投影。
 *
 * <p>为什么单独一层：入口段与方案段现在是两个独立渲染单元，两边都需要这套身份口径；
 * 收在一处后，入口投影与方案投影不会各判各的，避免再次把入口降成方案头上的角标。
 */
import type { AssistantBlock, ChatTurn, TrialPlanView } from '@/types/runtime'
import { parseRouteParticipant } from '../workbench/workbenchRouteText.ts'

/** 计划 id 的所属方案主键：{@code ma-<maDefId>-<depth>-...} */
const PLAN_ID_OWNER = /^ma-(\d+)-/

/** 虚拟根入口身份：{@code gw-ma-<maDefId>} */
const ENTRY_OWNER = /^gw-ma-(\d+)$/

/**
 * 本轮是否带入口网关身份。
 *
 * <p>只认 {@code gw-ma-<数字>}：续作轮、指定方案直进、MA 调试页都没有这一层。
 *
 * @param turn 本轮助手消息
 * @return true 表示轮上确有入口身份
 */
export function isGatewayEntry(turn?: ChatTurn): boolean {
  return !!turn && ENTRY_OWNER.test((turn.entryParticipantId || '').trim())
}

/**
 * 入口身份是不是「本轮方案自己」。
 *
 * <p>虚拟根试跑（直接运行某个业务方案）里方案自己就是运行入口：时间线只有一条
 * {@code kind=gateway} 的 {@code gw-ma-<maDefId>} 身份帧，方案外壳块永远不会出现，
 * 入口帧上的名字就是方案名。主页对话挂的是智能网关：入口 id 指向入口方案，
 * 与计划所属方案主键不同，此时不能拿入口名当方案名，也不该补入口段。
 *
 * @param turn       本轮助手消息
 * @param plan       本轮计划；计划帧还没到时可空
 * @param schemeName 本轮方案名（调用方从方案身份块解析）；用于计划未到时的同名判定
 * @return true 表示入口名可以作为本轮方案名，且入口段应让位给方案段
 */
export function entryIsOwnScheme(
  turn: ChatTurn,
  plan?: TrialPlanView,
  schemeName?: string
): boolean {
  const planHit = PLAN_ID_OWNER.exec(((plan && plan.planId) || '').trim())
  const entryHit = ENTRY_OWNER.exec((turn.entryParticipantId || '').trim())
  if (planHit && entryHit) {
    return planHit[1] === entryHit[1]
  }
  /*
   * 计划帧还没到：没有 planId 可与入口主键比对。此时只有一条可靠口径——
   * 入口帧上的名字就是本方案名（MA 调试 / 虚拟根试跑）。主页对话的入口名是
   * 「智能网关」，与方案头不同名，仍应按入口段单独成卡。
   */
  const entryTitle = (turn.entryParticipantName || '').trim()
  const mainTitle = (schemeName || '').trim()
  return !!entryTitle && !!mainTitle && entryTitle === mainTitle
}

/**
 * 这一轮是不是「方案本轮计划」（方案身份已到，或计划带方案执行坐标）。
 *
 * <p>用途只有一个：分发行可能早于方案身份帧到达，此时要不要拿这行当入口分发句，
 * 得先确认本轮确实是方案轮。单 Agent / 工作流没有方案坐标，也就不会多出入口卡。
 *
 * @param turn 本轮助手消息
 * @param plan 本轮计划；可空
 * @return true 表示这一轮按方案轮处理
 */
function isSchemeRound(turn: ChatTurn, plan?: TrialPlanView): boolean {
  if (plan && plan.cursor) {
    return true
  }
  return (turn.blocks || []).some((block) => {
    const kind = (block.participantKind || '').trim()
    return kind === 'scheme' || kind === 'scheme-main'
  })
}

/**
 * 一条路由块能不能当「入口分发/判定句」。
 *
 * <p>三条限制缺一不可，否则会把成员派工当成交给方案：
 * 1) 正文必须是「路由到 X」这一种写法（固定并行 / 路由后串行是派给名单成员的）；
 * 2) 身份必须是入口自己（{@code gateway}）或还没有身份，深度不超过 1；
 * 3) 目标名不能是计划名单里的成员——那一位是被方案派工的，不是入口交给谁。
 *
 * @param block 助手块
 * @param memberTitles 本轮计划名单里的成员标题
 * @return 分发目标名；不合格时为空串
 */
function entryDispatchLineTarget(block: AssistantBlock, memberTitles: Set<string>): string {
  if (block.kind !== 'route') {
    return ''
  }
  if (((block.participantDepth ?? 0) > 1)) {
    return ''
  }
  const kind = (block.participantKind || '').trim()
  if (kind && kind !== 'gateway') {
    return ''
  }
  const text = (block.text || '').trim()
  // 只认入口交给谁的那一句；派工模板（固定并行 / 路由后串行）一律不算
  if (!text.startsWith('路由到 ')) {
    return ''
  }
  const name = (parseRouteParticipant(text)?.name || '').trim()
  if (!name || memberTitles.has(name)) {
    return ''
  }
  return name
}

/**
 * 入口第一条分发的目标方案名。
 *
 * <p>口径按「能早出就早出」：
 * 1) 方案身份块（{@code participantKind === 'scheme'}）名字就在块上，到了立刻用；
 * 2) 还没到身份帧时，取第一条 depth≤1 的入口分发行（如「路由到 游戏研发团队」），
 *    只要本轮能确认是方案轮就立即出入口卡——不再等计划名单、方案头或成员。
 *
 * <p>为什么不再只认 scheme 身份块：身份帧常和计划、成员、方案头同一批到达，
 * 只认它会把入口卡压到那一批齐了才第一次绘制，看起来就是「顿一下整块出来」。
 *
 * <p>分发句还没到时返回空串，调用方据此不画空入口卡；单 Agent / 工作流没有方案坐标，
 * 即使有「路由到 X」也不会多出入口卡。
 *
 * @param turn 本轮助手消息
 * @param plan 本轮计划；可空，用于识别方案轮与名单成员
 * @return 目标方案展示名；不是从入口交给方案时为空串
 */
export function entryDispatchTargetOf(turn?: ChatTurn, plan?: TrialPlanView): string {
  if (!turn) {
    return ''
  }
  const memberTitles = new Set(
    ((plan && plan.members) || [])
      .map((member) => (member?.title || '').trim())
      .filter((title) => !!title)
  )
  /** 入口分发行先到时的候选：要等确认是方案轮才采用 */
  let dispatch = ''
  for (const block of turn.blocks || []) {
    if ((block.participantKind || '') === 'scheme') {
      // 正常帧都带 participantName；老数据只有路由正文时按同一套解析兜底
      const name = (block.participantName || '').trim()
        || (parseRouteParticipant(block.text || '')?.name || '').trim()
      if (name) {
        return name
      }
      continue
    }
    if (!dispatch) {
      dispatch = entryDispatchLineTarget(block, memberTitles)
    }
  }
  return dispatch && isSchemeRound(turn, plan) ? dispatch : ''
}
