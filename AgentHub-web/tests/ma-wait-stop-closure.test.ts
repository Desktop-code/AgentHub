/**
 * 等待卡自己输入「不做了」后的收口投影：等待卡收成已答复、方案主一句机械收口、
 * 不再拉下一位，刷新后这一轮已收口（发送按钮可点）。
 * 所属域：runtime（前端展示）。
 *
 * 覆盖：不改投影框架，只复用现有 CHOICE 回执 + scheme-main 短交接 + 空正文收口帧；
 * 对话页与 MA 调试页同一份投影。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-wait-stop-closure.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import type { AssistantBlock, ChatTurn, TrialEvent, TrialPlanView } from '../src/types/runtime.ts'
import {
  buildMaRoundConversation,
  type MaRoundConversation
} from '../src/components/runtime/ma/maRoundConversation.ts'
import { hasOpenTurn, resumeTurnOpen } from '../src/components/runtime/trialMessages.ts'

/**
 * 造一个助手块；只填用例关心的字段。
 *
 * @param patch 覆盖项
 * @return 完整助手块
 */
function block(patch: Partial<AssistantBlock>): AssistantBlock {
  return { kind: 'assistant', text: '', ...patch }
}

/**
 * 造一轮已结束的助手消息。
 *
 * @param blocks 块列表
 * @return 助手轮
 */
function assistantTurn(blocks: AssistantBlock[]): ChatTurn {
  return {
    key: 'a-810',
    role: 'assistant',
    text: '',
    blocks,
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

/**
 * 停在「询问实现语言」这一位的计划（只走了第 1 步）。
 *
 * @return 计划视图
 */
function askingPlan(): TrialPlanView {
  return {
    planId: 'ma-plan-810',
    state: 'EXECUTING',
    version: 1,
    summary: '计划共 3 步 · 正在第 1 步',
    members: [
      { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' },
      { key: 'game_implement', title: '游戏实现', role: 'WORK' }
    ],
    steps: [
      { seq: 1, title: '询问实现语言', detail: '确认实现语言' },
      { seq: 2, title: '游戏玩法设计', detail: '输出玩法方案' },
      { seq: 3, title: '游戏实现', detail: '按所选语言写代码' }
    ],
    cursor: { stepIndex: 1, currentKey: 'game_ask_language', round: 1, state: 'EXECUTING' }
  }
}

/**
 * 后端停止收口落库后的助手块（与 CHOICE.replied + scheme-main route 一致）。
 *
 * @return 按事件顺序排列的块
 */
function stopBlocks(): AssistantBlock[] {
  return [
    // 方案外壳身份：收口句署这个名字，不虚构新角色
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/3 · 询问实现语言（game_ask_language）', participantName: '询问实现语言' }),
    block({ kind: 'assistant', text: '要不要加音效？', participantName: '询问实现语言' }),
    // 等待卡收成已答复：选项清空，只留用户原话
    block({
      kind: 'choice',
      text: '',
      participantName: '询问实现语言',
      choice: { question: '要不要加音效？', options: [], reply: '不做了，停止吧', waiting: false }
    }),
    // 方案主一句机械收口，不拉下一位成员
    block({
      kind: 'route',
      text: '已按你的意思结束本轮',
      participantId: 'ma-stop-9',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main'
    }),
    block({ kind: 'assistant', text: '' })
  ]
}

/**
 * 构造停止收口后的完整投影。
 *
 * @return 对话投影
 */
function conversationOf(): MaRoundConversation {
  const result = buildMaRoundConversation({ turn: assistantTurn(stopBlocks()), plan: askingPlan() })
  assert.ok(result, '停止收口后仍应产出方案轮投影')
  return result
}

test('等待卡收成已答复：保留「您的选择」原话，选项不可再点', () => {
  const conversation = conversationOf()
  const ask = conversation.messages.find((message) => message.title === '询问实现语言')
  assert.ok(ask, '询问者那条消息仍在')
  assert.equal(ask.choice?.reply, '不做了，停止吧', '中栏保留用户原话')
  assert.equal(ask.choice?.options.length, 0, '已答复后选项清空，不能二次点选')
  assert.equal(ask.card.choice?.reply, '不做了，停止吧', '卡内回执读同一份数据')
  // 只上场了询问者这一位，不能因为收口再拉出下一位成员
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title), ['询问实现语言'])
})

test('方案主只出一句机械收口，不写「已确认，交给下一步」', () => {
  const conversation = conversationOf()
  const last = conversation.messages[conversation.messages.length - 1]
  assert.equal(last.kind, 'handoff')
  assert.equal(last.title, '游戏研发团队', '收口句署方案主名')
  assert.equal(last.card.answer, '已按你的意思结束本轮')
  // 收口句之后不再有「交给下一位」式机械交接（开场那条「先交给…」不在此列）
  const memberIndex = conversation.messages.findIndex((message) => message.kind === 'member')
  conversation.messages.slice(memberIndex + 1).forEach((message) => {
    assert.ok(!message.card.answer.includes('已确认'), '不能写已确认')
    assert.ok(!message.card.answer.includes('交给'), '不能拉下一位成员')
  })
})

test('刷新后本轮已收口：末尾空正文助手帧让发送按钮可点', () => {
  /** 落库事件：停等一轮 + 停止收口一轮 */
  const events = [
    event(1, 'user', '帮我做个2048小游戏'),
    // 停等时那条等待卡（原样保留在历史里）
    event(2, 'choice', JSON.stringify({
      question: '要不要加音效？',
      options: [{ id: 'yes', label: '加音效' }, { id: 'no', label: '不要音效' }],
      waiting: true
    })),
    event(3, 'assistant', ''),
    // 用户自己打字停止：已答复 CHOICE + 方案主收口 + 空正文收口
    event(4, 'choice', JSON.stringify({ question: '要不要加音效？', options: [], reply: '不做了，停止吧' })),
    event(5, 'participant', JSON.stringify({
      id: 'ma-stop-9', name: '游戏研发团队', kind: 'scheme-main', depth: 0, begin: true
    })),
    event(6, 'route', '已按你的意思结束本轮'),
    event(7, 'assistant', '')
  ]
  assert.equal(hasOpenTurn(events), false, '收口后不再续订，发送按钮可点')
  assert.equal(resumeTurnOpen(events), false, '纯回放下不再续订，也不会重新弹回等待卡')
})

/**
 * 造一条落库事件。
 *
 * @param seq  序号
 * @param type 事件类型
 * @param body 正文
 * @return 事件
 */
function event(seq: number, type: string, body: string): TrialEvent {
  return {
    id: seq,
    sessionId: 1,
    seq,
    eventType: type,
    summary: body.slice(0, 40),
    contentText: body
  } as TrialEvent
}
