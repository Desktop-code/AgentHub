/**
 * 对话区右侧「用户问题索引」的纯计算。所属域：runtime（前端）。
 *
 * <p>只从当前会话轮次里抽出用户问题，不碰助手回答、投影和跟滚。
 * 当前看到哪一条由滚动位置判定，组件只负责展示与点击转发。
 */
import type { ChatTurn } from '@/types/runtime'

/** 索引里的一条用户问题：轮次 key 用来定位，text 用来展示。 */
export interface UserQuestionItem {
  /** 对应用户轮次的 key，点击后滚到这一行 */
  key: string
  /** 展示文案；无正文时用附件或占位，避免空行 */
  text: string
}

/**
 * 从当前会话轮次抽出用户问题，保持发生顺序。
 *
 * <p>只收 {@code role === 'user'}。助手轮、等待回复里没有用户气泡的续作都不进索引。
 *
 * @param turns 当前会话时间线
 * @return 用户问题列表；没有用户轮次时为空数组
 */
export function userQuestionsOf(turns: readonly ChatTurn[]): UserQuestionItem[] {
  const items: UserQuestionItem[] = []
  for (const turn of turns) {
    if (turn.role !== 'user') {
      continue
    }
    const text = (turn.text || '').trim()
    if (text) {
      items.push({ key: turn.key, text })
      continue
    }
    // 只发了附件、没有打字：仍算一条用户问题，索引里给得出可点的一行
    const hasAttachment = !!(turn.attachments?.length || turn.images?.length)
    items.push({ key: turn.key, text: hasAttachment ? '附件' : '（无文字）' })
  }
  return items
}

/**
 * 当前视口对应哪一条用户问题。
 *
 * <p>取「顶边已经越过判定线」的最后一条：用户往下看时，高亮跟着最近经过的那一问走。
 * 判定线在滚动容器顶部下方一点，避免下一问刚露出就立刻切走。
 *
 * @param keys       问题 key，与 offsetTops 一一对应，按发生顺序
 * @param offsetTops 各问题相对滚动容器内容顶部的偏移
 * @param scrollTop  当前滚动位置
 * @param probe      判定线相对视口顶部的下探像素
 * @return 当前问题 key；没有问题时为空串
 */
export function activeQuestionKeyOf(
  keys: readonly string[],
  offsetTops: readonly number[],
  scrollTop: number,
  probe = 48
): string {
  if (!keys.length) {
    return ''
  }
  const line = scrollTop + probe
  let current = keys[0]
  for (let i = 0; i < keys.length; i++) {
    if ((offsetTops[i] ?? 0) <= line) {
      current = keys[i]
    }
  }
  return current
}
