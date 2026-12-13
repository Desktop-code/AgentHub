/**
 * 返工步骤自己的路由行不再被画成多出来的无依据方案主卡。所属域：runtime（前端展示）。
 *
 * 覆盖：
 * 1) 第二次及以后返工：判定句是「仍有严重偏离，请 X 再修复一轮」，返工步骤路由行仍是
 *    第一版「存在严重偏离，交回 X」，紧跟在判定后面到达（中间没有成员内容）——不能多出方案卡；
 * 2) 第一次返工的同文路由行继续不另起方案卡；
 * 3) 真正的第二次判定（前面隔着成员正文 / 思考）仍出卡；
 * 4) 点名别人的「存在严重偏离，交回 Y」不能被误吞；
 * 5) 直播块与回放事件走同一份投影，消息 key / 顺序一致。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-round-rework-echo.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import type { AssistantBlock, TrialEvent, TrialPlanView } from '../src/types/runtime.ts'
import {
  buildMaRoundConversation,
  type MaRoundConversation
} from '../src/components/runtime/ma/maRoundConversation.ts'
import { assistantTurn } from '../src/components/runtime/trialMessages.ts'
import { turnsFromEvents } from '../src/components/runtime/trialMessages.ts'

/** 造一个助手块；只填用例关心的字段。 */
function block(patch: Partial<AssistantBlock>): AssistantBlock {
  return { kind: 'assistant', text: '', ...patch }
}

/** 两人计划：玩法设计 + 实现。 */
function plan(): TrialPlanView {
  return {
    planId: 'ma-plan-echo',
    state: 'EXECUTING',
    version: 1,
    summary: '计划共 2 步 · 执行中',
    members: [
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' },
      { key: 'game_implement', title: '游戏实现', role: 'WORK' }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: '游戏实现', detail: '按所选语言写代码' }
    ],
    cursor: { stepIndex: 1, currentKey: 'game_play_design', round: 1, state: 'RUNNING' }
  }
}

const MAIN = '游戏研发团队'
const DESIGN = '游戏玩法设计'
const REASON_1 = '第一版写成了别的模块，与分工重复。'
const REASON_2 = '第二版仍缺验收标准。'

/**
 * 把块序挂到一条助手轮上。
 *
 * @param blocks 依次到达的块
 * @param status 直播中还是已结束
 * @return 助手轮
 */
function turnOf(blocks: AssistantBlock[], status: 'streaming' | 'done' = 'done') {
  const turn = assistantTurn('live-echo', status)
  turn.blocks = blocks
  return turn
}

/** 方案主判定短句块（带判定依据与思考）。 */
function noteBlock(line: string, reason: string, id: string, thinking: string): AssistantBlock[] {
  return [
    block({
      kind: 'route', text: `${line}\n\n${reason}`,
      participantName: MAIN, participantKind: 'scheme-main', participantId: id
    }),
    block({
      kind: 'reasoning', text: thinking,
      participantName: MAIN, participantKind: 'scheme-main', participantId: id
    })
  ]
}

/**
 * 第二次返工的直播块序（对齐第 968 轮的形状）。
 *
 * @param withEcho 是否包含「返工步骤在成员 begin 前推出的路由行」
 * @return 按事件顺序排列的块
 */
function secondReworkBlocks(withEcho: boolean): AssistantBlock[] {
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: `路由到 ${MAIN}`, participantName: MAIN, participantKind: 'scheme' }),
    block({
      kind: 'route', text: `本轮计划 1/2 · ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`存在严重偏离，交回${DESIGN}`, REASON_1, 'p-note-1', '第一版与分工重复。'),
    block({ kind: 'assistant', text: '第二版：只补玩法规则', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`仍有严重偏离，请${DESIGN}再修复一轮`, REASON_2, 'p-note-2', '第二版仍缺验收标准。')
  ]
  // 返工步骤自己的路由行：在成员 begin 之前推出，沿用前一条方案主结束帧的身份
  if (withEcho) {
    blocks.push(block({
      kind: 'route', text: `存在严重偏离，交回${DESIGN}`,
      participantName: MAIN, participantKind: 'scheme-main', participantId: 'p-note-2'
    }))
  }
  blocks.push(
    block({
      kind: 'route', text: `路由到 ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent', begin: true
    }),
    // 成员再次上场行（同一句机械交回由子包装器再推一次）
    block({
      kind: 'route', text: `存在严重偏离，交回${DESIGN}`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'reasoning', text: '补上验收标准。', participantName: DESIGN, participantId: 'p-design' }),
    block({ kind: 'assistant', text: '第三版：补上验收标准', participantName: DESIGN, participantId: 'p-design' })
  )
  return blocks
}

/**
 * 一轮对话里所有「方案主短句」消息（方案卡，不含开场 / 成员间的机械交接）。
 *
 * @param conversation 对话投影
 * @return 方案主短句消息
 */
function handoffMessages(conversation: MaRoundConversation) {
  return conversation.messages.filter((message) => (
    message.kind === 'handoff' && message.key.startsWith('ma-main-handoff:')
  ))
}

test('第二次返工：返工步骤的路由行不再画成多余的无依据方案卡', () => {
  const conversation = buildMaRoundConversation({ turn: turnOf(secondReworkBlocks(true), 'streaming'), plan: plan() })
  assert.ok(conversation)
  const handoffs = handoffMessages(conversation)
  // 两张真实判定都在，依据都在
  assert.deepEqual(handoffs.map((message) => message.card.answer), [
    `存在严重偏离，交回${DESIGN}\n\n${REASON_1}`,
    `仍有严重偏离，请${DESIGN}再修复一轮\n\n${REASON_2}`
  ])
  // 没有任何一条「只有第一版措辞、没有依据」的方案卡
  assert.equal(
    handoffs.filter((message) => message.card.answer === `存在严重偏离，交回${DESIGN}`).length,
    0,
    '返工步骤自己的路由行不能另起方案卡'
  )
  const members = conversation.messages.filter((message) => message.kind === 'member' && message.title === DESIGN)
  assert.deepEqual(members.map((message) => message.key), [
    'ma-member:ma-plan-echo:1',
    'ma-member:ma-plan-echo:1:v2',
    'ma-member:ma-plan-echo:1:v3'
  ])
})

test('第二次返工的路由行只由成员自己的路由帧带出时，也不补同文机械交接', () => {
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: `路由到 ${MAIN}`, participantName: MAIN, participantKind: 'scheme' }),
    block({
      kind: 'route', text: `本轮计划 1/2 · ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`存在严重偏离，交回${DESIGN}`, REASON_1, 'p-note-1', '第一版与分工重复。'),
    block({ kind: 'assistant', text: '第二版：只补玩法规则', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`仍有严重偏离，请${DESIGN}再修复一轮`, REASON_2, 'p-note-2', '第二版仍缺验收标准。'),
    // 没有 begin 占位、也没有方案主身份的回声帧，只有成员自己这一条机械路由
    block({
      kind: 'route', text: `存在严重偏离，交回${DESIGN}`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'reasoning', text: '补上验收标准。', participantName: DESIGN, participantId: 'p-design' }),
    block({ kind: 'assistant', text: '第三版：补上验收标准', participantName: DESIGN, participantId: 'p-design' })
  ]
  const conversation = buildMaRoundConversation({ turn: turnOf(blocks), plan: plan() })
  assert.ok(conversation)
  // 两张真实判定都在，且没有第三张同文卡（机械交接或方案卡）
  assert.deepEqual(handoffMessages(conversation).map((message) => message.card.answer), [
    `存在严重偏离，交回${DESIGN}\n\n${REASON_1}`,
    `仍有严重偏离，请${DESIGN}再修复一轮\n\n${REASON_2}`
  ])
  assert.equal(
    conversation.messages.filter((message) => message.card.answer === `存在严重偏离，交回${DESIGN}`).length,
    0,
    '成员自己的返工路由行不能另起同文方案卡'
  )
  const members = conversation.messages.filter((message) => message.kind === 'member' && message.title === DESIGN)
  assert.deepEqual(members.map((message) => message.key), [
    'ma-member:ma-plan-echo:1',
    'ma-member:ma-plan-echo:1:v2',
    'ma-member:ma-plan-echo:1:v3'
  ])
  // 返工那一版自己的思考不能被丢掉
  assert.deepEqual(members[2].card.steps.map((step) => step.text), ['补上验收标准。'])
})

test('第一次返工：同文的步骤路由行继续不另起方案卡', () => {
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: `路由到 ${MAIN}`, participantName: MAIN, participantKind: 'scheme' }),
    block({
      kind: 'route', text: `本轮计划 1/2 · ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`存在严重偏离，交回${DESIGN}`, REASON_1, 'p-note-1', '第一版与分工重复。'),
    // 第一次返工的路由行与判定句同文
    block({
      kind: 'route', text: `存在严重偏离，交回${DESIGN}`,
      participantName: MAIN, participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    block({
      kind: 'route', text: `路由到 ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent', begin: true
    }),
    block({ kind: 'assistant', text: '第二版：只补玩法规则', participantName: DESIGN, participantId: 'p-design' })
  ]
  const conversation = buildMaRoundConversation({ turn: turnOf(blocks), plan: plan() })
  assert.ok(conversation)
  const handoffs = handoffMessages(conversation)
  assert.deepEqual(handoffs.map((message) => message.card.answer), [
    `存在严重偏离，交回${DESIGN}\n\n${REASON_1}`
  ])
})

test('真正的第二次判定（中间隔着成员正文）仍然出卡', () => {
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: `路由到 ${MAIN}`, participantName: MAIN, participantKind: 'scheme' }),
    block({
      kind: 'route', text: `本轮计划 1/2 · ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`仍有严重偏离，请${DESIGN}再修复一轮`, REASON_2, 'p-note-1', '第一版与分工重复。'),
    // 成员真的交了一版，方案主随后再次判定同一个短句
    block({ kind: 'assistant', text: '第二版：只补玩法规则', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`存在严重偏离，交回${DESIGN}`, REASON_1, 'p-note-2', '第二版仍跑偏。')
  ]
  const conversation = buildMaRoundConversation({ turn: turnOf(blocks), plan: plan() })
  assert.ok(conversation)
  const answers = handoffMessages(conversation).map((message) => message.card.answer)
  assert.deepEqual(answers, [
    `仍有严重偏离，请${DESIGN}再修复一轮\n\n${REASON_2}`,
    `存在严重偏离，交回${DESIGN}\n\n${REASON_1}`
  ])
})

test('点名别人的交回句不会被当成返工步骤路由行吞掉', () => {
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: `路由到 ${MAIN}`, participantName: MAIN, participantKind: 'scheme' }),
    block({
      kind: 'route', text: `本轮计划 1/2 · ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`仍有严重偏离，请${DESIGN}再修复一轮`, REASON_2, 'p-note-1', '第一版与分工重复。'),
    // 紧后这条点名的是另一个人：不是这一步的返工路由行
    block({
      kind: 'route', text: '存在严重偏离，交回游戏实现',
      participantName: MAIN, participantKind: 'scheme-main', participantId: 'p-note-2'
    })
  ]
  const conversation = buildMaRoundConversation({ turn: turnOf(blocks), plan: plan() })
  assert.ok(conversation)
  const answers = handoffMessages(conversation).map((message) => message.card.answer)
  assert.ok(answers.includes('存在严重偏离，交回游戏实现'), '点名别人的判定要保留')
})

/**
 * 固定助手轮 key，方便断言成员消息 key。
 *
 * @return 轮 key
 */
function blocksTurnKey(): string {
  return 'live-echo'
}

/**
 * 把一轮对话收成「种类 + 第一行正文」方便对顺序。
 *
 * @param conversation 对话投影
 * @return 按投影顺序的摘要
 */
function orderRows(conversation: MaRoundConversation): string[] {
  return conversation.messages.map((message) => {
    const answer = (message.card.answer || '').split('\n')[0]
    return `${message.kind}:${message.title}:${answer}`
  })
}

test('第二次判定留在它评过的那一版之后，开场交回路由不能把它拉回上一句', () => {
  /*
   * 第二次判定落下之后，返工步骤会再带一条开场措辞「存在严重偏离，交回 X」。
   * 这行只能当成员上场路由，不能盖掉已经落下的判定短句，也不能另画一张方案卡。
   * 顺序必须是：第一句判定 → 它后面那次交付 → 第二句判定 → 再下一次交付。
   */
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: `路由到 ${MAIN}`, participantName: MAIN, participantKind: 'scheme' }),
    block({
      kind: 'route', text: `本轮计划 1/2 · ${DESIGN}（game_play_design）`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`存在严重偏离，交回${DESIGN}`, REASON_1, 'p-note-1', '第一版与分工重复。'),
    block({ kind: 'assistant', text: '第二版：已交付完整规则正文', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`仍有严重偏离，请${DESIGN}再修复一轮`, REASON_2, 'p-note-2', '第二版仍缺验收标准。'),
    // 返工步骤自己的路由：说话人是成员，文案仍是开场那句交回
    block({
      kind: 'route', text: `存在严重偏离，交回${DESIGN}`,
      participantName: DESIGN, participantId: 'p-design', participantKind: 'agent'
    }),
    block({ kind: 'assistant', text: '第三版：补齐规则正文', participantName: DESIGN, participantId: 'p-design' }),
    ...noteBlock(`无严重偏离，交给游戏实现`, '规则已经对齐。', 'p-note-3', '可以交给实现。')
  ]
  const live = buildMaRoundConversation({ turn: turnOf(blocks, 'streaming'), plan: plan() })
  const again = buildMaRoundConversation({ turn: turnOf(blocks), plan: plan() })
  assert.ok(live)
  assert.ok(again)
  const expected = [
    `handoff:${MAIN}:先交给${DESIGN}`,
    `member:${DESIGN}:第一版：写了别的模块`,
    `handoff:${MAIN}:存在严重偏离，交回${DESIGN}`,
    `member:${DESIGN}:第二版：已交付完整规则正文`,
    `handoff:${MAIN}:仍有严重偏离，请${DESIGN}再修复一轮`,
    `member:${DESIGN}:第三版：补齐规则正文`,
    `handoff:${MAIN}:无严重偏离，交给游戏实现`
  ]
  assert.deepEqual(orderRows(live), expected, '直播块序与发生顺序一致')
  assert.deepEqual(orderRows(again), expected, '同一份块再投影一次，顺序不变')
  const second = live.messages.find((message) => (message.card.answer || '').startsWith(`仍有严重偏离，请${DESIGN}再修复一轮`))
  assert.equal(second?.card.answer, `仍有严重偏离，请${DESIGN}再修复一轮\n\n${REASON_2}`,
    '第二次判定正文仍是它自己的判定，不改成开场交回文案')
  assert.equal(
    live.messages.filter((message) => message.card.answer === `存在严重偏离，交回${DESIGN}`).length,
    0,
    '开场交回路由不能另画成没有依据的方案卡'
  )
})

test('方案主身份的返工回声同样不能把第二次判定拉回上一句', () => {
  const live = buildMaRoundConversation({ turn: turnOf(secondReworkBlocks(true), 'streaming'), plan: plan() })
  const replayTurn = turnsFromEvents(replayEvents()).find((turn) => turn.role === 'assistant')
  assert.ok(live)
  assert.ok(replayTurn)
  const replay = buildMaRoundConversation({ turn: replayTurn, plan: plan() })
  assert.ok(replay)
  const expected = [
    `handoff:${MAIN}:先交给${DESIGN}`,
    `member:${DESIGN}:第一版：写了别的模块`,
    `handoff:${MAIN}:存在严重偏离，交回${DESIGN}`,
    `member:${DESIGN}:第二版：只补玩法规则`,
    `handoff:${MAIN}:仍有严重偏离，请${DESIGN}再修复一轮`,
    `member:${DESIGN}:第三版：补上验收标准`
  ]
  assert.deepEqual(orderRows(live), expected)
  assert.deepEqual(orderRows(replay), expected, '刷新回放与直播同一条顺序')
})

test('直播块与回放事件：同一轮消息 key / 顺序一致', () => {
  const live = buildMaRoundConversation({ turn: turnOf(secondReworkBlocks(true)), plan: plan() })
  assert.ok(live)
  const replay = turnsFromEvents(replayEvents())
  const replayTurn = replay.find((turn) => turn.role === 'assistant')
  assert.ok(replayTurn)
  const fromEvents = buildMaRoundConversation({ turn: replayTurn, plan: plan() })
  assert.ok(fromEvents)
  assert.deepEqual(
    fromEvents.messages.map((message) => message.key),
    live.messages.map((message) => message.key)
  )
  assert.deepEqual(
    fromEvents.messages.filter((message) => message.key.startsWith('ma-main-handoff:'))
      .map((message) => message.card.answer),
    live.messages.filter((message) => message.key.startsWith('ma-main-handoff:'))
      .map((message) => message.card.answer)
  )
})

/**
 * 回放事件：与 {@link secondReworkBlocks} 同一轮形状。
 *
 * @return 按 seq 排列的事件
 */
function replayEvents(): TrialEvent[] {
  let seq = 0
  const event = (eventType: string, contentText: string, id: number): TrialEvent => {
    seq += 1
    return { id, sessionId: 1, seq, eventType, contentText }
  }
  let id = 0
  const nextId = () => {
    id += 1
    return id
  }
  const participant = (payload: Record<string, unknown>) => JSON.stringify(payload)
  return [
    event('participant', participant({
      id: 'p-scheme', name: MAIN, kind: 'scheme', begin: true, depth: 0
    }), nextId()),
    event('participant', participant({
      id: 'p-design', name: DESIGN, kind: 'agent', routeKey: 'game_play_design', begin: true, depth: 1
    }), nextId()),
    event('route', `本轮计划 1/2 · ${DESIGN}（game_play_design）`, nextId()),
    event('assistant', '第一版：写了别的模块', nextId()),
    // 判定短句：身份 → 短句 → 判定思考（与直播出站同序）
    event('participant', participant({
      id: 'p-note-1', name: MAIN, kind: 'scheme-main', begin: true, depth: 0
    }), nextId()),
    event('route', `存在严重偏离，交回${DESIGN}\n\n${REASON_1}`, nextId()),
    event('reasoning', '第一版与分工重复。', nextId()),
    // 成员再次上场：回放里他的内容行带自己的身份帧
    event('participant', participant({
      id: 'p-design', name: DESIGN, kind: 'agent', routeKey: 'game_play_design', begin: false, depth: 1
    }), nextId()),
    event('assistant', '第二版：只补玩法规则', nextId()),
    event('participant', participant({
      id: 'p-note-2', name: MAIN, kind: 'scheme-main', begin: true, depth: 0
    }), nextId()),
    event('route', `仍有严重偏离，请${DESIGN}再修复一轮\n\n${REASON_2}`, nextId()),
    event('reasoning', '第二版仍缺验收标准。', nextId()),
    // 返工步骤自己的路由行：前一条身份仍是方案主
    event('route', `存在严重偏离，交回${DESIGN}`, nextId()),
    // 成员再次上场：begin 之后是自己的上场行与正文
    event('participant', participant({
      id: 'p-design', name: DESIGN, kind: 'agent', routeKey: 'game_play_design', begin: true, depth: 1
    }), nextId()),
    event('route', `存在严重偏离，交回${DESIGN}`, nextId()),
    event('reasoning', '补上验收标准。', nextId()),
    event('assistant', '第三版：补上验收标准', nextId())
  ]
}
