/**
 * 用户气泡成行 / 方案头挂进度 / 收口轮不再接回复（node:test，无浏览器）。所属域：runtime（前端）。
 *
 * 覆盖：
 * 1) 用户轮在 {@link buildChatRows} 里永远成行，不因入口段或方案段而消失；
 * 2) 名单进度只挂在方案头那一条上（投影里标 head），入口段 / 成员 / 相邻交接都不挂；
 * 3) 失败 / 中断收口的轮上残留的 waiting 选项不再把下一句提问当成答复。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import {
  appendChoice,
  appendParticipantBegin,
  assistantTurn,
  turnStillWaitingChoice,
  upsertPlan,
  upsertStep
} from '../src/components/runtime/trialMessages.ts'
import { buildChatRows } from '../src/components/runtime/chatRowModel.ts'
import { buildMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'
import type { ChatTurn, TrialPlanView } from '../src/types/runtime.ts'

/** 两个合法选项（后端要求 2~6 项） */
const TWO = [
  { id: 'a', label: 'HTML/CSS/JavaScript 单页' },
  { id: 'b', label: 'Canvas 小游戏' }
]

/**
 * 造一条用户提问轮。
 *
 * @param text 用户原话
 * @return 用户轮
 */
function userTurn(text: string): ChatTurn {
  return {
    key: 'wb-u-1',
    role: 'user',
    text,
    blocks: [],
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

/**
 * 造一条方案本轮计划（两位成员，带执行光标）。
 *
 * @return 计划视图
 */
function schemePlan(): TrialPlanView {
  return {
    planId: 'ma-9-1-game_team-1',
    state: 'EXECUTING',
    steps: [{ seq: 1, title: '询问实现语言', state: 'RUNNING', text: '' }],
    members: [
      { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' }
    ],
    cursor: { stepIndex: 1, currentKey: 'game_ask_language', round: 1, state: 'EXECUTING' }
  }
}

/**
 * 造一条「方案本轮」助手轮：方案身份 + 两位成员先后上场。
 *
 * @param plan 本轮计划
 * @return 助手轮
 */
function schemeTurn(plan: TrialPlanView): ChatTurn {
  const turn = assistantTurn('wb-a-1', 'streaming')
  turn.entryParticipantId = 'gw-ma-3'
  turn.entryParticipantName = '智能网关'
  upsertPlan(turn, plan)
  appendParticipantBegin(turn, { id: 'gw-3', name: '智能网关', kind: 'gateway', depth: 0, begin: true })
  appendParticipantBegin(turn, { id: 'p-scheme', name: '游戏研发团队', kind: 'scheme', depth: 1, begin: true })
  appendParticipantBegin(turn, { id: 'p-a', name: '询问实现语言', kind: 'agent', depth: 1, begin: true })
  turn.blocks.push({ kind: 'assistant', text: '先确认实现语言。' })
  appendParticipantBegin(turn, { id: 'p-b', name: '游戏玩法设计', kind: 'agent', depth: 1, begin: true })
  turn.blocks.push({ kind: 'assistant', text: '我出玩法。' })
  return turn
}

test('用户气泡永远成行：入口段与方案段都在，也不吞掉用户那条', () => {
  const plan = schemePlan()
  const rows = buildChatRows([userTurn('做个井字棋'), schemeTurn(plan)])
  assert.equal(rows.length, 2)
  assert.equal(rows[0].turn.role, 'user')
  assert.equal(rows[0].turn.text, '做个井字棋')
  // 用户行不带任何助手段
  assert.equal(rows[0].entrySegment, undefined)
  assert.equal(rows[0].schemeRound, undefined)
  // 助手行两段都在：入口卡在上，方案段在下
  assert.ok(rows[1].entrySegment)
  assert.equal(rows[1].entrySegment?.target, '游戏研发团队')
  assert.ok(rows[1].schemeRound)
})

test('名单进度只挂在方案头那一条：入口段 / 成员 / 相邻交接都不挂', () => {
  const plan = schemePlan()
  const conversation = buildMaRoundConversation({ turn: schemeTurn(plan), plan })
  assert.ok(conversation)
  const heads = (conversation?.messages || []).filter((message) => message.head === true)
  assert.equal(heads.length, 1)
  // 方案头就是开场那一条（第一条消息）
  assert.equal(conversation?.messages[0]?.head, true)
  assert.equal(conversation?.messages[0]?.kind, 'handoff')
  // 成员与后续交接不带 head：进度不会跟着它们重复画
  for (const message of (conversation?.messages || []).slice(1)) {
    assert.equal(message.head, undefined)
  }
  assert.ok((conversation?.progress || []).length > 0)
})

test('动态补人：第一轮规划条只保留开跑成员，已有步骤状态不因补人改变', () => {
  const first = schemePlan()
  const turn = schemeTurn(first)
  // 第一位已经开跑（真实事件里计划光标后紧跟 STEP RUNNING），规划条据此显示进行中
  upsertStep(turn, {
    seq: 1,
    title: '询问实现语言',
    state: 'RUNNING',
    text: '',
    planId: first.planId,
    memberKey: 'game_ask_language',
    round: 1
  })
  const before = buildMaRoundConversation({ turn, plan: first })
  assert.ok(before)
  assert.deepEqual(before.progress.map((step) => step.seq), [1, 2], '开场序号按顺序 1、2')

  const added = { key: 'game_implement', title: '游戏实现', role: 'WORK' }
  upsertPlan(turn, {
    ...first,
    version: 2,
    members: [...(first.members || []), added],
    addedKeys: ['game_implement'],
    replannedRoute: [first.members![1], added, first.members![0]]
  })
  const planAfter = turn.blocks.find((block) => block.kind === 'plan')?.plan
  const after = buildMaRoundConversation({ turn, plan: planAfter })
  assert.ok(after)

  assert.deepEqual(after.progress.map((step) => step.title),
    before.progress.map((step) => step.title), '补上的人不画进第一轮规划条')
  assert.deepEqual(after.progress.map((step) => step.seq), [1, 2], '补人后序号仍按开场顺序')
  assert.deepEqual(after.progress.map((step) => step.state),
    before.progress.map((step) => step.state), '第一轮规划条已有步骤状态不变')
  // 没有补人提议短句时，方案头不再另起第二条重排路线
  assert.equal(after.messages.filter((message) => (message.replannedProgress?.length || 0) > 0).length, 0,
    '重排路线只跟提议短句走，不挂开场方案卡')
})

test('收口的失败轮不再算「等回复」：下一句照常插用户气泡', () => {
  const turn = assistantTurn('wb-a-1', 'streaming')
  appendParticipantBegin(turn, { id: 'p-a', name: '询问实现语言', kind: 'agent', depth: 1, begin: true })
  appendChoice(turn, { question: '用哪种实现？', options: TWO, waiting: true }, 'p-a', '询问实现语言')
  // 还在跑：确实在等答复
  assert.equal(turnStillWaitingChoice(turn), true)

  // 撞上限 / 被停止收口：轮上残留的 waiting 只是历史标记
  turn.status = 'error'
  turn.phase = 'error'
  assert.equal(turnStillWaitingChoice(turn), false)
})

test('已答复的选项块不算等待', () => {
  const turn = assistantTurn('wb-a-1', 'streaming')
  appendParticipantBegin(turn, { id: 'p-a', name: '询问实现语言', kind: 'agent', depth: 1, begin: true })
  appendChoice(turn, { question: '用哪种实现？', options: TWO, waiting: true }, 'p-a', '询问实现语言')
  appendChoice(turn, { question: '用哪种实现？', options: [], reply: 'HTML/CSS/JavaScript 单页' }, 'p-a', '询问实现语言')
  assert.equal(turnStillWaitingChoice(turn), false)
})
