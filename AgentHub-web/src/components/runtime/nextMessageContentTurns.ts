/**
 * 方案停等「下一条再给内容」：把补上的用户消息折回原来的方案轮。所属域：runtime（前端）。
 *
 * <p>落库后回放会按 USER 事件切开助手轮。切开后的续跑轮没有原来的方案身份，
 * 头上只剩「方案」。这里按结构把「回执收尾的方案轮 + 紧随其后的用户消息 + 续跑轮」
 * 折回一轮，补上的内容挂在第一句回执后面。不看某一句固定文字，也不按会话存储序号改显示。
 *
 * <p>普通新提问不会折：上一轮若已经在回执之后继续跑过，就不会停在回执上。
 */
import type { ChatTurn } from '@/types/runtime'

/**
 * 回放 / 收尾对齐前，把补上的内容折回原来的方案轮。
 *
 * @param turns {@code turnsFromEvents} 的结果
 * @return 折回后的时间线；没有这种续跑时原样返回
 */
export function foldNextMessageContentTurns(turns: ChatTurn[]): ChatTurn[] {
  if (!Array.isArray(turns) || turns.length < 3) {
    return turns
  }
  const list = turns.map((turn) => turn)
  let index = 0
  while (index < list.length) {
    if (canFoldAt(list, index)) {
      list[index] = mergeBroughtContent(list[index], list[index + 1], list[index + 2])
      list.splice(index + 1, 2)
      continue
    }
    index += 1
  }
  return list
}

/**
 * 直播里用户补上内容：挂到原来的方案轮，不另起用户轮 / 助手轮。
 *
 * <p>第一句回执原文不动，只收掉「仍在等下一条」。
 *
 * @param turn        原来的方案助手轮
 * @param text        用户补上的原文
 * @param images      附图，可空
 * @param attachments 附件，可空
 */
export function attachBroughtContent(
  turn: ChatTurn,
  text: string,
  images?: string[],
  attachments?: ChatTurn['attachments']
) {
  const receipt = awaitingReceiptOf(turn)
  const next = Array.isArray(turn.followUpUsers) ? [...turn.followUpUsers] : []
  next.push({
    key: `fu-${Date.now()}`,
    text: (text || '').trim(),
    images: images?.length ? [...images] : undefined,
    attachments: attachments?.length ? [...attachments] : undefined,
    ...(receipt?.eventId != null ? { afterChoiceEventId: receipt.eventId } : {})
  })
  turn.followUpUsers = next
  if (receipt) {
    receipt.waiting = false
  }
  turn.revision = (turn.revision ?? 0) + 1
}

/**
 * 这一折是否成立：助手轮停在已回执的询问上，后面紧跟用户消息和续跑助手轮。
 *
 * @param turns 时间线
 * @param index 候选助手轮下标
 * @return true 表示可以折回
 */
function canFoldAt(turns: ChatTurn[], index: number): boolean {
  const host = turns[index]
  const user = turns[index + 1]
  const continuation = turns[index + 2]
  return !!host && host.role === 'assistant'
    && assistantEndsAtReceipt(host)
    && !!user && user.role === 'user'
    && !!continuation && continuation.role === 'assistant'
}

/**
 * 助手轮是否停在一张已写下回执的询问卡上，后面还没有续跑过程。
 *
 * @param turn 助手轮
 * @return true 表示这一轮在等 / 刚等到补上的内容
 */
function assistantEndsAtReceipt(turn: ChatTurn): boolean {
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  let lastChoice = -1
  for (let i = 0; i < blocks.length; i += 1) {
    if (blocks[i]?.kind === 'choice' && !!(blocks[i].choice?.reply || '').trim()) {
      lastChoice = i
    }
  }
  if (lastChoice < 0) {
    return false
  }
  for (let i = lastChoice + 1; i < blocks.length; i += 1) {
    const block = blocks[i]
    if (!block) {
      continue
    }
    // 回执之后若已有身份、交接、正文或下一张询问，说明这一轮已经续跑过，后面的用户句是新提问
    if (block.kind === 'choice' || block.kind === 'assistant' || block.kind === 'route'
      || block.kind === 'plan' || block.kind === 'reasoning' || block.kind === 'tool'
      || block.kind === 'file' || block.kind === 'error') {
      return false
    }
  }
  return true
}

/**
 * 把补上的用户消息和续跑块并回原来的方案轮。
 *
 * @param host          原来的方案轮
 * @param user          补上的用户消息
 * @param continuation  续跑助手轮
 * @return 合并后的方案轮
 */
function mergeBroughtContent(host: ChatTurn, user: ChatTurn, continuation: ChatTurn): ChatTurn {
  const receipt = lastReceiptOf(host)
  const followUpUsers = Array.isArray(host.followUpUsers) ? [...host.followUpUsers] : []
  followUpUsers.push({
    key: user.key,
    text: user.text || '',
    images: user.images,
    attachments: user.attachments,
    ...(receipt?.eventId != null ? { afterChoiceEventId: receipt.eventId } : {})
  })
  const hostBlocks = (host.blocks || []).map((block) => {
    if (block?.kind !== 'choice' || !block.choice || block.choice !== receipt) {
      return block
    }
    // 内容已经补上：第一句回执原文不动，只收掉「仍在等下一条」
    return { ...block, choice: { ...block.choice, waiting: false } }
  })
  return {
    ...host,
    blocks: [...hostBlocks, ...withoutDuplicateReceipt(receipt, continuation.blocks || [])],
    followUpUsers,
    status: continuation.status,
    phase: continuation.phase,
    startTime: host.startTime || continuation.startTime,
    revision: (host.revision ?? 0) + 1
  }
}

/**
 * 续跑轮开头那条「收掉等待」的同文案回执，并回原卡即可，不能再画一张。
 *
 * @param receipt 原来的第一句回执
 * @param blocks  续跑轮的块
 * @return 去掉重复回执后的块
 */
function withoutDuplicateReceipt(
  receipt: { reply?: string; question?: string; eventId?: number } | undefined,
  blocks: ChatTurn['blocks']
): ChatTurn['blocks'] {
  if (!receipt || !Array.isArray(blocks) || !blocks.length) {
    return blocks
  }
  const reply = (receipt.reply || '').trim()
  const question = (receipt.question || '').trim()
  return blocks.filter((block) => {
    if (block?.kind !== 'choice' || !(block.choice?.reply || '').trim()) {
      return true
    }
    const sameId = receipt.eventId != null && block.choice?.eventId === receipt.eventId
    const sameText = (block.choice?.reply || '').trim() === reply
      && (!(block.choice?.question || '').trim() || (block.choice?.question || '').trim() === question)
    return !(sameId || sameText)
  })
}

/**
 * 仍在等补内容的那张回执卡。
 *
 * @param turn 助手轮
 * @return 回执视图；没有时 undefined
 */
function awaitingReceiptOf(turn: ChatTurn) {
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  for (let i = blocks.length - 1; i >= 0; i -= 1) {
    const choice = blocks[i]?.kind === 'choice' ? blocks[i].choice : undefined
    if (choice && !!(choice.reply || '').trim() && choice.waiting === true) {
      return choice
    }
  }
  return lastReceiptOf(turn)
}

/**
 * 这一轮最后一张已回执的询问卡。
 *
 * @param turn 助手轮
 * @return 回执视图；没有时 undefined
 */
function lastReceiptOf(turn: ChatTurn) {
  const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
  for (let i = blocks.length - 1; i >= 0; i -= 1) {
    const choice = blocks[i]?.kind === 'choice' ? blocks[i].choice : undefined
    if (choice && !!(choice.reply || '').trim()) {
      return choice
    }
  }
  return undefined
}
