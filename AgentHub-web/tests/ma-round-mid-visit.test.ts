/**
 * 已经交过卷的成员再次被派工时，要另开一访。所属域：runtime（前端展示）。
 *
 * 覆盖：
 * 1) 对齐判定只留在这一次交卷后面，不负责开访次；「本轮计划 N/M」发现上一访已有正文时另开一访，
 *    正文不再接到这个成员更早的那张卡末尾；
 * 2) 后面由复检句带上场的那一次仍有自己的卡，复检句还在；
 * 3) 交回句仍是方案主交接，不写进检查自己的卡；
 * 4) 确认补人的回执后面不再出现「玩法设计已完成，交给文稿起草」，下一位成员直接上场；
 * 5) 直播追加的块与直接交给投影的块，成员顺序和正文归属一致。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-round-mid-visit.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import type { AssistantBlock, ChatTurn, TrialPlanView } from '../src/types/runtime.ts'
import { buildMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'
import { appendRoute, appendText, assistantTurn as liveTurn } from '../src/components/runtime/trialMessages.ts'

/** 造一个助手块；只填用例关心的字段 */
function block(patch: Partial<AssistantBlock>): AssistantBlock {
  return { kind: 'assistant', text: '', ...patch }
}

/**
 * 三位成员：设计先交卷，检查先跑过一次，文稿是后补上的，检查依赖文稿。
 *
 * @return 计划视图
 */
function planOf(): TrialPlanView {
  return {
    planId: 'ma-plan-mid-visit',
    state: 'DONE',
    version: 2,
    summary: '计划共 3 步 · 已完成',
    dependencyDispatch: true,
    members: [
      { key: 'play_design', title: '玩法设计', role: 'WORK', dependsOn: [] },
      { key: 'copy_draft', title: '文稿起草', role: 'WORK', dependsOn: ['play_design'] },
      { key: 'play_check', title: '玩法检查', role: 'GATE', dependsOn: ['copy_draft'] }
    ],
    steps: [
      { seq: 1, title: '玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: '文稿起草', detail: '起草规则说明' },
      { seq: 3, title: '玩法检查', detail: '验收交付' }
    ],
    stepStates: { play_design: 'DONE', copy_draft: 'DONE', play_check: 'DONE' },
    cursor: { stepIndex: 3, currentKey: 'play_check', round: 1, state: 'DONE' }
  }
}

const OLD_CHECK = '复核结论：仍为不通过。原因是核对对象缺失'
const MID_CHECK = '不通过：九项都未满足'
const LAST_CHECK = '通过：九项都已补齐'
const FIRST_DRAFT = '已写入规则说明'
const FIXED_DRAFT = '已按九项改完'

/**
 * 事件顺序：检查先上场并交卷，文稿第一次成稿后对齐判定再把检查派上来，
 * 检查给出不通过，交回文稿，复检再通过。
 *
 * @return 按事件顺序排列的块
 */
function blocksOf(): AssistantBlock[] {
  return [
    block({ kind: 'route', text: '路由到 测试方案', participantName: '测试方案', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/3 · 玩法设计（play_design）', participantName: '玩法设计' }),
    block({ kind: 'assistant', text: '玩法方案：3×3 棋盘', participantName: '玩法设计' }),
    block({ kind: 'route', text: '本轮计划 2/3 · 玩法检查（play_check）', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: OLD_CHECK, participantName: '玩法检查' }),
    block({ kind: 'route', text: '本轮计划 3/3 · 文稿起草（copy_draft）', participantName: '文稿起草' }),
    block({ kind: 'assistant', text: FIRST_DRAFT, participantName: '文稿起草' }),
    block({
      kind: 'route',
      text: '无严重偏离，交给玩法检查',
      participantName: '测试方案',
      participantKind: 'scheme-main',
      participantId: 'p-main-1'
    }),
    block({ kind: 'route', text: '路由到 玩法检查（play_check）', participantName: '玩法检查', begin: true }),
    block({ kind: 'route', text: '本轮计划 3/3 · 玩法检查（play_check）', participantName: '玩法检查' }),
    block({ kind: 'reasoning', text: '对照九项缺口逐条核对', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: MID_CHECK, participantName: '玩法检查' }),
    block({ kind: 'route', text: '未通过检查，交回文稿起草' }),
    block({ kind: 'assistant', text: FIXED_DRAFT, participantName: '文稿起草' }),
    block({ kind: 'route', text: '修复完成，交给玩法检查复检' }),
    block({ kind: 'assistant', text: LAST_CHECK, participantName: '玩法检查' })
  ]
}

/** 造一轮已完成的助手消息 */
function turnOf(blocks: AssistantBlock[]): ChatTurn {
  return {
    key: 'a-mid-visit',
    role: 'assistant',
    text: '',
    blocks,
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

/** 投影出的正文序列，用来比对直播块和直接块是不是同一条顺序 */
function outlineOf(turn: ChatTurn): string[] {
  const conversation = buildMaRoundConversation({ turn, plan: planOf() })
  assert.ok(conversation)
  return conversation.messages.map((message) => `${message.kind}:${message.title}:${message.card.answer}`)
}

test('已经交过卷的成员再次派工：另开一访，正文不并进更早的那张卡', () => {
  const conversation = buildMaRoundConversation({ turn: turnOf(blocksOf()), plan: planOf() })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title), [
    '玩法设计', '玩法检查', '文稿起草', '玩法检查', '文稿起草', '玩法检查'
  ])

  const checks = members.filter((message) => message.title === '玩法检查')
  assert.equal(checks.length, 3)
  assert.equal(checks[0].card.answer, OLD_CHECK)
  assert.equal(checks[0].card.answer.includes(MID_CHECK), false, '中间这次的正文不能接到更早的检查卡')
  assert.equal(checks[1].card.answer, MID_CHECK)
  assert.match(checks[1].card.steps.map((step) => step.text).join('\n'), /对照九项/)
  assert.equal(checks[2].card.answer, LAST_CHECK)
  assert.notEqual(checks[1].key, checks[0].key)
  assert.notEqual(checks[2].key, checks[1].key)

  const answers = conversation.messages.map((message) => message.card.answer)
  const draftAt = answers.indexOf(FIRST_DRAFT)
  const noteAt = answers.indexOf('无严重偏离，交给玩法检查')
  const midAt = answers.indexOf(MID_CHECK)
  const backAt = answers.indexOf('未通过检查，交回文稿起草')
  const fixedAt = answers.indexOf(FIXED_DRAFT)
  const recheckAt = answers.indexOf('修复完成，交给玩法检查复检')
  const passAt = answers.indexOf(LAST_CHECK)
  assert.ok(draftAt >= 0 && noteAt > draftAt && midAt > noteAt, '对齐判定留在文稿成稿之后、这次检查之前')
  assert.ok(backAt > midAt && fixedAt > backAt, '交回仍是检查之后的方案主交接')
  assert.ok(recheckAt > fixedAt && passAt > recheckAt, '后面那次检查仍在复检句之后')
  // 确认补人之后不再按新计划依赖拼机械交接；下一位成员直接接在上一张卡后面
  assert.equal(answers.includes('玩法设计已完成，交给文稿起草'), false,
    '确认补人的回执后面不再出现「玩法设计已完成，交给文稿起草」')
  assert.equal(answers[draftAt - 1], OLD_CHECK,
    '回执后面直接是下一位成员上场，中间没有这句机械交接')
  assert.equal(answers.filter((text) => text === '修复完成，交给玩法检查复检').length, 1,
    '中间这次不补一句并没有发生的复检')
})

test('直播追加与直接投影：中间这次检查的位置和正文归属一致', () => {
  const live = liveTurn()
  appendRoute(live, '路由到 测试方案', 'p-scheme', '测试方案', true, { participantKind: 'scheme' })
  appendRoute(live, '本轮计划 1/3 · 玩法设计（play_design）', 'p-design', '玩法设计', true)
  appendText(live, 'assistant', '玩法方案：3×3 棋盘', 'p-design', '玩法设计')
  appendRoute(live, '本轮计划 2/3 · 玩法检查（play_check）', 'p-check', '玩法检查', true)
  appendText(live, 'assistant', OLD_CHECK, 'p-check', '玩法检查')
  appendRoute(live, '本轮计划 3/3 · 文稿起草（copy_draft）', 'p-draft', '文稿起草', true)
  appendText(live, 'assistant', FIRST_DRAFT, 'p-draft', '文稿起草')
  appendRoute(live, '无严重偏离，交给玩法检查', 'p-main-1', '测试方案', undefined, { participantKind: 'scheme-main' })
  appendRoute(live, '路由到 玩法检查（play_check）', 'p-check', '玩法检查', true)
  appendRoute(live, '本轮计划 3/3 · 玩法检查（play_check）', 'p-check', '玩法检查', true)
  appendText(live, 'reasoning', '对照九项缺口逐条核对', 'p-check', '玩法检查')
  appendText(live, 'assistant', MID_CHECK, 'p-check', '玩法检查')
  appendRoute(live, '未通过检查，交回文稿起草', 'p-draft', '文稿起草')
  appendText(live, 'assistant', FIXED_DRAFT, 'p-draft', '文稿起草')
  appendRoute(live, '修复完成，交给玩法检查复检', 'p-check', '玩法检查')
  appendText(live, 'assistant', LAST_CHECK, 'p-check', '玩法检查')

  assert.deepEqual(outlineOf(live), outlineOf(turnOf(blocksOf())))
})
