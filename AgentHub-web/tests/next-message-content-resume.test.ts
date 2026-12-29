/**
 * 方案停等「下一条再给内容」：回执之后补上的内容仍挂在原来的方案轮上。
 * 所属域：runtime（前端）。不起服务、不打开页面。
 *
 * 覆盖：
 * 1) 回执已写下、仍 waiting 时，下一句仍算等待，不另起一轮；
 * 2) 续跑方案头仍是原来的方案名称；
 * 3) 补上的内容落在第一句回执后面；
 * 4) 第一句回执不被第二句覆盖；
 * 5) 按落库记录对齐后，补上的用户消息仍在；
 * 6) 点选留下回执后同样满足上面几条。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import {
  appendChoice,
  appendParticipantBegin,
  assistantTurn,
  parseChoiceEvent,
  turnAwaitingBroughtContent,
  turnStillWaitingChoice,
  turnsFromEvents
} from '../src/components/runtime/trialMessages.ts'
import { attachBroughtContent, foldNextMessageContentTurns } from '../src/components/runtime/nextMessageContentTurns.ts'
import { buildMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'
import { buildChatRows } from '../src/components/runtime/chatRowModel.ts'
import type { ChatTurn, TrialEvent, TrialPlanView } from '../src/types/runtime.ts'

const PLAN: TrialPlanView = {
  planId: 'ma-9-0-root-2',
  state: 'EXECUTING',
  steps: [],
  members: [
    { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
    { key: 'game_implement', title: '游戏实现', role: 'WORK' }
  ]
}

/**
 * 造一条已经写下「下一条」回执、仍在等待补内容的方案轮。
 *
 * @param receipt 第一句回执原文
 * @return 助手轮
 */
function awaitingTurn(receipt: string): ChatTurn {
  const turn = assistantTurn('wb-a-await', 'done')
  appendParticipantBegin(turn, {
    id: 'p-scheme', name: '游戏研发团队', kind: 'scheme', depth: 0, begin: true
  })
  appendParticipantBegin(turn, {
    id: 'p-ask', name: '询问实现语言', kind: 'agent', depth: 1, begin: true
  })
  turn.blocks.push({
    kind: 'assistant',
    text: '希望用哪种语言实现？',
    participantId: 'p-ask',
    participantName: '询问实现语言'
  })
  appendChoice(turn, {
    question: '用哪种语言实现？',
    options: [],
    reply: receipt,
    waiting: true,
    eventId: 32
  }, 'p-ask', '询问实现语言')
  turn.blocks.push({ kind: 'plan', text: '', plan: PLAN })
  return turn
}

/**
 * 落库事件：原问 → 方案停等 → 下一条回执 → 补上的用户消息 → 续跑。
 *
 * @param receipt 第一句回执原文
 * @param content 补上的用户原文
 * @return 事件列表
 */
function storedEvents(receipt: string, content: string): TrialEvent[] {
  return [
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做个井字棋' },
    { id: 2, sessionId: 9, seq: 2, eventType: 'plan', contentText: JSON.stringify(PLAN) },
    {
      id: 3, sessionId: 9, seq: 3, eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-scheme', name: '游戏研发团队', kind: 'scheme', depth: 0, begin: true
      })
    },
    {
      id: 4, sessionId: 9, seq: 4, eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-ask', name: '询问实现语言', kind: 'agent', depth: 1, begin: true
      })
    },
    { id: 5, sessionId: 9, seq: 5, eventType: 'assistant', contentText: '希望用哪种语言实现？' },
    {
      id: 6, sessionId: 9, seq: 6, eventType: 'choice',
      contentText: JSON.stringify({
        question: '用哪种语言实现？',
        options: [],
        reply: receipt,
        waiting: true,
        eventId: 6
      })
    },
    { id: 7, sessionId: 9, seq: 7, eventType: 'user', contentText: content },
    {
      id: 8, sessionId: 9, seq: 8, eventType: 'choice',
      contentText: JSON.stringify({
        question: '用哪种语言实现？',
        options: [],
        reply: receipt,
        eventId: 6
      })
    },
    {
      id: 9, sessionId: 9, seq: 9, eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-impl', name: '游戏实现', kind: 'agent', depth: 1, begin: true
      })
    },
    { id: 10, sessionId: 9, seq: 10, eventType: 'route', contentText: '询问实现语言 已完成，交给 游戏实现' },
    { id: 11, sessionId: 9, seq: 11, eventType: 'assistant', contentText: '按你给的语言继续实现。' },
    {
      id: 12, sessionId: 9, seq: 12, eventType: 'choice',
      contentText: JSON.stringify({
        question: '还要改哪里？',
        options: [{ id: 'ok', label: '先这样' }, { id: 'more', label: '再改一处' }],
        waiting: true
      })
    }
  ]
}

test('回执已写下仍 waiting：下一句仍算对这次询问的补充', () => {
  const parsed = parseChoiceEvent(JSON.stringify({
    question: '用哪种语言实现？',
    options: [],
    reply: '语言我下一条再告诉你',
    waiting: true
  }))
  assert.equal(parsed?.reply, '语言我下一条再告诉你')
  assert.equal(parsed?.waiting, true)

  const turn = awaitingTurn('语言我下一条再告诉你')
  assert.equal(turnStillWaitingChoice(turn), true)
  assert.equal(turnAwaitingBroughtContent(turn), true)
})

test('自填补上内容：仍挂在原来的方案轮，方案头是本名，回执不被覆盖', () => {
  const turn = awaitingTurn('语言我下一条再告诉你')
  attachBroughtContent(turn, '用 Python 写')
  turn.blocks.push({
    kind: 'assistant',
    text: '按你给的语言继续实现。',
    participantId: 'p-impl',
    participantName: '游戏实现'
  })

  const conversation = buildMaRoundConversation({ turn, plan: PLAN })
  assert.ok(conversation)
  assert.equal(conversation.mainName, '游戏研发团队')
  assert.notEqual(conversation.mainName, '方案')
  assert.notEqual(conversation.mainName, '')

  const kinds = conversation.messages.map((message) => message.kind)
  const receiptAt = conversation.messages.findIndex((message) =>
    (message.choice?.reply || '') === '语言我下一条再告诉你')
  const userAt = conversation.messages.findIndex((message) => message.kind === 'user')
  assert.ok(receiptAt >= 0, '第一句回执还在')
  assert.ok(userAt > receiptAt, '补上的用户消息在第一句回执后面')
  assert.equal(conversation.messages[userAt]?.userText, '用 Python 写')
  assert.equal(conversation.messages[receiptAt]?.choice?.reply, '语言我下一条再告诉你')
  assert.equal(kinds.filter((kind) => kind === 'user').length, 1)
})

test('点选留下回执后补上内容：同一规则显示', () => {
  const turn = awaitingTurn('下一条再给')
  attachBroughtContent(turn, '材料在这里')
  const conversation = buildMaRoundConversation({ turn, plan: PLAN })
  assert.ok(conversation)
  assert.equal(conversation.mainName, '游戏研发团队')
  const receiptAt = conversation.messages.findIndex((message) =>
    (message.choice?.reply || '') === '下一条再给')
  const userAt = conversation.messages.findIndex((message) => message.kind === 'user')
  assert.ok(userAt > receiptAt)
  assert.equal(conversation.messages[userAt]?.userText, '材料在这里')
  assert.equal(conversation.messages[receiptAt]?.choice?.reply, '下一条再给')
})

test('收尾按落库记录对齐后：补上的用户消息仍在，不另起没有方案名的一轮', () => {
  const folded = foldNextMessageContentTurns(turnsFromEvents(storedEvents('语言我下一条再告诉你', '用 Python 写')))
  const assistants = folded.filter((turn) => turn.role === 'assistant')
  assert.equal(assistants.length, 1, '续跑仍挂在原来的方案轮上')
  assert.equal(folded.filter((turn) => turn.role === 'user').length, 1, '原问仍是单独的用户轮')

  const host = assistants[0]
  assert.equal(host.followUpUsers?.[0]?.text, '用 Python 写')
  const receipts = host.blocks.filter((block) => block.kind === 'choice' && (block.choice?.reply || '').trim())
  assert.equal(receipts.length, 1, '收掉等待的同文案回执不能再画一张')
  assert.equal(receipts[0]?.choice?.reply, '语言我下一条再告诉你')

  const conversation = buildMaRoundConversation({ turn: host, plan: PLAN })
  assert.ok(conversation)
  assert.equal(conversation.mainName, '游戏研发团队')
  const heads = conversation.messages.filter((message) => message.head)
  assert.equal(heads.length, 1, '不要再冒出一块只写方案的头')
  assert.equal(heads[0]?.title, '游戏研发团队')

  const rows = buildChatRows(turnsFromEvents(storedEvents('语言我下一条再告诉你', '用 Python 写')))
  const schemeRows = rows.filter((row) => row.schemeRound)
  assert.equal(schemeRows.length, 1)
  assert.equal(schemeRows[0]?.schemeRound?.mainName, '游戏研发团队')
  const userMessages = schemeRows[0]?.schemeRound?.messages.filter((message) => message.kind === 'user') || []
  assert.equal(userMessages[0]?.userText, '用 Python 写')
})

test('点选路径落库对齐后：补上的内容仍在，第一句回执保持原文', () => {
  const folded = foldNextMessageContentTurns(turnsFromEvents(storedEvents('下一条再给', '材料在这里')))
  const host = folded.find((turn) => turn.role === 'assistant')
  assert.ok(host)
  assert.equal(folded.filter((turn) => turn.role === 'assistant').length, 1)
  assert.equal(host.followUpUsers?.[0]?.text, '材料在这里')
  const receipt = host.blocks.find((block) => block.kind === 'choice' && (block.choice?.reply || '').trim())
  assert.equal(receipt?.choice?.reply, '下一条再给')
})
