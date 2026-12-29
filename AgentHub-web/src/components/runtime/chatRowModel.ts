/**
 * 对话行的分派投影。所属域：runtime（前端投影，无 UI）。
 *
 * <p>职责：把一轮 {@link ChatTurn} 拆成可直接渲染的段——
 * 用户气泡 / 入口分发段 / 方案本轮计划对话 / 单 Agent P&E（计划卡 + 步骤）/ 原有多路由段。
 * 对话页（{@code ChatPanel}）只按各段是否存在依次画，不再在模板里做「四选一」。
 *
 * <p>为什么按段组合：入口与方案是两层数据，却曾被压进一个助手分支。方案投影一接管，
 * 入口就只能降成方案头上的角标。拆开后入口段在方案身份到达前就能出，方案段晚到
 * 时在原位往下补，两条互不遮蔽；单 Agent 与工作流仍只走自己那一段。
 *
 * <p>约束：不请求接口、不改轮次、不落库；每段独立降级，任何一段投影抛错都只退回
 * 该助手轮的原有渲染，绝不整列替换，更不会把已经成行的用户气泡一起换掉。
 */
import type { ChatTurn, TrialPlanView } from '@/types/runtime'
import type { TurnSections } from './trialMessages.ts'
import { isPlanFlow, turnSections } from './trialMessages.ts'
import type { MaRoundConversation } from './ma/maRoundConversation.ts'
import { buildMaRoundConversation } from './ma/maRoundConversation.ts'
import type { MaEntrySegment } from './ma/maEntrySegment.ts'
import { buildMaEntrySegment } from './ma/maEntrySegment.ts'
import { foldNextMessageContentTurns } from './nextMessageContentTurns.ts'
import type { ChatRowDisplay } from './chatRowDisplay.ts'

/** 一行对话的渲染依据：各段独立存在，模板按顺序组合 */
export interface ChatRow {
  /** 原始轮次；用户行的 text / 附件由壳层自己取 */
  turn: ChatTurn
  /** 计划执行模式的分段视图；非计划流为空 */
  flow?: TurnSections
  /** 方案本轮计划的对话投影；单 Agent / 工作流为空 */
  schemeRound?: MaRoundConversation
  /** 从智能网关发出时的独立入口分发段；方案自入口 / 续作轮 / 直进方案为空 */
  entrySegment?: MaEntrySegment
  /**
   * 本行展示结果（头像 / 路由链 / 泳道 / 参与者）。
   * 由对话页按签名缓存后挂上；{@link buildChatRows} 本身不投影这些字段。
   */
  display?: ChatRowDisplay
}

/**
 * 把时间线切成可直接渲染的行。
 *
 * <p>用户轮永远有行：直播与回放同一份数组，不允许任何条件把用户这句话藏掉。
 * 助手轮的各段独立判定：入口段只看网关身份与分发行，方案段只看方案准入，
 * 单 Agent P&E 仍由 {@link isPlanFlow} 决定，其余继续走原有多路由渲染。
 *
 * @param turns 时间线（用户轮 + 助手轮，按发生顺序）
 * @return 与输入同序的渲染行
 */
export function buildChatRows(turns: ChatTurn[]): ChatRow[] {
  const rows: ChatRow[] = []
  for (const turn of foldNextMessageContentTurns(turns)) {
    if (turn.role !== 'assistant') {
      rows.push({ turn })
      continue
    }
    /*
     * 分段独立降级：某一段投影抛错只丢这一段，同一行的其它段和前面的用户行都保留。
     * 日志不带正文与密钥；绝不因为一段异常就把整列替换成一行提示。
     */
    let flow: TurnSections | undefined
    try {
      flow = isPlanFlow(turn) ? turnSections(turn.blocks) : undefined
    } catch (error) {
      console.warn('[对话行] 计划分段失败，本段退回逐块渲染', error)
    }
    let schemeRound: MaRoundConversation | undefined
    try {
      schemeRound = buildMaRoundConversation({ turn, plan: flow?.plan })
    } catch (error) {
      console.warn('[对话行] 方案投影失败，本段退回原有渲染', error)
    }
    let entrySegment: MaEntrySegment | undefined
    try {
      entrySegment = buildMaEntrySegment({ turn, plan: flow?.plan })
    } catch (error) {
      console.warn('[对话行] 入口投影失败，本段不渲染入口卡', error)
    }
    rows.push({ turn, flow, schemeRound, entrySegment })
  }
  return rows
}

/**
 * 最后一轮助手消息里的「本轮计划方案」计划卡。
 *
 * <p>工作台右上角执行明细浮层据此收成一张计划卡：只认最后一轮助手消息，
 * 且必须有成员名单（`plan.members`）。单 Agent P&E 计划、工作流、没有名单的
 * 轮次都返回 undefined，浮层保持原来的紧凑卡 / 完整泳道，不误删执行明细。
 *
 * <p>复用 {@link turnSections} 的同一份投影，不另算一套；投影异常时按「没有计划」
 * 降级，宁可保留原来的执行明细，也不把浮层打空。
 *
 * @param turns 当前会话时间线（用户轮 + 助手轮）
 * @return 本轮计划；没有名单 / 不是最后一轮 / 投影失败时 undefined
 */
export function lastRoundPlanOf(turns: ChatTurn[]): TrialPlanView | undefined {
  for (let i = turns.length - 1; i >= 0; i -= 1) {
    const turn = turns[i]
    if (turn.role !== 'assistant') {
      continue
    }
    try {
      const plan = isPlanFlow(turn) ? turnSections(turn.blocks).plan : undefined
      return plan && (plan.members || []).length > 0 ? plan : undefined
    } catch (error) {
      console.warn('[对话行] 本轮计划投影失败，执行明细保持原样', error)
      return undefined
    }
  }
  return undefined
}
