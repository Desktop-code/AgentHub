/**
 * 本刀局部自测：询问回执不被后一张顶掉、文件卡留在写出它的那一次上场。
 * 所属域：runtime（前端展示）。不随仓库分发（tests/ 已被 .gitignore 排除）。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import type { AssistantBlock, ChatTurn, TrialPlanView } from '../src/types/runtime.ts'
import { appendChoice, appendFile, assistantTurn } from '../src/components/runtime/trialMessages.ts'
import { buildMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'

const TWO = [
  { id: 'a', label: '有素材，我现在发给你' },
  { id: 'b', label: '稍后再补给你' }
]

/** 造一个助手块 */
function block(patch: Partial<AssistantBlock>): AssistantBlock {
  return { kind: 'assistant', text: '', ...patch }
}

/** 造一个已收口的助手轮（投影只对收口轮做归档） */
function doneTurn(blocks: AssistantBlock[]): ChatTurn {
  return { key: 'a-guard', role: 'assistant', text: '', blocks, phase: 'done', status: 'done', startTime: 0 }
}

/** 两成员计划 */
function plan(): TrialPlanView {
  return {
    planId: 'ma-plan-guard',
    state: 'DONE',
    version: 1,
    summary: '计划共 2 步 · 已完成',
    members: [
      { key: 'writer', title: '文稿起草', role: 'WORK' },
      { key: 'check', title: '文稿检查', role: 'GATE' }
    ],
    steps: [
      { seq: 1, title: '文稿起草', detail: '写稿' },
      { seq: 2, title: '文稿检查', detail: '验收' }
    ],
    cursor: { stepIndex: 2, currentKey: 'check', round: 1, state: 'DONE' }
  }
}

test('同一访次重复写同名文件：仍原位更新，只留一张', () => {
  const turn = assistantTurn('wb-a-guard', 'streaming')
  turn.blocks.push(block({ kind: 'route', text: '本轮计划 1/2 · 文稿起草（writer）', participantName: '文稿起草' }))
  appendFile(turn, { fileName: 'draft.md', size: 100 }, 'p-w', '文稿起草')
  appendFile(turn, { fileName: 'draft.md', size: 180 }, 'p-w', '文稿起草')
  const files = turn.blocks.filter((one) => one.kind === 'file')
  assert.equal(files.length, 1, '同一访次只留一张文件卡')
  assert.equal(files[0].file?.size, 180, '体积取最后一次写入')
})

test('同一位成员第二次上场再写同名文件：新卡留在新访次，旧卡体积不变', () => {
  const turn = assistantTurn('wb-a-guard', 'streaming')
  turn.blocks.push(block({ kind: 'route', text: '本轮计划 1/2 · 文稿起草（writer）', participantName: '文稿起草' }))
  appendFile(turn, { fileName: 'draft.md', size: 10240 }, 'p-w', '文稿起草')
  turn.blocks.push(block({ kind: 'route', text: '修复完成，交给文稿起草复检', participantName: '文稿起草' }))
  appendFile(turn, { fileName: 'draft.md', size: 22800 }, 'p-w', '文稿起草')
  const files = turn.blocks.filter((one) => one.kind === 'file')
  assert.equal(files.length, 2, '两次上场各留一张')
  assert.equal(files[0].file?.size, 10240, '第一次上场的体积不被后一次改掉')
  assert.equal(files[1].file?.size, 22800, '第二次上场是它自己的卡')
})

test('同一访次两次询问：前一张的回执不被后一张顶掉', () => {
  const turn = assistantTurn('wb-a-guard', 'streaming')
  appendChoice(turn, { question: '把素材发我？', options: TWO, waiting: true }, 'p-w', '文稿起草')
  appendChoice(turn, { question: '把素材发我？', options: [], reply: '稍后再补给你' }, 'p-w', '文稿起草')
  appendChoice(turn, { question: '用哪种口吻？', options: TWO, waiting: true }, 'p-w', '文稿起草')
  const choices = turn.blocks.filter((one) => one.kind === 'choice')
  assert.equal(choices.length, 2, '两次询问各一张')
  assert.equal(choices[0].choice?.reply, '稍后再补给你', '第一张回执保留')
  assert.equal(choices[1].choice?.waiting, true, '第二张仍在等待')
})

test('同一张等待卡的重复帧仍只留一张', () => {
  const turn = assistantTurn('wb-a-guard', 'streaming')
  appendChoice(turn, { question: '把素材发我？', options: TWO, waiting: true }, 'p-w', '文稿起草')
  appendChoice(turn, { question: '把素材发我？', options: TWO, waiting: true }, 'p-w', '文稿起草')
  assert.equal(turn.blocks.filter((one) => one.kind === 'choice').length, 1)
})

test('投影：同一访次两次询问都留在卡上，前面的回执还在', () => {
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 文稿小组', participantName: '文稿小组', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/2 · 文稿起草（writer）', participantName: '文稿起草' }),
    block({ kind: 'assistant', text: '先确认素材怎么给。', participantName: '文稿起草' }),
    block({
      kind: 'choice',
      participantName: '文稿起草',
      choice: { question: '把素材发我？', options: [], reply: '稍后再补给你', waiting: false }
    }),
    block({ kind: 'assistant', text: '素材已收到，再确认口吻。', participantName: '文稿起草' }),
    block({
      kind: 'choice',
      participantName: '文稿起草',
      choice: { question: '用哪种口吻？', options: TWO, waiting: true }
    })
  ]
  const conversation = buildMaRoundConversation({ turn: doneTurn(blocks), plan: plan() })
  assert.ok(conversation)
  const writer = conversation.messages.find((message) => message.title === '文稿起草')
  assert.ok(writer)
  assert.equal(writer.card.choices?.length, 2, '两次询问都留在卡上')
  assert.equal(writer.card.choices?.[0].reply, '稍后再补给你', '第一张回执保留')
  assert.equal(writer.card.choices?.[1].waiting, true, '第二张仍在等待')
})
