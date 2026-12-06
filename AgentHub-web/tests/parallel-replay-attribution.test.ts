/**
 * 并行两路回放归属的本地用例。所属域：runtime（前端回放）。
 *
 * 关键回归：内存快照 / 失败补写会在正文前补一帧 begin=false 的归属切换。
 * 回放必须跟着换人，A 的卡上不能出现 B 的独特文句，反之亦然；
 * 返工轮同一成员的新正文也不能挂到另一路名下。
 *
 * 运行（在 AgentHub-web 目录）：npm test
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { turnsFromEvents } from '../src/components/runtime/trialMessages.ts'
import type { TrialEvent } from '../src/types/runtime.ts'

/**
 * 造一条事件；只填用例关心的字段。
 *
 * @param seq       序号
 * @param eventType 事件类型
 * @param content   正文
 * @return 回放事件
 */
function event(seq: number, eventType: string, content: string): TrialEvent {
  return { id: seq, sessionId: 9, seq, eventType, contentText: content }
}

/**
 * 造一条参与者帧。
 *
 * @param seq   序号
 * @param id    参与者 id
 * @param name  展示名
 * @param begin true＝开始；false＝纯归属切换
 * @return 回放事件
 */
function participant(seq: number, id: string, name: string, begin: boolean): TrialEvent {
  return event(seq, 'participant', JSON.stringify({ id, name, kind: 'agent', depth: 1, begin }))
}

test('并行回放：归属切换后正文回到自己的卡，不串到另一路', () => {
  const turns = turnsFromEvents([
    event(1, 'user', '两路并行'),
    participant(2, 'p-game', '游戏实现', true),
    event(3, 'assistant', '棋盘用 minimax，判断 WIN_LINES。'),
    participant(4, 'p-copy', '文稿起草', true),
    event(5, 'assistant', '市集主稿写到展架海报与旧物新生区。'),
    // 游戏线返工：begin=false 纯归属切换，回放必须切回游戏实现
    participant(6, 'p-game', '游戏实现', false),
    event(7, 'assistant', '返工后补 locked 判断，scheduleAI 不变。')
  ])

  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant, '应有助手轮')
  const texts = assistant.blocks
    .filter((block) => block.kind === 'assistant')
    .map((block) => ({ text: block.text, name: block.participantName || '' }))

  const game = texts.filter((item) => item.name === '游戏实现')
  const copy = texts.filter((item) => item.name === '文稿起草')
  assert.equal(game.length, 2, '游戏实现前后两轮正文各自成块')
  assert.equal(copy.length, 1, '文稿起草只有自己的一段')
  assert.ok(game.every((item) => !item.text.includes('市集') && !item.text.includes('展架海报')))
  assert.ok(copy.every((item) => !item.text.includes('minimax') && !item.text.includes('locked')))
  assert.ok(copy[0].text.includes('展架海报'))
  assert.ok(game.some((item) => item.text.includes('minimax')))
  assert.ok(game.some((item) => item.text.includes('locked')))
})
