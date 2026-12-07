/**
 * 方案收口投影单测。所属域：runtime（前端，中栏对话）。
 *
 * <p>钉住首次提问没有结束汇总的根因：收口 JSON 与随后同参与者的正文曾被
 * 拼进同一块，`JSON.parse` 尾部报错后收口卡整张消失；追问轮没有这第二段正文，
 * 所以看起来「第一次没有、追问才有」。这里同时覆盖两层：
 * 1) {@link appendText} 不再往收口 JSON 块里拼同参与者正文；
 * 2) 旧数据已经拼在一起时，收口解析仍能取出第一个配平对象，收口卡不消失。
 *
 * 运行：node --experimental-strip-types --test tests/closing-summary-merge.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'

import { appendText, assistantTurn } from '../src/components/runtime/trialMessages.ts'
import { buildMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'
import type { TrialPlanView } from '../src/types/runtime.ts'

/** 一条最小的收口文档，字段与后端 `RoundPlanClosing` 同形。 */
const CLOSING_JSON = JSON.stringify({
  roundClosing: true,
  planId: 'ma-1',
  text: '双写测试\n已完成。',
  artifacts: [],
  lanes: []
})

/** 方案本轮计划：只放一位成员，够投影认出「这是方案轮」。 */
const PLAN: TrialPlanView = {
  planId: 'ma-1',
  state: 'DONE',
  steps: [],
  members: [{ key: 'wa_xs_jt', title: '家庭类文案写手', role: 'WORK' }]
}

test('收口 JSON 后不再拼同参与者正文：两块分开，收口仍是合法 JSON', () => {
  const turn = assistantTurn('t1', 'done')
  appendText(turn, 'assistant', CLOSING_JSON, 'ma-close-ma-1', '双写测试')
  appendText(turn, 'assistant', '双写测试\n已完成。', 'ma-close-ma-1', '双写测试')

  assert.equal(turn.blocks.length, 2, '收口块必须自成一类，不能和正文粘在一起')
  const first = turn.blocks[0].text || ''
  assert.doesNotThrow(() => JSON.parse(first))
  assert.equal((JSON.parse(first) as { roundClosing?: boolean }).roundClosing, true)
})

test('旧数据已把正文粘在收口 JSON 尾部：收口卡仍能投影出来', () => {
  const turn = assistantTurn('t1', 'done')
  turn.blocks.push({
    id: 'closing',
    kind: 'assistant',
    // 模拟修复前落成的脏块：JSON 尾部直接跟一句正文
    text: `${CLOSING_JSON}双写测试\n已完成。`,
    participantId: 'ma-close-ma-1',
    participantName: '双写测试',
    participantKind: 'scheme-main'
  })

  const conversation = buildMaRoundConversation({ turn, plan: PLAN })
  assert.ok(conversation, '方案轮必须能投影')
  const closing = conversation.messages.find((message) => message.title === '双写测试'
    && (message.card.answer || '').includes('已完成'))
  assert.ok(closing, '尾部有脏字也必须认出收口，不能整张消失')
})
