/**
 * 对齐判定短句（「无严重偏离，交给 X」）的落点：只按这一次实际交卷的位置排。
 * 所属域：runtime（前端展示）。
 *
 * 覆盖：
 * 1) 后来的对齐判定留在这一次交卷之后、它要交给的那一次上场之前，不回到接收方第一次上场前；
 * 2) 第一次对齐判定仍在交卷方之后、接收方第一次上场之前；
 * 3) 两次真实判定都保留，同文重复帧仍只画一张；
 * 4) 机械交接的有无与改前一致（显示位置与「要不要藏机械交接」分开）；
 * 5) 锚点成员没画出来时，兜底也按这一次交卷的位置插；
 * 6) 两路并行时这句不换线路；
 * 7) 直播追加的块与刷新回放的块投影出同一顺序。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-round-aligned-note-anchor.test.ts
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

/** 方案主判定短句（scheme-main 独立身份） */
function mainRoute(text: string, id: string): AssistantBlock {
  return block({
    kind: 'route', text, participantName: '测试方案', participantKind: 'scheme-main', participantId: id
  })
}

/** 方案主判定思考：与短句同一参与者 id */
function mainThink(text: string, id: string): AssistantBlock {
  return block({
    kind: 'reasoning', text, participantName: '测试方案', participantKind: 'scheme-main', participantId: id
  })
}

/**
 * 一轮「玩法设计交卷 → 检查不通过 → 文稿起草修复 → 再次对齐交给同一道检查」的计划。
 *
 * @return 计划视图
 */
function reworkPlan(): TrialPlanView {
  return {
    planId: 'ma-plan-aligned',
    state: 'DONE',
    version: 2,
    summary: '计划共 3 步 · 已完成',
    dependencyDispatch: true,
    members: [
      { key: 'play_design', title: '玩法设计', role: 'WORK', dependsOn: [] },
      { key: 'copy_draft', title: '文稿起草', role: 'WORK', dependsOn: [] },
      { key: 'play_check', title: '玩法检查', role: 'GATE', dependsOn: ['play_design', 'copy_draft'] }
    ],
    steps: [
      { seq: 1, title: '玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: '文稿起草', detail: '按缺口补齐文稿' },
      { seq: 3, title: '玩法检查', detail: '验收交付' }
    ],
    stepStates: { play_design: 'DONE', copy_draft: 'DONE', play_check: 'DONE' },
    cursor: { stepIndex: 3, currentKey: 'play_check', round: 1, state: 'DONE' }
  }
}

/**
 * 同一份事件顺序的块：第一次对齐判定、检查不通过、修复后又一次对齐判定、复检。
 *
 * @return 按事件顺序排列的块
 */
function reworkBlocks(): AssistantBlock[] {
  return [
    block({ kind: 'route', text: '路由到 测试方案', participantName: '测试方案', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/3 · 玩法设计（play_design）', participantName: '玩法设计' }),
    block({ kind: 'assistant', text: '玩法方案：3×3 棋盘', participantName: '玩法设计' }),
    // 第一次对齐判定：交给还没上场的检查
    mainRoute('无严重偏离，交给玩法检查', 'p-main-1'),
    mainThink('玩法稿结构完整，可以交检查。', 'p-main-1'),
    block({ kind: 'route', text: '本轮计划 3/3 · 玩法检查（play_check）', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: '不通过：规则正文存在 6 处硬缺口', participantName: '玩法检查' }),
    // 检查打回：文稿起草按缺口修复（它这一版是首次上场）
    block({ kind: 'route', text: '未通过检查，交回文稿起草', participantName: '文稿起草' }),
    block({ kind: 'assistant', text: '文稿 v2：补齐规则正文', participantName: '文稿起草' }),
    // 第二次对齐判定：同一位检查，但它已经上场过
    mainRoute('无严重偏离，交给玩法检查', 'p-main-2'),
    mainThink('文稿已按缺口补齐，交回复检。', 'p-main-2'),
    // 修复完成后回同一道检查复检
    block({ kind: 'route', text: '修复完成，交给玩法检查复检', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: '通过：缺口已补齐', participantName: '玩法检查' })
  ]
}

/** 造一轮已完成的助手消息 */
function turnOf(blocks: AssistantBlock[]): ChatTurn {
  return {
    key: 'a-aligned',
    role: 'assistant',
    text: '',
    blocks,
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

/** 某一位成员的第 n 条署名消息下标（从 0 开始） */
function memberAt(messages: { kind: string; title: string }[], title: string, nth = 0): number {
  let seen = -1
  for (let i = 0; i < messages.length; i += 1) {
    if (messages[i].kind === 'member' && messages[i].title === title) {
      seen += 1
      if (seen === nth) {
        return i
      }
    }
  }
  return -1
}

test('后来的对齐判定留在这一次交卷之后、它要交给的那一次上场之前', () => {
  const round = buildMaRoundConversation({ turn: turnOf(reworkBlocks()), plan: reworkPlan() })
  assert.ok(round)
  const rows = round.messages.map((message) => `${message.kind}:${message.title}:${message.card.answer || ''}`)
  const notes = round.messages
    .map((message, index) => ({ message, index }))
    .filter((item) => item.message.kind === 'handoff' && item.message.card.answer === '无严重偏离，交给玩法检查')
  assert.equal(notes.length, 2, '两次真实判定都要保留：' + rows.join(' | '))

  const designAt = memberAt(round.messages, '玩法设计')
  const draftAt = memberAt(round.messages, '文稿起草')
  const checkFirstAt = memberAt(round.messages, '玩法检查', 0)
  const checkLastAt = memberAt(round.messages, '玩法检查', 1)
  assert.ok(designAt >= 0 && draftAt >= 0 && checkFirstAt >= 0 && checkLastAt >= 0)

  // 第一次判定：交卷方之后、接收方第一次上场之前
  assert.ok(designAt < notes[0].index && notes[0].index < checkFirstAt,
    '第一次判定不能被挪走：' + rows.join(' | '))
  // 第二次判定：这一次交卷之后、它要交给的那一次上场之前，不回接收方第一次上场前
  assert.ok(notes[1].index > draftAt, '后来的判定要留在这一次交卷之后：' + rows.join(' | '))
  assert.ok(notes[1].index < checkLastAt, '后来的判定要在它要交给的那一次上场之前：' + rows.join(' | '))
  assert.ok(notes[1].index > checkFirstAt, '后来的判定不能回到接收方第一次上场之前：' + rows.join(' | '))
})

test('两次判定的思考各挂各的，同文重复帧仍只画一张', () => {
  const blocks = reworkBlocks()
  // 同一句判定紧跟着又来一次（直播重复帧）：没有成员内容隔开时只留一张
  const withDup: AssistantBlock[] = []
  for (const item of blocks) {
    withDup.push(item)
    if (item.kind === 'route' && item.participantId === 'p-main-1') {
      withDup.push(mainRoute('无严重偏离，交给玩法检查', 'p-main-1'))
    }
  }
  const round = buildMaRoundConversation({ turn: turnOf(withDup), plan: reworkPlan() })
  assert.ok(round)
  const notes = round.messages.filter((message) => message.kind === 'handoff'
    && message.card.answer === '无严重偏离，交给玩法检查')
  assert.equal(notes.length, 2, '同文重复帧不另起一张，第二次真实判定仍保留')
  assert.ok(notes[0].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('玩法稿结构完整')), '第一次判定的思考挂在第一条')
  assert.ok(notes[1].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('文稿已按缺口补齐')), '第二次判定的思考挂在第二条')
})

test('机械交接的有无与改前一致：显示位置换了，复检句仍然在', () => {
  const round = buildMaRoundConversation({ turn: turnOf(reworkBlocks()), plan: reworkPlan() })
  assert.ok(round)
  const handoffs = round.messages
    .filter((message) => message.kind === 'handoff')
    .map((message) => (message.card.answer || '').split('\n')[0])
  assert.ok(handoffs.includes('修复完成，交给玩法检查复检'),
    '对齐判定换了落点，也不能少掉这条机械复检句：' + handoffs.join(' | '))
  // 对齐判定已经署过话的地方不再补「已完成，交给…」这类同义机械句
  assert.ok(!handoffs.some((text) => text.includes('已完成，交给玩法检查')), handoffs.join(' | '))
})

test('直播、跑完不刷新、刷新回放：同一份块投影出的位置一致', () => {
  const first = buildMaRoundConversation({ turn: turnOf(reworkBlocks()), plan: reworkPlan() })
  const again = buildMaRoundConversation({ turn: turnOf(reworkBlocks()), plan: reworkPlan() })
  assert.ok(first && again)
  assert.deepEqual(again.messages.map((message) => message.key),
    first.messages.map((message) => message.key))
})

test('锚点那一版没画出来时，兜底也按这一次交卷的位置插，不回接收方第一次上场前', () => {
  /*
   * 锚点成员这一访次只剩一条选项回执：卡头是空的，整张卡按原口径跳过。
   * 兜底插入不能因此退回「接收方第一次上场之前」，否则后来的判定又被拉回第一张旁边。
   */
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 测试方案', participantName: '测试方案', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/3 · 玩法设计（play_design）', participantName: '玩法设计' }),
    block({ kind: 'assistant', text: '玩法方案：3×3 棋盘', participantName: '玩法设计' }),
    mainRoute('无严重偏离，交给玩法检查', 'p-main-1'),
    block({ kind: 'route', text: '本轮计划 3/3 · 玩法检查（play_check）', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: '不通过：规则正文存在 6 处硬缺口', participantName: '玩法检查' }),
    block({ kind: 'route', text: '未通过检查，交回文稿起草', participantName: '文稿起草' }),
    block({ kind: 'assistant', text: '文稿 v1：补齐规则正文', participantName: '文稿起草' }),
    // 又一轮交回：这一版只到了一条空选项回执，正文没来，卡头是空的
    block({ kind: 'route', text: '未通过检查，交回文稿起草', participantName: '文稿起草' }),
    block({
      kind: 'choice',
      text: '',
      participantName: '文稿起草',
      choice: { question: '还需要补充吗？', options: [], reply: '', waiting: false }
    }),
    mainRoute('无严重偏离，交给玩法检查', 'p-main-2'),
    block({ kind: 'route', text: '修复完成，交给玩法检查复检', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: '通过：缺口已补齐', participantName: '玩法检查' })
  ]
  const round = buildMaRoundConversation({ turn: turnOf(blocks), plan: reworkPlan() })
  assert.ok(round)
  const rows = round.messages.map((message) => `${message.kind}:${message.title}:${message.card.answer || ''}`)
  const notes = round.messages
    .map((message, index) => ({ message, index }))
    .filter((item) => item.message.kind === 'handoff' && item.message.card.answer === '无严重偏离，交给玩法检查')
  assert.equal(notes.length, 2, '两次真实判定都要保留：' + rows.join(' | '))
  const draftAt = memberAt(round.messages, '文稿起草')
  const checkFirstAt = memberAt(round.messages, '玩法检查', 0)
  const checkLastAt = memberAt(round.messages, '玩法检查', 1)
  assert.ok(draftAt >= 0 && checkFirstAt >= 0 && checkLastAt >= 0, rows.join(' | '))
  assert.ok(notes[1].index > draftAt, '兜底也排在这一位交卷之后：' + rows.join(' | '))
  assert.ok(notes[1].index > checkFirstAt, '兜底不回接收方第一次上场之前：' + rows.join(' | '))
  assert.ok(notes[1].index < checkLastAt, '兜底仍排在它要交给的那一次上场之前：' + rows.join(' | '))
})

test('两路并行时，这句判定仍留在它原来的线路', () => {
  /*
   * 玩法设计 → 玩法检查（线路 1）与文稿起草 → 文案审核（线路 2）互不依赖。
   * 第二次「无严重偏离，交给玩法检查」落到这一次交卷方（玩法设计）身上后，
   * 不能因为接收方在另一侧就被换到别的线路块。
   */
  const plan: TrialPlanView = {
    planId: 'ma-plan-two-lanes',
    state: 'DONE',
    version: 2,
    summary: '计划共 4 步 · 已完成',
    dependencyDispatch: true,
    members: [
      { key: 'play_design', title: '玩法设计', role: 'WORK', dependsOn: [] },
      { key: 'play_check', title: '玩法检查', role: 'GATE', dependsOn: ['play_design'] },
      { key: 'copy_draft', title: '文稿起草', role: 'WORK', dependsOn: [] },
      { key: 'copy_review', title: '文案审核', role: 'WORK', dependsOn: ['copy_draft'] }
    ],
    steps: [
      { seq: 1, title: '玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: '玩法检查', detail: '验收玩法交付' },
      { seq: 3, title: '文稿起草', detail: '写活动宣传稿' },
      { seq: 4, title: '文案审核', detail: '审核宣传稿' }
    ],
    stepStates: {
      play_design: 'DONE', play_check: 'DONE', copy_draft: 'DONE', copy_review: 'DONE'
    },
    cursor: { stepIndex: 4, currentKey: 'copy_review', round: 1, state: 'DONE' }
  }
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 测试方案', participantName: '测试方案', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/4 · 玩法设计（play_design）', participantName: '玩法设计' }),
    block({ kind: 'assistant', text: '玩法 v1：3×3 棋盘', participantName: '玩法设计' }),
    mainRoute('无严重偏离，交给玩法检查', 'p-main-1'),
    block({ kind: 'route', text: '本轮计划 2/4 · 玩法检查（play_check）', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: '不通过：规则正文存在 6 处硬缺口', participantName: '玩法检查' }),
    // 另一条线路同时开跑：它的判定与交接都留在自己那一路
    block({ kind: 'route', text: '本轮计划 3/4 · 文稿起草（copy_draft）', participantName: '文稿起草' }),
    block({ kind: 'assistant', text: '文稿 v1：活动稿', participantName: '文稿起草' }),
    mainRoute('无严重偏离，交给文案审核', 'p-main-copy'),
    block({ kind: 'route', text: '本轮计划 4/4 · 文案审核（copy_review）', participantName: '文案审核' }),
    block({ kind: 'assistant', text: '通过：文案可用', participantName: '文案审核' }),
    // 玩法这条线回修：交回玩法设计，交卷后又一次对齐交给同一道检查
    block({ kind: 'route', text: '未通过检查，交回玩法设计', participantName: '玩法设计' }),
    block({ kind: 'assistant', text: '玩法 v2：补齐规则正文', participantName: '玩法设计' }),
    mainRoute('无严重偏离，交给玩法检查', 'p-main-2'),
    mainThink('玩法稿已补缺口，交回复检。', 'p-main-2'),
    block({ kind: 'route', text: '修复完成，交给玩法检查复检', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: '通过：缺口已补齐', participantName: '玩法检查' })
  ]
  const round = buildMaRoundConversation({ turn: turnOf(blocks), plan })
  assert.ok(round)
  assert.equal(round.parallel, true, '这份计划确实是两条并行线路')
  const notes = round.messages
    .map((message, index) => ({ message, index }))
    .filter((item) => item.message.kind === 'handoff' && item.message.card.answer === '无严重偏离，交给玩法检查')
  assert.equal(notes.length, 2)
  const laneOfPlay = round.sections?.find((section) => section.lane?.index === 0)
  assert.ok(laneOfPlay, '线路 1 的块要存在')
  const titles = laneOfPlay!.messages.map((message) => `${message.kind}:${message.title}:${message.card.answer || ''}`)
  const designAt = laneOfPlay!.messages.findIndex((message) => message.kind === 'member'
    && message.title === '玩法设计' && (message.card.answer || '').includes('玩法 v2'))
  const noteAt = laneOfPlay!.messages
    .map((message, index) => ({ message, index }))
    .filter((item) => item.message.kind === 'handoff' && item.message.card.answer === '无严重偏离，交给玩法检查')
    .pop()?.index ?? -1
  const checkLastAt = laneOfPlay!.messages
    .map((message, index) => ({ message, index }))
    .filter((item) => item.message.kind === 'member' && item.message.title === '玩法检查')
    .pop()
  assert.ok(designAt >= 0 && noteAt >= 0 && checkLastAt, titles.join(' | '))
  assert.ok(designAt < noteAt && noteAt < checkLastAt!.index,
    '第二次判定仍夹在这一条线路的交卷与复检之间：' + titles.join(' | '))
  assert.ok(!round.sections?.some((section) => section.lane?.index === 1
    && section.messages.some((message) => message.card.answer === '无严重偏离，交给玩法检查'
      && (message.card.steps || []).some((step) => step.text.includes('玩法稿已补缺口')))),
  '不能把这句判定换到另一条线路块')
})

test('直播里逐帧追加的同一份内容，与刷新回放投影出同一顺序', () => {
  /*
   * 直播的块是 appendRoute / appendText 一帧一帧追加出来的；刷新回放读的是落库块。
   * 两者块序相同，投影必须给出同一个顺序，判定短句不会因为「直播多一段思考帧」换位置。
   */
  const live = liveTurn('a-aligned-live', 'streaming')
  appendRoute(live, '路由到 测试方案', 'p-scheme', '测试方案', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '本轮计划 1/3 · 玩法设计（play_design）', 'p-design', '玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '玩法方案：3×3 棋盘', 'p-design', '玩法设计')
  appendRoute(live, '无严重偏离，交给玩法检查', 'p-main-1', '测试方案', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'reasoning', '玩法稿结构完整，可以交检查。', 'p-main-1', '测试方案', undefined, {
    participantKind: 'scheme-main'
  })
  appendRoute(live, '本轮计划 3/3 · 玩法检查（play_check）', 'p-check', '玩法检查', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '不通过：规则正文存在 6 处硬缺口', 'p-check', '玩法检查')
  appendRoute(live, '未通过检查，交回文稿起草', 'p-draft', '文稿起草', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '文稿 v2：补齐规则正文', 'p-draft', '文稿起草')
  appendRoute(live, '无严重偏离，交给玩法检查', 'p-main-2', '测试方案', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'reasoning', '文稿已按缺口补齐，交回复检。', 'p-main-2', '测试方案', undefined, {
    participantKind: 'scheme-main'
  })
  appendRoute(live, '修复完成，交给玩法检查复检', 'p-check', '玩法检查', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '通过：缺口已补齐', 'p-check', '玩法检查')

  const liveRound = buildMaRoundConversation({ turn: live, plan: reworkPlan() })
  const replayRound = buildMaRoundConversation({ turn: turnOf(reworkBlocks()), plan: reworkPlan() })
  assert.ok(liveRound && replayRound)
  const orderOf = (round: { messages: { kind: string; title: string; card: { answer?: string } }[] }) =>
    round.messages.map((message) => `${message.kind}:${message.title}:${message.card.answer || ''}`)
  assert.deepEqual(orderOf(liveRound), orderOf(replayRound), '直播与刷新回放必须同一顺序')
  const draftAt = memberAt(liveRound.messages, '文稿起草')
  const noteAt = liveRound.messages
    .map((message, index) => ({ message, index }))
    .filter((item) => item.message.kind === 'handoff' && item.message.card.answer === '无严重偏离，交给玩法检查')
    .pop()?.index ?? -1
  const checkLastAt = liveRound.messages
    .map((message, index) => ({ message, index }))
    .filter((item) => item.message.kind === 'member' && item.message.title === '玩法检查')
    .pop()?.index ?? -1
  assert.ok(noteAt > draftAt && noteAt < checkLastAt, '直播里也排在这一位交卷之后、复检之前')
})
