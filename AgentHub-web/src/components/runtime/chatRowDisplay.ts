/**
 * 对话行展示结果的按行缓存。所属域：runtime（前端展示，无 UI）。
 *
 * <p>职责：把一行助手消息要画的头像、路由链、泳道和参与者卡收成一份结果，
 * 按 {@code turn.key} + 内容签名记住。模板只读这份结果，不再对同一行反复调用投影。
 *
 * <p>为什么按行而不是整表：流式增量通常只改正在输出的那一轮。
 * 已结束且签名未变的行直接复用上一份展示结果，切回会话或新 delta 到达时
 * 不必把历史行的头像 / 路由 / 泳道 / 参与者再投影一遍。
 *
 * <p>约束：不改投影规则、不改抽取结构；签名漏字段会让页面停在旧结果，
 * 因此签名必须覆盖参与者身份、路由块、候选，以及会原位改写展示的计划 / 选项 / 工具状态。
 * 只在浏览器主线程使用；切会话时由调用方 {@link ChatRowDisplayCache#clear()}。
 */
import type { ChatTurn } from '@/types/runtime'
import type { ProcessLane } from './trialMessages.ts'
import type { AssistantLookView } from './workbench/chat/actorIdentity.ts'
import type { ParticipantCard } from './workbench/workbenchParticipantFeed.ts'
import { turnFeedSignature } from './workbench/workbenchFeedCache.ts'

/** 一轮可展示的路由链：入口 + 方案 + 专家，名字全部来自已有投影，不另算判定 */
export interface WorkbenchRouteChain {
  /** 有入口卡时写「入口」，续作轮没有入口时写「交给」 */
  label: '入口' | '交给'
  /** 依次是入口、方案（可能多层）、真正执行的专家；数据不足时为空 */
  names: string[]
}

/**
 * 一行助手消息的展示结果。
 *
 * <p>模板只读这些字段：头像、名称、路由链、泳道、参与者卡，以及由它们派生的让位判断。
 * 用户行没有这份结果。
 */
export interface ChatRowDisplay {
  /** 行首 AI 头像形象 */
  look: AssistantLookView
  /** 行首头像内联样式 */
  avatarStyle: { background: string; color: string }
  /** 工作台名称行 / 头像 title */
  displayName: string
  /** 工作台常驻路由行 */
  routeChain: WorkbenchRouteChain
  /** 本轮思考泳道（工作台严格口径 / 调试皮肤口径与改前同一函数） */
  lanes: ProcessLane[]
  /** 工作台参与者消息流；非工作台为空数组 */
  feed: ParticipantCard[]
  /** 行首大头像是否让位给消息流（含「等入口报身份」那一拍） */
  hasFeed: boolean
  /** 消息流里是否已有专家 / 方案 / 结论块，逐块正文让位 */
  hasActor: boolean
  /** 调试皮肤是否已有思考泳道 */
  hasProcess: boolean
}

/** 一行展示缓存条目：签名一致就复用上一份结果 */
interface DisplayMemoEntry {
  signature: string
  display: ChatRowDisplay
}

/**
 * 一行展示结果的签名。
 *
 * <p>以前缀复用消息流签名（身份 / begin / closed / 工作流 / 路由块长度），
 * 再补上会原位改写展示、但块数和正文长度可能不变的字段：
 * 参与者展示名、工具状态、结论、计划进度、步骤状态、成员选项。
 * 候选、入口名、选定线路、当前 Agent、皮肤由调用方拼进 {@code candidates} 前缀。
 *
 * @param turn       本轮助手消息
 * @param entry      入口展示名
 * @param candidates 候选与头像解析相关前缀
 * @return 一行的签名串
 */
export function chatRowDisplaySignature(turn: ChatTurn, entry: string, candidates: string): string {
  let signature = turnFeedSignature(turn, entry, candidates)
    + `|ppd:${turn.planPending === true ? 1 : 0}|pid:${turn.planId || ''}`
    + `|epn:${turn.entryParticipantName || ''}`
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  for (const block of blocks) {
    /*
     * 展示名、工具状态、结论都可以在正文长度不变时原位改写。
     * 漏进签名会让已缓存的头像 / 泳道 / 参与者卡停在旧值。
     */
    signature += `|n:${block.participantName || ''}:ts:${block.toolState || ''}`
      + `:c:${(block.conclusion || '').length}`
    if (block.plan) {
      const cursor = block.plan.cursor
      const states = block.plan.stepStates || {}
      const stateKeys = Object.keys(states).sort()
      signature += `|plan:${block.plan.planId || ''}:${block.plan.state || ''}`
        + `:${block.plan.version ?? ''}:${(block.plan.members || []).map((member) => member.key).join(',')}`
        + `:${cursor ? `${cursor.stepIndex}:${cursor.currentKey}:${cursor.round}:${cursor.state}` : ''}`
        + `:${stateKeys.map((key) => `${key}=${states[key]}`).join(',')}`
        + `:${(block.plan.addedKeys || []).join(',')}`
        + `:${(block.plan.replannedRoute || []).map((member) => member.key).join(',')}`
    }
    if (block.step) {
      signature += `|step:${block.step.seq}:${block.step.state}:${(block.step.text || '').length}`
        + `:${block.step.memberKey || ''}:${block.step.round ?? ''}`
    }
    if (block.choice) {
      signature += `|ch:${block.choice.waiting === true ? 1 : 0}`
        + `:${(block.choice.options || []).map((option) => option.id).join(',')}`
        + `:${(block.choice.reply || '').length}:${block.choice.eventId ?? ''}`
    }
  }
  return signature
}

/**
 * 按行缓存展示结果：签名一致就复用，否则重算这一行。
 *
 * <p>已结算行的签名由消息流闸记住，流式增量不会逼它们重扫块；
 * 本缓存再按同一签名命中，历史行就不会跟着当前行重投影。
 */
export class ChatRowDisplayCache {
  /** 每行展示结果：同一签名只投影一次 */
  private readonly memo = new Map<string, DisplayMemoEntry>()

  /**
   * 取某一行的展示结果：签名一致就复用，否则重算。
   *
   * @param turnKey   行稳定键
   * @param signature 本行签名
   * @param build     真正的投影；只在未命中时调用
   * @return 该行展示结果
   */
  project(turnKey: string, signature: string, build: () => ChatRowDisplay): ChatRowDisplay {
    const cached = this.memo.get(turnKey)
    if (cached && cached.signature === signature) {
      return cached.display
    }
    const display = build()
    this.memo.set(turnKey, { signature, display })
    return display
  }

  /**
   * 丢掉已经不在当前时间线里的行，避免切会话后旧 key 一直占着缓存。
   *
   * @param liveKeys 当前仍在渲染的行 key
   */
  retain(liveKeys: Set<string>) {
    for (const key of this.memo.keys()) {
      if (!liveKeys.has(key)) {
        this.memo.delete(key)
      }
    }
  }

  /**
   * 清空全部缓存。切会话 / 换消息数组时必须调用：上一份时间线的展示结果不再有效。
   */
  clear() {
    this.memo.clear()
  }
}
