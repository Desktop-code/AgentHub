/**
 * 方案本轮计划收口卡：中栏投影出汇总和下载清单，成员卡上的文件还在。
 * 所属域：runtime（前端展示）。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-round-closing.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import type { AssistantBlock, ChatTurn, TrialEvent, TrialPlanView } from '../src/types/runtime.ts'
import {
  buildMaRoundConversation,
  closingDisplayLines
} from '../src/components/runtime/ma/maRoundConversation.ts'
import { isUnlimitedAnswerBox } from '../src/components/runtime/workbench/workbenchContentBox.ts'
import { turnsFromEvents } from '../src/components/runtime/trialMessages.ts'

const WEB_ROOT = join(dirname(fileURLToPath(import.meta.url)), '..')

function readSrc(rel: string): string {
  return readFileSync(join(WEB_ROOT, rel), 'utf8')
}

function block(patch: Partial<AssistantBlock>): AssistantBlock {
  return { kind: 'assistant', text: '', ...patch }
}

function plan(): TrialPlanView {
  return {
    planId: 'ma-plan-740',
    state: 'DONE',
    version: 1,
    summary: '计划共 2 步 · 已完成',
    members: [
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_check', title: '代码检查', role: 'GATE' }
    ],
    steps: [
      { seq: 1, title: '游戏实现', detail: '写代码' },
      { seq: 2, title: '代码检查', detail: '验收' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_check', round: 1, state: 'DONE' }
  }
}

const closingJson = JSON.stringify({
  roundClosing: true,
  planId: 'ma-plan-740',
  text: '游戏实现：已写好\n\n代码检查：通过：规则满足',
  artifacts: [
    { fileName: 'game.html', size: 40, participantId: 'p-impl', participantName: '游戏实现' },
    { fileName: 'notes.md', size: 12, participantId: 'p-impl', participantName: '游戏实现' }
  ]
})

function roundBlocks(): AssistantBlock[] {
  return [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由到 游戏实现', participantName: '游戏实现', participantId: 'p-impl' }),
    block({ kind: 'assistant', text: '完整源码在文件里', participantName: '游戏实现', participantId: 'p-impl' }),
    block({
      kind: 'file',
      text: 'game.html',
      participantId: 'p-impl',
      participantName: '游戏实现',
      file: { fileName: 'game.html', size: 40, downloadUrl: '/api/runtime/workspace/download?sessionId=9&fileName=game.html' }
    }),
    block({
      kind: 'file',
      text: 'notes.md',
      participantId: 'p-impl',
      participantName: '游戏实现',
      file: { fileName: 'notes.md', size: 12, downloadUrl: '/api/runtime/workspace/download?sessionId=9&fileName=notes.md' }
    }),
    block({ kind: 'route', text: '路由到 代码检查', participantName: '代码检查', participantId: 'p-check' }),
    block({ kind: 'assistant', text: '通过：规则满足', participantName: '代码检查', participantId: 'p-check' }),
    block({
      kind: 'assistant',
      text: closingJson,
      participantId: 'ma-close-ma-plan-740',
      participantName: '游戏研发团队'
    }),
    block({
      kind: 'assistant',
      text: JSON.stringify({
        roundClosing: true,
        planId: 'ma-plan-other',
        text: '不要卷进来',
        artifacts: []
      }),
      participantId: 'ma-close-ma-plan-other',
      participantName: '别的方案',
      participantKind: 'scheme-main'
    })
  ]
}

function turnOf(blocks: AssistantBlock[]): ChatTurn {
  return {
    key: 'turn-1',
    role: 'assistant',
    status: 'done',
    phase: 'done',
    blocks
  }
}

test('中栏投影画出汇总和全部产物清单，成员卡上的文件还在', () => {
  const conversation = buildMaRoundConversation({ turn: turnOf(roundBlocks()), plan: plan() })
  assert.ok(conversation)
  const member = conversation.messages.find((message) => message.kind === 'member' && message.title === '游戏实现')
  assert.ok(member)
  assert.equal(member.card.files.length, 2)
  assert.equal(member.card.files[0].downloadUrl, '/api/runtime/workspace/download?sessionId=9&fileName=game.html')
  assert.equal(member.card.files[1].fileName, 'notes.md')

  const closing = conversation.messages.find((message) => message.key.startsWith('ma-closing:'))
  assert.ok(closing)
  assert.equal(closing.title, '游戏研发团队')
  assert.equal(closing.card.roleLabel, '方案')
  assert.equal(closing.card.kind, 'conclusion')
  assert.equal(isUnlimitedAnswerBox(closing.card), true)
  assert.equal(closing.card.answer.includes('游戏实现：已写好'), true)
  assert.equal(closing.card.answer.includes('代码检查：通过：规则满足'), true)
  assert.equal(closing.card.files.length, 0)
  assert.equal(closing.card.isFinal, true)
  assert.equal(closing.streaming, false)
  assert.equal(closing.artifacts?.length, 2)
  assert.equal(closing.artifacts?.[0].downloadUrl, member.card.files[0].downloadUrl)
  assert.equal(closing.artifacts?.[1].downloadUrl, member.card.files[1].downloadUrl)
  assert.equal(closing.artifacts?.[0].producer, '游戏实现')
  assert.equal(conversation.messages.at(-1)?.key, closing.key)
  assert.equal(conversation.messages.some((message) => (message.card.answer || '').includes('不要卷进来')), false)
  assert.equal(conversation.messages.some((message) => (message.card.answer || '').includes('方案主')), false)
})

test('没有收口块时不出汇总卡，成员文件仍在', () => {
  const blocks = roundBlocks().filter((item) => !item.participantId?.startsWith('ma-close-'))
  const conversation = buildMaRoundConversation({ turn: turnOf(blocks), plan: plan() })
  assert.ok(conversation)
  assert.equal(conversation.messages.some((message) => message.key.startsWith('ma-closing:')), false)
  const member = conversation.messages.find((message) => message.title === '游戏实现')
  assert.equal(member?.card.files.length, 2)
})

test('刷新回放仍投影出同一张汇总，下载地址引用原文件', () => {
  const events: TrialEvent[] = [
    {
      id: 1,
      sessionId: 9,
      seq: 1,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-impl', name: '游戏实现', kind: 'agent', begin: true, depth: 0 })
    },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'file',
      summary: 'game.html（40 B）',
      contentText: JSON.stringify({ fileName: 'game.html', size: 40, participantId: 'p-impl', participantName: '游戏实现' })
    },
    {
      id: 3,
      sessionId: 9,
      seq: 3,
      eventType: 'file',
      summary: 'notes.md（12 B）',
      contentText: JSON.stringify({ fileName: 'notes.md', size: 12, participantId: 'p-impl', participantName: '游戏实现' })
    },
    {
      id: 4,
      sessionId: 9,
      seq: 4,
      eventType: 'participant',
      contentText: JSON.stringify({
        id: 'ma-close-ma-plan-740',
        name: '游戏研发团队',
        kind: 'scheme-main',
        begin: true,
        depth: 0
      })
    },
    {
      id: 5,
      sessionId: 9,
      seq: 5,
      eventType: 'assistant',
      summary: '游戏实现：已写好\n\n代码检查：通过：规则满足',
      contentText: closingJson
    }
  ]
  const turns = turnsFromEvents(events)
  const assistant = turns.find((item) => item.role === 'assistant')
  assert.ok(assistant)
  const conversation = buildMaRoundConversation({ turn: assistant, plan: plan() })
  assert.ok(conversation)
  const member = conversation.messages.find((message) => message.title === '游戏实现')
  const closing = conversation.messages.find((message) => message.key === 'ma-closing:ma-plan-740')
  assert.ok(member)
  assert.ok(closing)
  assert.equal(member.card.files.length, 2)
  assert.equal(closing.card.kind, 'conclusion')
  assert.equal(closing.card.answer?.includes('通过：规则满足'), true)
  assert.equal(closing.artifacts?.length, 2)
  assert.equal(closing.artifacts?.[0].downloadUrl, member.card.files[0].downloadUrl)
  assert.equal(closing.artifacts?.[1].downloadUrl, member.card.files[1].downloadUrl)
  assert.equal(closing.card.files.length, 0)
})

test('检查句默认露出完整结论，不在词中间截断也不把后文藏起来', () => {
  // 让旧的「通过：之后再数 160 字」上限正好落在 aria-label 中间（旧实现会切出 aria-la）
  const filler = '规则'.repeat(72)
  const reason = `${filler}补足可操作 aria-label；其余落子、判胜/平局、换手、复位、锁定逻辑核对可正常游玩。`
  const full = `游戏体验检查：通过：${reason}`
  const lines = closingDisplayLines(`游戏实现：已写好\n\n${full}`)
  const check = lines.find((line) => line.text.includes('通过：'))
  assert.ok(check)
  // 整句原样：英文 token 完整，后文一直到句号都还在
  assert.equal(check.text, full)
  assert.equal(check.text.includes('aria-label；'), true)
  assert.equal(check.text.endsWith('可正常游玩。'), true)
  // 旧实现会把后半段塞进 more、默认看不见；现在不再有第二段
  assert.equal(Object.prototype.hasOwnProperty.call(check, 'more'), false)

  const short = closingDisplayLines('代码检查：通过：规则满足')
  assert.equal(short[0].text, '代码检查：通过：规则满足')
})

test('汇总卡正文保留完整检查结论，不在旧上限处切断', () => {
  // 与展示行同一处边界：旧 160 字上限会切出 aria-la，后文默认不可见
  const filler = '规则'.repeat(72)
  const reason = `${filler}补足可操作 aria-label；其余落子、判胜/平局、换手、复位、锁定逻辑核对可正常游玩。`
  const check = `通过：${reason}`
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由到 游戏实现', participantName: '游戏实现', participantId: 'p-impl' }),
    block({ kind: 'assistant', text: '已写好', participantName: '游戏实现', participantId: 'p-impl' }),
    block({ kind: 'route', text: '路由到 代码检查', participantName: '代码检查', participantId: 'p-check' }),
    block({ kind: 'assistant', text: check, participantName: '代码检查', participantId: 'p-check' }),
    block({
      kind: 'assistant',
      text: JSON.stringify({
        roundClosing: true,
        planId: 'ma-plan-740',
        text: `游戏实现：已写好\n\n代码检查：${check}`,
        lanes: [
          {
            members: [
              { name: '游戏实现', conclusion: '已写好' },
              { name: '代码检查', conclusion: check }
            ]
          }
        ],
        artifacts: []
      }),
      participantId: 'ma-close-ma-plan-740',
      participantName: '游戏研发团队'
    })
  ]
  const conversation = buildMaRoundConversation({ turn: turnOf(blocks), plan: plan() })
  assert.ok(conversation)
  const closing = conversation.messages.find((message) => message.key.startsWith('ma-closing:'))
  assert.ok(closing)
  // 卡片正文与结构行都是整句，英文 token 与后文都在
  assert.equal(closing.card.answer?.includes('aria-label；其余落子、判胜/平局、换手、复位、锁定逻辑核对可正常游玩。'), true)
  const line = closing.closingLines?.find((item) => item.text.includes('通过：'))
  assert.ok(line)
  assert.equal(line.text, `代码检查：${check}`)
})

test('对话页和调试页都走同一张收口卡', () => {
  const turn = readSrc('src/components/runtime/ma/MaRoundTurn.vue')
  const card = readSrc('src/components/runtime/workbench/chat/WorkbenchActorCard.vue')
  const fileCard = readSrc('src/components/runtime/FileCard.vue')
  assert.match(turn, /FileCard/)
  assert.match(turn, /:producer="file\.producer"/)
  assert.match(turn, /message\.artifacts/)
  assert.doesNotMatch(turn, /ma-round-artifact-download/)
  assert.match(fileCard, /producer/)
  assert.match(fileCard, /downloadWorkspaceFile/)
  assert.match(card, /after-body/)
  assert.match(readSrc('src/components/runtime/ChatPanel.vue'), /MaRoundTurn/)
  assert.match(readSrc('src/components/runtime/ma/MaRunFlow.vue'), /MaRoundTurn/)
  assert.match(readSrc('src/components/runtime/chatRowModel.ts'), /buildMaRoundConversation/)
  assert.match(readSrc('src/components/runtime/ma/MaRunFlow.vue'), /buildMaRoundConversation/)
})

const twoLaneClosingJson = JSON.stringify({
  roundClosing: true,
  planId: 'ma-plan-740',
  text: [
    '玩法设计：规则已写好',
    '游戏实现：已写好可玩页面',
    '游戏体验检查：通过：能玩',
    '文稿起草：文案初稿完成',
    '文案审核：通过：文案可发布'
  ].join('\n'),
  lanes: [
    {
      label: '线路 1',
      members: [
        { name: '玩法设计', conclusion: '规则已写好' },
        { name: '游戏实现', conclusion: '已写好可玩页面' },
        { name: '游戏体验检查', conclusion: '通过：能玩' }
      ]
    },
    {
      label: '线路 2',
      members: [
        { name: '文稿起草', conclusion: '文案初稿完成' },
        { name: '文案审核', conclusion: '通过：文案可发布' }
      ]
    }
  ],
  artifacts: [
    { fileName: 'game.html', size: 40, participantId: 'p-impl', participantName: '游戏实现' },
    { fileName: 'copy.md', size: 20, participantId: 'p-draft', participantName: '文稿起草' }
  ]
})

const singleLaneClosingJson = JSON.stringify({
  roundClosing: true,
  planId: 'ma-plan-740',
  text: '游戏实现：已写好\n代码检查：通过：规则满足',
  lanes: [
    {
      members: [
        { name: '游戏实现', conclusion: '已写好' },
        { name: '代码检查', conclusion: '通过：规则满足' }
      ]
    }
  ],
  artifacts: []
})

/** 用一份收口块的助手 JSON 造一轮，其它块与回放测试共用 */
function closingTurnOf(json: string): ChatTurn {
  return turnOf([
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由到 游戏实现', participantName: '游戏实现', participantId: 'p-impl' }),
    block({
      kind: 'assistant',
      text: json,
      participantId: 'ma-close-ma-plan-740',
      participantName: '游戏研发团队'
    })
  ])
}

test('真两路收口按线路分组，卡内能看到线路 1 / 线路 2 且名称单独可加粗', () => {
  const conversation = buildMaRoundConversation({
    turn: closingTurnOf(twoLaneClosingJson),
    plan: plan()
  })
  assert.ok(conversation)
  const closing = conversation.messages.find((message) => message.key.startsWith('ma-closing:'))
  assert.ok(closing)
  const lanes = closing.closingLanes || []
  assert.equal(lanes.length, 2)
  assert.equal(lanes[0].label, '线路 1')
  assert.equal(lanes[1].label, '线路 2')
  // 组内按该路依赖顺序，不再按名单穿插
  assert.deepEqual(lanes[0].lines.map((line) => line.name),
    ['玩法设计', '游戏实现', '游戏体验检查'])
  assert.deepEqual(lanes[1].lines.map((line) => line.name), ['文稿起草', '文案审核'])
  // 「：」与结论不进名字，只把名称加粗
  assert.equal(lanes[0].lines[0].rest, '：规则已写好')
  assert.equal(lanes[0].lines[2].text, '游戏体验检查：通过：能玩')
  // 平铺行与分组是同一批行，顺序仍是线路 1 → 线路 2
  assert.deepEqual(closing.closingLines?.map((line) => line.text),
    lanes.flatMap((lane) => lane.lines.map((line) => line.text)))
  // 产物仍是同一张卡下方的一份引用
  assert.equal(closing.artifacts?.length, 2)
  assert.equal(closing.card.files.length, 0)
})

test('单线收口没有线路名，名称仍可加粗', () => {
  const conversation = buildMaRoundConversation({
    turn: closingTurnOf(singleLaneClosingJson),
    plan: plan()
  })
  assert.ok(conversation)
  const closing = conversation.messages.find((message) => message.key.startsWith('ma-closing:'))
  assert.ok(closing)
  const lanes = closing.closingLanes || []
  assert.equal(lanes.length, 1)
  assert.equal(lanes[0].label, '')
  assert.deepEqual(lanes[0].lines.map((line) => line.name), ['游戏实现', '代码检查'])
  assert.equal(lanes[0].lines[1].rest, '：通过：规则满足')
})

test('旧的扁平 text 收口仍按原顺序展示，不事后猜线路', () => {
  const conversation = buildMaRoundConversation({ turn: turnOf(roundBlocks()), plan: plan() })
  assert.ok(conversation)
  const closing = conversation.messages.find((message) => message.key.startsWith('ma-closing:'))
  assert.ok(closing)
  const lanes = closing.closingLanes || []
  assert.equal(lanes.length, 1)
  assert.equal(lanes[0].label, '')
  // 原文本顺序不变；名称按「名称：」前缀切出来加粗
  assert.deepEqual(lanes[0].lines.map((line) => line.text),
    ['游戏实现：已写好', '代码检查：通过：规则满足'])
  assert.deepEqual(lanes[0].lines.map((line) => line.name), ['游戏实现', '代码检查'])
  assert.equal(lanes[0].lines[0].rest, '：已写好')
})

test('收口分组只改展示：结构、加粗与线路标题都在同一张方案收口卡里', () => {
  const turnView = readSrc('src/components/runtime/ma/MaRoundTurn.vue')
  const card = readSrc('src/components/runtime/workbench/chat/WorkbenchActorCard.vue')
  const conversation = readSrc('src/components/runtime/ma/maRoundConversation.ts')
  // 收口正文按结构画：线路标题复用中栏轻样式，只有成员名在 strong 里
  assert.match(turnView, /#answer-body/)
  assert.match(turnView, /v-if="group\.label" class="ma-round-lane-head"/)
  assert.match(turnView, /class="ma-closing-name">\{\{ line\.name \}\}<\/strong>\{\{ line\.rest \}\}/)
  assert.match(turnView, /\.ma-closing-name\s*\{[^}]*font-weight/)
  // 共享参与者卡只多一个可选的框内正文插槽，默认仍走 Markdown
  assert.match(card, /<slot name="answer-body">/)
  // 结构字段来自收口 JSON，不是从纯文本里猜
  assert.match(conversation, /lanes: closingLanesOf\(parsed\.lanes\)/)
  assert.match(conversation, /closingLanes: built\.lanes/)
})
