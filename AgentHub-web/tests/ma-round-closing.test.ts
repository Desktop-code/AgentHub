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

test('检查句默认露在正文里，超长原因只下展后半段', () => {
  const reason = `缺少胜负判定。${'还要补规则。'.repeat(40)}`
  const lines = closingDisplayLines(`游戏实现：已写好\n\n代码检查：不通过：${reason}`)
  const check = lines.find((line) => line.text.includes('不通过：'))
  assert.ok(check)
  assert.equal(check.text.startsWith('代码检查：不通过：'), true)
  assert.ok(check.more)
  assert.equal(check.more.includes('不通过：'), false)
  assert.equal(check.text.slice('代码检查：不通过：'.length) + check.more, reason)
  const short = closingDisplayLines('代码检查：通过：规则满足')
  assert.equal(short[0].text, '代码检查：通过：规则满足')
  assert.equal(short[0].more, undefined)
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
