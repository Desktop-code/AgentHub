/**
 * 入口分发段的纯投影。所属域：runtime（前端投影，无 UI）。
 *
 * <p>职责：把「从智能网关发出、且入口把话交给某个方案」这一小段单独投影成一张入口卡，
 * 基础正文只有一句「交给{方案名}」。入口判定的真实思考与派工前的失败不在这里新造，
 * 由 {@link withEntryGateInsights} 从消息流同一张入口卡并回；旧路由卡、用户气泡仍不在这里产出
 * （用户气泡由 `UserTurnRow` 无条件成行）。
 *
 * <p>关键约束：
 * - 输入只取入口身份、第一条 scheme 分发行与本轮计划；不读页面配置名；
 * - 分发句还没到时返回 undefined，不先画一张空卡；方案身份晚到也不影响入口卡先出；
 * - 方案自入口（{@code gw-ma-9} 对 {@code ma-9-…}）、续作轮、MA 调试页 / 指定方案直进
 *   没有这一段，不能硬补。
 */
import type { ChatTurn, TrialPlanView } from '@/types/runtime'
import type { ParticipantCard } from '@/components/runtime/workbench/workbenchParticipantFeed'
import type { ExpertLookView } from '@/components/runtime/workbench/workbenchThinkTimeline'
import { resolveFallbackRobotAvatar } from '../../../constants/agentLooks.ts'
import {
  entryDispatchTargetOf,
  entryIsOwnScheme,
  isGatewayEntry
} from './maEntryIdentity.ts'

/** 一段独立的入口分发投影：对话页按段组合时挂在助手行上 */
export interface MaEntrySegment {
  /** 稳定 key：同一轮刷新后不重建 DOM */
  key: string
  /** 入口展示名（身份帧上的名字，缺省「智能网关」） */
  title: string
  /** 入口把话交给的方案名，入口卡正文就写它 */
  target: string
  /** 可直接交给参与者卡的网关卡：基础正文只有一句分发；思考 / 失败由消息流并回 */
  card: ParticipantCard
}

/** 构造入口段的入参 */
export interface MaEntrySegmentInput {
  /** 本轮助手消息；没有时不做投影 */
  turn?: ChatTurn
  /** 本轮计划；可空。入口段不依赖计划是否到达，只用于识别方案自入口 */
  plan?: TrialPlanView
}

/**
 * 未配置形象时的固定机器人兜底，与方案 / 成员卡共用同一套。
 *
 * @param name 参与者展示名
 * @return 可直接交给参与者卡的头像视图
 */
function fallbackLook(name: string): ExpertLookView {
  const view = resolveFallbackRobotAvatar(name)
  return {
    initial: view.initial,
    iconSrc: view.imgSrc || undefined,
    art: view.art,
    color: view.background,
    initialColor: view.initialColor,
    custom: view.isCustom
  }
}

/**
 * 构建入口分发段。
 *
 * <p>只有同时满足「有 {@code gw-*} 入口身份」「不是方案自入口」「入口分发行已到」
 * 才返回入口段。任一条件不满足就返回 undefined，由调用方继续按方案段 / 单 Agent / 工作流段渲染。
 *
 * @param input 本轮助手消息与本轮计划
 * @return 入口段；不该出现入口段时为 undefined
 */
export function buildMaEntrySegment(input: MaEntrySegmentInput): MaEntrySegment | undefined {
  const turn = input.turn
  if (!turn || turn.role !== 'assistant') {
    return undefined
  }
  // 续作轮沿用原运行的上下文，没有新的入口判定
  if (turn.continuation === true) {
    return undefined
  }
  if (!isGatewayEntry(turn)) {
    return undefined
  }
  // 分发句还没到：先不出卡，等第一条入口分发行；用户气泡不受这里影响。
  // 方案身份帧晚于分发行时也照出：拿到目标就够，不等计划名单 / 方案头 / 成员
  const target = entryDispatchTargetOf(turn, input.plan)
  if (!target) {
    return undefined
  }
  // 方案自己就是入口（MA 调试 / 指定方案直进）：入口段让位给方案段
  if (entryIsOwnScheme(turn, input.plan, target)) {
    return undefined
  }
  const title = (turn.entryParticipantName || '').trim() || '智能网关'
  return {
    key: `ma-entry:${turn.key}`,
    title,
    target,
    card: {
      key: `ma-entry-card:${turn.key}`,
      kind: 'gateway',
      title,
      // 入口卡只写这一句分发；入口判定思考由 withEntryGateInsights 从消息流同一张卡并回
      lines: [`交给${target}`],
      steps: [],
      answer: '',
      errors: [],
      files: [],
      look: fallbackLook(title),
      pending: false,
      isFinal: true
    }
  }
}

/**
 * 把消息流投影里入口卡已有的思考 / 报错 / 预处理并回入口分发卡。
 *
 * <p>为什么需要：入口段一旦出现，旧的消息流入口卡就不再渲染；如果只保留一句
 * 「交给 X」，入口判定的真实思考与派工前的失败说明就会整段消失。这里只搬同一张
 * 入口卡上已经有的 {@code steps / errors / preprocess}，不新造展示口径，也不把
 * 入口正文从「交给 X」改成结论。
 *
 * @param card 入口分发卡（正文只有「交给 X」）
 * @param feed 本轮消息流投影；没有入口卡时原样返回
 * @return 并回思考与报错后的入口卡
 */
export function withEntryGateInsights(
  card: ParticipantCard,
  feed: readonly ParticipantCard[]
): ParticipantCard {
  const gate = (feed || []).find((item) => item.kind === 'gateway')
  if (!gate) {
    return card
  }
  // 报错去重合并：入口自己的失败与消息流里无主的 ERROR 都不能丢
  const errors = [...card.errors]
  for (const line of gate.errors || []) {
    if (!errors.includes(line)) {
      errors.push(line)
    }
  }
  return {
    ...card,
    // 思考沿用消息流的同一份步骤；入口没有思考时保持空数组，不补造
    steps: gate.steps && gate.steps.length ? gate.steps : card.steps,
    errors,
    preprocess: gate.preprocess || card.preprocess
  }
}
