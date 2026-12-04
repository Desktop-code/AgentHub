/**
 * 直播正文增量与撤回（node:test，无浏览器）。所属域：runtime（前端展示）。
 *
 * 复现用户手测的那条时序：
 * 思考结束 → 产物事件（先出产物卡）→ 正文增量（成员卡立刻出字，约四行）→ 结算为结论行。
 *
 * 覆盖：
 * 1) 产物卡到达后，每一条正文增量都立刻体现在成员卡上，不是等最后一条完整消息；
 * 2) 工具前的中途说明按 `assistant_retract` 从正文尾部撤回，且不误删别人的 / 对不上的正文；
 * 3) 结算后默认只露结论行，「展开全文」才打开正文（沿用 memberAnswerView 现口径）。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import type { AssistantBlock } from '../src/types/runtime.ts'
import {
  appendFile,
  appendText,
  assistantTurn,
  retractAssistantText
} from '../src/components/runtime/trialMessages.ts'
import {
  memberAnswerView,
  settledExpandAction
} from '../src/components/runtime/workbench/chat/memberAnswerView.ts'
import { bodyExpandAction } from '../src/components/runtime/workbench/workbenchContentBox.ts'
import { buildParticipantFeed } from '../src/components/runtime/workbench/workbenchParticipantFeed.ts'

const OWNER_ID = 'p-1-game_team-game_implement'
const OWNER_NAME = '游戏实现'

/**
 * 按直播真实到达顺序铺一轮：思考结束（无增量）→ 产物 → 正文增量。
 *
 * @param deltas   正文增量；逐条模拟 SSE assistant 帧
 * @param streaming 本轮是否仍在流式；false 模拟同一份投影落定（刷新回放 / 收口）
 * @return 直播投影出的成员卡
 */
function projectLiveStream(deltas: string[], streaming = true) {
  const blocks: AssistantBlock[] = [
    {
      kind: 'route',
      text: '路由到 游戏实现',
      participantId: OWNER_ID,
      participantName: OWNER_NAME
    },
    {
      kind: 'file',
      text: 'gomoku.html',
      participantId: OWNER_ID,
      participantName: OWNER_NAME,
      file: { fileName: 'gomoku.html', size: 4096, downloadUrl: '/files/gomoku.html' }
    }
  ]
  for (const delta of deltas) {
    const last = blocks[blocks.length - 1]
    // 与 appendText 同一口径：同一位参与者的连续正文并进一块
    if (last && last.kind === 'assistant' && last.participantId === OWNER_ID) {
      last.text = (last.text || '') + delta
    } else {
      blocks.push({
        kind: 'assistant',
        text: delta,
        participantId: OWNER_ID,
        participantName: OWNER_NAME
      })
    }
  }
  const cards = buildParticipantFeed({
    routeTexts: ['路由到 游戏实现'],
    lanes: [
      {
        kind: 'agent',
        title: '路由到 游戏实现',
        participantId: OWNER_ID,
        steps: []
      }
    ],
    blocks,
    streaming,
    fallbackName: '智能网关',
    isTopLevelOf: () => true
  })
  const member = cards.find((card) => card.participantId === OWNER_ID)
  assert.ok(member, '成员卡必须随身份帧出现')
  return member
}

test('产物卡先出，随后每条正文增量都立刻出现在成员卡上', () => {
  const first = projectLiveStream(['五子棋页面已'])
  // 只有一条增量时正文就已可见，证明不是等收尾整段补
  assert.equal(first.answer, '五子棋页面已')
  assert.deepEqual(first.files.map((file) => file.fileName), ['gomoku.html'])
  // 产物卡先于正文：文件列已经有内容，正文还在增长
  assert.equal(first.answer.includes('gomoku.html'), false)

  const second = projectLiveStream(['五子棋页面已', '生成，'])
  assert.equal(second.answer, '五子棋页面已生成，')

  const third = projectLiveStream(['五子棋页面已', '生成，', '可下载 gomoku.html。'])
  assert.equal(third.answer, '五子棋页面已生成，可下载 gomoku.html。')
  // 流式过程按正文口径先展示（四行限高由卡片按 pending 决定），不会先空白再整段铺开
  const view = memberAnswerView({ answer: third.answer, pending: true, expanded: false })
  assert.equal(view.mode, 'body')
  assert.equal(view.body, third.answer)
})

test('工具前的中途说明从正文尾部撤回，改为思考；收尾只留终答', () => {
  const turn = assistantTurn('wb-a-1', 'streaming')
  appendText(turn, 'assistant', '我先写入文件。', OWNER_ID, OWNER_NAME)
  // 后端判定这段其实是中途说明：撤回整段
  retractAssistantText(turn, '我先写入文件。', OWNER_ID, OWNER_NAME)
  assert.deepEqual(turn.blocks, [])

  appendText(turn, 'assistant', '五子棋已生成。', OWNER_ID, OWNER_NAME)
  assert.deepEqual(turn.blocks.map((block) => block.text), ['五子棋已生成。'])
})

test('撤回只摘自己的尾部，不误删别人的正文', () => {
  const turn = assistantTurn('wb-a-2', 'streaming')
  appendText(turn, 'assistant', '甲的中途说明', 'p-a', '甲专家')
  appendText(turn, 'assistant', '乙的正文', 'p-b', '乙专家')
  retractAssistantText(turn, '甲的中途说明', 'p-a', '甲专家')

  // 甲的整块被摘掉，乙原样留着
  assert.deepEqual(turn.blocks.map((block) => `${block.participantId}:${block.text}`), ['p-b:乙的正文'])
})

test('撤回只认尾部完全一致：对不上就保持原样', () => {
  const turn = assistantTurn('wb-a-3', 'streaming')
  appendText(turn, 'assistant', '真正的终答', OWNER_ID, OWNER_NAME)
  retractAssistantText(turn, '另一段文本', OWNER_ID, OWNER_NAME)
  assert.deepEqual(turn.blocks.map((block) => block.text), ['真正的终答'])
})

test('结算后默认只露结论行，展开全文才打开正文', () => {
  const answer = '五子棋已生成，可下载 gomoku.html。\n\n页面打开即可对局。'
  const conclusion = '五子棋已生成，可下载 gomoku.html。'

  const settled = memberAnswerView({ answer, conclusion, pending: false, expanded: false })
  assert.equal(settled.mode, 'sentence')
  assert.equal(settled.sentence, conclusion)
  assert.equal(settled.body, '')
  assert.equal(settledExpandAction({ answer, conclusion, pending: false, expanded: false }), 'expand')

  const expanded = memberAnswerView({ answer, conclusion, pending: false, expanded: true })
  assert.equal(expanded.mode, 'full')
  assert.equal(expanded.sentence, conclusion)
  assert.equal(expanded.body, answer)
  assert.equal(settledExpandAction({ answer, conclusion, pending: false, expanded: true }), 'collapse')
})

test('直播中正文超四行也不出「展开全文」，同一份投影落定后才出现', () => {
  // 五行正文：落定后实测一定超过四行
  const deltas = ['第一行\n', '第二行\n', '第三行\n', '第四行\n', '第五行']
  const live = projectLiveStream(deltas)
  assert.equal(live.pending, true, '直播中的成员卡仍在出字')
  const liveView = memberAnswerView({ answer: live.answer, pending: live.pending, expanded: false })
  assert.equal(liveView.mode, 'body')
  // 流式中没有独立结论，按钮交回四行实测；但这一段正文还没落定，按钮必须是 none
  assert.equal(settledExpandAction({ answer: live.answer, pending: true, expanded: false }), null)
  assert.equal(bodyExpandAction(true, false, true, live.pending !== true), 'none')

  // 同一份正文落定（整轮收口 / 刷新回放）：pending 变 false，超四行才出展开
  const settled = projectLiveStream(deltas, false)
  assert.equal(settled.pending, false)
  assert.equal(bodyExpandAction(true, false, true, settled.pending !== true), 'expand')
  // 带独立结论时同样先等落定：流式中不交按钮，落定后正文不同于结论才出展开
  assert.equal(
    settledExpandAction({ answer: settled.answer, conclusion: '已生成', pending: true, expanded: false }),
    null
  )
  assert.equal(
    settledExpandAction({ answer: settled.answer, conclusion: '已生成', pending: false, expanded: false }),
    'expand'
  )
})

test('直播事件应用：思考结束 → 产物 → 增量 → 结算，卡片逐帧前进且不重影', () => {
  const turn = assistantTurn('wb-a-4', 'streaming')
  // 思考结束后先到产物
  appendFile(turn, { fileName: 'gomoku.html', size: 4096, downloadUrl: '/files/gomoku.html' }, OWNER_ID, OWNER_NAME)
  // 正文增量逐条到达
  appendText(turn, 'assistant', '五子棋页面已', OWNER_ID, OWNER_NAME)
  appendText(turn, 'assistant', '生成。', OWNER_ID, OWNER_NAME)

  assert.deepEqual(
    turn.blocks.map((block) => block.kind),
    ['file', 'assistant']
  )
  assert.equal(turn.blocks[1].text, '五子棋页面已生成。')

  const streamed = memberAnswerView({ answer: turn.blocks[1].text, pending: true, expanded: false })
  assert.equal(streamed.mode, 'body')
  assert.equal(streamed.body, '五子棋页面已生成。')

  // 结算：正文原样保留、另带一句结论；默认收起
  const settled = memberAnswerView({
    answer: turn.blocks[1].text,
    conclusion: '五子棋已生成。',
    pending: false,
    expanded: false
  })
  assert.equal(settled.mode, 'sentence')
  assert.equal(settled.text, '五子棋已生成。')
})
