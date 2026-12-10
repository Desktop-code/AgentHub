/**
 * 方案中途停等：问句 / 选项 / 已答复都挂在该子专家卡上（node:test，无浏览器）。
 * 所属域：runtime（前端）。
 *
 * 覆盖：
 * 1) 同一轮里多位专家先后询问时，选项块按身份各自保留，不互相覆盖；
 * 2) 已答复的选项块清掉 chips、留下「您的选择」；
 * 3) 投影层：两位专家的卡各自拿到自己的问句 / 选择，问句不会落到方案外壳或入口块。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import {
  appendChoice,
  appendParticipantBegin,
  assistantTurn,
  markWaitingChoiceReplied,
  processLanes,
  retractWaitingChoice
} from '../src/components/runtime/trialMessages.ts'
import {
  buildParticipantFeed as projectParticipantFeed,
  visitParticipantCards
} from '../src/components/runtime/workbench/workbenchParticipantFeed.ts'
import type { ChatTurn } from '../src/types/runtime.ts'

/** 两个合法选项（后端要求 2~6 项） */
const TWO = [
  { id: 'a', label: '方案 A' },
  { id: 'b', label: '方案 B' }
]

/**
 * 造一条「方案串行」形状的助手轮：专家甲先问，回复后专家乙接着问。
 *
 * @return 助手轮
 */
function serialTurn(): ChatTurn {
  const turn = assistantTurn('wb-a-test', 'streaming')
  // 方案外壳：即使它先进来，选项也不能挂到它名下
  appendParticipantBegin(turn, { id: 'p-scheme', name: '小游戏研发', kind: 'scheme', depth: 1, begin: true })
  appendParticipantBegin(turn, { id: 'p-a', name: '策划', kind: 'agent', depth: 1, begin: true })
  turn.blocks.push({ kind: 'assistant', text: '我先出三套玩法。' })
  appendChoice(turn, { question: '要几套玩法？', options: TWO, waiting: true }, 'p-a', '策划')
  // 用户答复：同一张卡清选项、记选择
  appendChoice(turn, { question: '要几套玩法？', options: [], reply: '方案 A' }, 'p-a', '策划')
  appendParticipantBegin(turn, { id: 'p-b', name: '前端', kind: 'agent', depth: 1, begin: true })
  turn.blocks.push({ kind: 'assistant', text: '我按方案 A 出界面。' })
  appendChoice(turn, { question: '界面用哪种风格？', options: TWO, waiting: true }, 'p-b', '前端')
  return turn
}

test('同一轮多位专家询问：选项按身份各自保留，不互相覆盖', () => {
  const turn = serialTurn()
  const choices = turn.blocks.filter((block) => block.kind === 'choice')
  assert.equal(choices.length, 2)

  const first = choices.find((block) => block.participantName === '策划')
  const second = choices.find((block) => block.participantName === '前端')
  assert.equal(first?.choice?.reply, '方案 A')
  assert.equal(first?.choice?.options.length, 0)
  assert.equal(!!first?.choice?.waiting, false)
  assert.equal(second?.choice?.waiting, true)
  assert.equal(second?.choice?.options.length, 2)
})

test('投影层：问句与已答复选择留在各自子专家卡里，不落到方案 / 入口块', () => {
  const turn = serialTurn()
  const cards = visitParticipantCards(projectParticipantFeed({
    routeTexts: turn.blocks.filter((block) => block.kind === 'route').map((block) => block.text),
    lanes: processLanes(turn.blocks),
    blocks: turn.blocks,
    streaming: false,
    fallbackName: '智能网关',
    isTopLevelOf: () => true
  }))

  const planner = cards.find((card) => card.title === '策划')
  const front = cards.find((card) => card.title === '前端')
  const scheme = cards.find((card) => card.title === '小游戏研发')
  assert.ok(planner)
  assert.ok(front)
  // 方案外壳不承接子专家的问句
  assert.equal(scheme?.choice, undefined)

  // 已答复：卡里有这次选择，没有可点选项
  assert.equal(planner.choice?.reply, '方案 A')
  assert.equal(planner.choice?.options.length, 0)
  assert.equal(planner.answer.includes('三套玩法'), true)

  // 下一个询问仍在自己的卡上等待
  assert.equal(front.choice?.waiting, true)
  assert.equal(front.choice?.options.length, 2)
  assert.equal(front.answer.includes('按方案 A'), true)
})

test('同一轮多张等待卡：按主键收口被点的那张，不改更早那张', () => {
  const turn = assistantTurn('wb-a-test', 'streaming')
  appendChoice(turn, { question: '先选玩法？', options: TWO, waiting: true, eventId: 11 }, 'p-a', '策划')
  appendChoice(turn, { question: '再选风格？', options: TWO, waiting: true, eventId: 22 }, 'p-b', '前端')

  assert.equal(markWaitingChoiceReplied(turn, '方案 B', 22), true)
  const choices = turn.blocks.filter((block) => block.kind === 'choice')
  const first = choices.find((block) => block.choice?.eventId === 11)
  const second = choices.find((block) => block.choice?.eventId === 22)
  // 被点的是后一张：它收口，前一张仍等待，不能被顺手改掉
  assert.equal(second?.choice?.reply, '方案 B')
  assert.equal(second?.choice?.waiting, false)
  assert.equal(first?.choice?.waiting, true)
})

test('已答复帧带同一条等待主键：回放原地合并，不多出一张卡', () => {
  const turn = assistantTurn('wb-a-test', 'streaming')
  appendChoice(turn, { question: '继续吗？', options: TWO, waiting: true, eventId: 33 }, 'p-a', '检查')
  // 回复事件本身是新行，但正文带的是被答复那张卡的主键
  appendChoice(turn, { question: '继续吗？', options: [], reply: '让检查再判一次', eventId: 33 }, 'p-a', '检查')

  const choices = turn.blocks.filter((block) => block.kind === 'choice')
  assert.equal(choices.length, 1)
  assert.equal(choices[0].choice?.reply, '让检查再判一次')
  assert.equal(choices[0].choice?.waiting, false)
})

test('直播回执主键对不上时合回当前直播卡，不多出一张回执', () => {
  const turn = assistantTurn('wb-a-test', 'streaming')
  // 直播里的等待卡还没落库，没有 eventId
  appendChoice(turn, { question: '继续吗？', options: TWO, waiting: true }, 'p-a', '检查')
  // 前端点下就先收口
  markWaitingChoiceReplied(turn, '让检查再判一次')
  // 后端的已答复帧带的是等待行主键，对不上直播卡也要合回原卡
  appendChoice(turn, { question: '继续吗？', options: [], reply: '让检查再判一次', eventId: 77 }, 'p-a', '检查')

  const choices = turn.blocks.filter((block) => block.kind === 'choice')
  assert.equal(choices.length, 1)
  assert.equal(choices[0].choice?.reply, '让检查再判一次')
  assert.equal(choices[0].choice?.waiting, false)
})

test('动态补人成功：撤回最后一张仍在等待的卡，已答复回执保留', () => {
  const turn = assistantTurn('wb-a-test', 'streaming')
  appendChoice(turn, { question: '先选玩法？', options: TWO, waiting: true, eventId: 11 }, 'p-a', '策划')
  appendChoice(turn, { question: '继续吗？', options: TWO, waiting: true, eventId: 44 }, 'p-b', '检查')
  markWaitingChoiceReplied(turn, '方案 A', 11)

  assert.equal(retractWaitingChoice(turn), true)
  const choices = turn.blocks.filter((block) => block.kind === 'choice')
  assert.equal(choices.length, 1)
  assert.equal(choices[0].choice?.eventId, 11)
  assert.equal(choices[0].choice?.reply, '方案 A')
})

test('重复 begin 不重复出块：续跑接回同一位专家时卡片只有一张', () => {
  const turn = assistantTurn('wb-a-test', 'streaming')
  appendParticipantBegin(turn, { id: 'p-a', name: '策划', kind: 'agent', depth: 1, begin: true })
  // 续跑帧会再推一次同一位的身份（同一个参与者 id）
  appendParticipantBegin(turn, { id: 'p-a', name: '策划', kind: 'agent', depth: 1, begin: true })

  const beginBlocks = turn.blocks.filter((block) => block.kind === 'route' && block.participantId === 'p-a')
  assert.equal(beginBlocks.length, 1)
})

test('动态补人确认卡：回执留在方案主短句那张卡上，重新挂回的到顶询问另起一张成员卡', () => {
  /*
   * 直播顺序：方案主提议短句下的确认卡 → 回执（不补）→ 重新挂回的到顶询问。
   * 回执帧带的是「最近一条成员路由」的身份，但不能把确认卡改挂到成员名下：
   * 否则随后同一成员的到顶询问会原地覆盖掉回执，直播看起来像没选过。
   */
  const turn = assistantTurn('wb-a-test', 'streaming')
  appendParticipantBegin(turn, { id: 'n-add', name: '小游戏研发', kind: 'scheme-main', depth: 1, begin: true })
  appendChoice(turn, { question: '是否补上「兼容性验证」并继续？', options: TWO, waiting: true }, 'n-add', '小游戏研发')
  appendChoice(turn, { question: '是否补上「兼容性验证」并继续？', options: [], reply: '不补', eventId: 88 },
    'p-check', '质量守门人')
  appendChoice(turn, { question: '已交回 2 次（上限 2 次）仍未通过，是否让检查再判一次？', options: TWO, waiting: true },
    'p-check', '质量守门人')

  const choices = turn.blocks.filter((block) => block.kind === 'choice')
  assert.equal(choices.length, 2, '回执与到顶询问各一张，不互相顶掉')
  assert.equal(choices[0].participantId, 'n-add', '回执仍留在方案主提议短句那张卡上')
  assert.equal(choices[0].choice?.reply, '不补')
  assert.equal(choices[1].participantId, 'p-check', '到顶询问回到被停住的成员卡')
  assert.equal(choices[1].choice?.waiting, true)
})
