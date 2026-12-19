/**
 * 对话区用户问题索引的窄测。所属域：runtime（前端）。
 *
 * 覆盖：只收用户问题、发生顺序、当前条判定、一条问题时列表仍能算出来（展示层再决定隐藏）。
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import type { ChatTurn } from '../src/types/runtime.ts'
import { activeQuestionKeyOf, userQuestionsOf } from '../src/components/runtime/workbench/chat/questionIndex.ts'

/** 造一条最小轮次。 */
function turn(key: string, role: 'user' | 'assistant', text: string): ChatTurn {
  return {
    key,
    role,
    text,
    blocks: [],
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

test('索引只列用户问题，按发生顺序，不含助手回答', () => {
  const items = userQuestionsOf([
    turn('u1', 'user', '第一问'),
    turn('a1', 'assistant', '第一答'),
    turn('u2', 'user', '第二问'),
    turn('a2', 'assistant', '第二答')
  ])
  assert.deepEqual(
    items.map((item) => item.key),
    ['u1', 'u2']
  )
  assert.deepEqual(
    items.map((item) => item.text),
    ['第一问', '第二问']
  )
})

test('当前问题：取顶边已经越过判定线的最后一条', () => {
  const key = activeQuestionKeyOf(['u1', 'u2', 'u3'], [0, 200, 480], 180, 48)
  assert.equal(key, 'u2')
})

test('还没滚过第一问时，当前条仍是第一条', () => {
  const key = activeQuestionKeyOf(['u1', 'u2'], [0, 240], 0, 48)
  assert.equal(key, 'u1')
})
