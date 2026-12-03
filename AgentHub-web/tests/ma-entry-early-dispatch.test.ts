/**
 * 入口分发段「分发句一到就出卡」（node:test，无浏览器）。所属域：runtime（前端）。
 *
 * 覆盖：
 * 1) 方案身份帧还没到时，凭第一条入口分发行（「路由到 X」）就能出入口卡；
 * 2) 成员派工行 / 派工模板行不会被当成交给方案，单 Agent / 工作流也不多出入口卡；
 * 3) 方案自入口（MA 调试页 / 指定方案直进）仍不给入口段。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { assistantTurn } from '../src/components/runtime/trialMessages.ts'
import type { ChatTurn, TrialPlanView } from '../src/types/runtime.ts'
import { entryDispatchTargetOf } from '../src/components/runtime/ma/maEntryIdentity.ts'
import { buildMaEntrySegment, withEntryGateInsights } from '../src/components/runtime/ma/maEntrySegment.ts'
import type { ParticipantCard } from '../src/components/runtime/workbench/workbenchParticipantFeed.ts'

/** 工作台从智能网关发出时，轮上带的入口身份（id 指向入口方案，不是本轮方案） */
const ENTRY_ID = 'gw-ma-3'

/**
 * 造一条方案本轮计划：带成员与执行光标，planId 的前缀指向方案主键 9。
 *
 * @param owner 方案主键（planId 的第二段）
 * @return 计划视图
 */
function schemePlan(owner = 9): TrialPlanView {
  return {
    planId: `ma-${owner}-1-game_team-1`,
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
 * 造一条「从智能网关发出」的助手轮。
 *
 * @param blocks 本轮已有块（按到达顺序）
 * @return 助手轮
 */
function entryTurn(blocks: ChatTurn['blocks']): ChatTurn {
  const turn = assistantTurn('wb-a-test', 'streaming')
  turn.entryParticipantId = ENTRY_ID
  turn.entryParticipantName = '智能网关'
  turn.blocks = blocks
  return turn
}

test('分发行先到：不等方案身份帧就出入口卡', () => {
  const turn = entryTurn([
    // 入口自己的判定行：身份是网关、深度 0，正文就是「交给谁」
    {
      kind: 'route',
      text: '路由到 游戏研发团队（game_team），依据：用户要做井字棋',
      participantKind: 'gateway',
      participantDepth: 0
    }
  ])
  const plan = schemePlan()

  assert.equal(entryDispatchTargetOf(turn, plan), '游戏研发团队')
  const segment = buildMaEntrySegment({ turn, plan })
  assert.ok(segment)
  assert.equal(segment?.title, '智能网关')
  assert.equal(segment?.target, '游戏研发团队')
  // 基础投影只有一句分发；思考 / 失败由 withEntryGateInsights 从消息流并回
  assert.deepEqual(segment?.card.lines, ['交给游戏研发团队'])
  assert.equal(segment?.card.steps.length, 0)
})

test('方案身份帧到达后以它为准，不被更早的分发行带偏', () => {
  const turn = entryTurn([
    {
      kind: 'route',
      text: '路由到 游戏研发团队（game_team）',
      participantKind: 'gateway',
      participantDepth: 0
    },
    // 方案身份帧：同一批里到的名字才是真名
    {
      kind: 'route',
      text: '路由到 小游戏研发（game_team）',
      participantName: '小游戏研发',
      participantKind: 'scheme',
      participantDepth: 1
    }
  ])
  assert.equal(entryDispatchTargetOf(turn, schemePlan()), '小游戏研发')
})

test('成员派工行与派工模板不算入口分发', () => {
  const plan = schemePlan()
  const byMember = entryTurn([
    {
      kind: 'route',
      text: '路由到 询问实现语言（game_ask_language）',
      participantKind: 'agent',
      participantDepth: 1
    }
  ])
  assert.equal(entryDispatchTargetOf(byMember, plan), '')
  assert.equal(buildMaEntrySegment({ turn: byMember, plan }), undefined)

  // 固定并行模板的标题同样不是「入口交给方案」
  const byTemplate = entryTurn([
    {
      kind: 'route',
      text: '固定并行 1/2 · 游戏实现（game_implement）',
      participantKind: 'gateway',
      participantDepth: 0
    }
  ])
  assert.equal(entryDispatchTargetOf(byTemplate, plan), '')
})

test('单 Agent / 工作流：没有方案坐标，不因为一条分发行就硬造入口卡', () => {
  const turn = entryTurn([
    {
      kind: 'route',
      text: '路由到 小游戏研发（mini_game_dev）',
      participantKind: 'gateway',
      participantDepth: 0
    }
  ])
  // 单 Agent 的计划没有 cursor / members
  const single: TrialPlanView = {
    planId: 'plan-1',
    state: 'EXECUTING',
    steps: [{ seq: 1, title: '写代码', state: 'RUNNING', text: '' }]
  }
  assert.equal(entryDispatchTargetOf(turn, single), '')
  assert.equal(buildMaEntrySegment({ turn, plan: single }), undefined)
  // 工作流连计划都没有
  assert.equal(buildMaEntrySegment({ turn }), undefined)
})

test('方案自入口（MA 调试页 / 指定方案直进）仍没有入口段', () => {
  const plan = schemePlan(9)
  const turn = entryTurn([
    { kind: 'route', text: '路由到 小游戏研发（game_team）', participantKind: 'scheme', participantDepth: 1 }
  ])
  // 入口身份与计划同属方案 9：方案自己就是入口
  turn.entryParticipantId = 'gw-ma-9'
  turn.entryParticipantName = '小游戏研发'
  assert.equal(buildMaEntrySegment({ turn, plan }), undefined)
})

test('入口分发卡并回消息流入口卡的思考与失败：不能只剩一句交给', () => {
  const turn = entryTurn([
    {
      kind: 'route',
      text: '路由到 游戏研发团队（game_team）',
      participantKind: 'gateway',
      participantDepth: 0
    }
  ])
  const segment = buildMaEntrySegment({ turn, plan: schemePlan() })
  assert.ok(segment)
  // 消息流投影里同一张入口卡：带判定思考与派工前的失败说明
  const gate: ParticipantCard = {
    key: 'gateway-智能网关',
    kind: 'gateway',
    title: '智能网关',
    lines: ['交给游戏研发团队'],
    steps: [{ type: 'reasoning', title: '推理', text: '先判断用户要做五子棋，交给游戏研发团队' }],
    answer: '',
    errors: ['方案主规划缺少内置 Skill「协调规划」，请执行 sql/data-init-agent.sql 后重试'],
    files: [],
    pending: false
  }

  const merged = withEntryGateInsights(segment!.card, [gate])

  // 内容框仍只写分发句：思考进折叠，失败留在同一张入口卡上
  assert.deepEqual(merged.lines, ['交给游戏研发团队'])
  assert.equal(merged.steps[0]?.text, '先判断用户要做五子棋，交给游戏研发团队')
  assert.equal(merged.errors.length, 1)
  assert.ok(merged.errors[0].includes('协调规划'))
  // 没有消息流入口卡时保持原样，不凭空白造思考
  assert.equal(withEntryGateInsights(segment!.card, []), segment!.card)
})
