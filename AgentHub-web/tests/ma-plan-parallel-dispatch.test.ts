/**
 * 本轮计划按依赖并行派工的前端投影单测。所属域：runtime（前端展示）。
 *
 * <p>覆盖验收点：
 * <ol>
 *   <li>计划卡按 dependsOn 拆成两条线路并上下分块，同一路内串行；</li>
 *   <li>标题只留轮次与状态，不再用「第 n/m 步」一条龙光标；</li>
 *   <li>同一时刻多位成员 RUNNING 时，中栏投影不吞另一路；</li>
 *   <li>中栏方案段按路分块：成员卡只进自己那块，同路交接跟着进该路线路，</li>
 *   <li>开场 / 跨路交接 / 整轮停等 / 收口留在主轴；</li>
 *   <li>成员交接只认直接前置，不拿数组里的下一位当交接对象；</li>
 *   <li>刷新回放保留 dependsOn 与 stepStates，直播与回放的分块结构一致。</li>
 * </ol>
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-plan-parallel-dispatch.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import type { AssistantBlock, ChatTurn, TrialEvent, TrialPlanView } from '../src/types/runtime.ts'
import { turnsFromEvents, upsertPlan } from '../src/components/runtime/trialMessages.ts'
import {
  planDisplayState,
  planLanesOf,
  planRoundTitle,
  planStepSettled,
  planStepWaitTitles
} from '../src/components/runtime/planLanes.ts'
import { buildMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'
import type { MaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'
import { buildChatRows } from '../src/components/runtime/chatRowModel.ts'

/** 前端工程根目录：源码契约断言读同一份仓内文件。 */
const WEB_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..')

/**
 * 读仓内源文件文本。
 *
 * @param rel 相对 AgentHub-web 的路径
 * @return 文件全文
 */
function readSrc(rel: string): string {
  return readFileSync(join(WEB_ROOT, rel), 'utf8')
}

const PLAN_ID = 'ma-9-0-root-parallel'

/** 构造一条落库事件；只填用例关心的字段。 */
function event(seq: number, eventType: string, contentText: string, summary = ''): TrialEvent {
  return { id: seq, sessionId: 880, seq, eventType, contentText, summary }
}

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
 * 两路互不依赖的计划：文稿起草→文案审核；玩法设计→游戏实现。
 *
 * @param stepStates 成员最近状态（由 STEP 事件合并，可直接构造）
 * @return 计划视图
 */
function parallelPlan(stepStates: Record<string, string> = {}): TrialPlanView {
  return {
    planId: PLAN_ID,
    version: 1,
    state: 'EXECUTING',
    summary: '本轮计划 · 第 1 轮 · 执行中',
    dependencyDispatch: true,
    members: [
      { key: 'draft', title: '文稿起草', role: 'WORK', task: '写活动宣传文案', dependsOn: [] },
      { key: 'game_design', title: '玩法设计', role: 'WORK', task: '设计井字棋玩法', dependsOn: [] },
      { key: 'copy_review', title: '文案审核', role: 'WORK', task: '审核宣传文案', dependsOn: ['draft'] },
      { key: 'game_implement', title: '游戏实现', role: 'WORK', task: '实现井字棋', dependsOn: ['game_design'] }
    ],
    steps: [
      { seq: 1, title: '文稿起草', detail: '' },
      { seq: 2, title: '玩法设计', detail: '' },
      { seq: 3, title: '文案审核', detail: '' },
      { seq: 4, title: '游戏实现', detail: '' }
    ],
    stepStates,
    cursor: { stepIndex: 2, currentKey: 'game_design', round: 1, state: 'EXECUTING' }
  }
}

/** 只带方案身份与计划块的助手轮；成员状态由计划里的 stepStates 提供。 */
function parallelTurn(): ChatTurn {
  return {
    key: 'a-parallel',
    role: 'assistant',
    text: '',
    blocks: [
      { kind: 'route', text: '路由到 测试方案', participantKind: 'scheme', participantName: '测试方案' },
      { kind: 'plan', text: '本轮计划', plan: parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' }) }
    ],
    phase: 'answering',
    status: 'streaming',
    startTime: 0
  }
}

test('计划卡按 dependsOn 拆成两条线路并上下分块，同一路内串行', () => {
  const lanes = planLanesOf(parallelPlan())
  assert.equal(lanes.length, 2, '两路互不依赖，应并排成两条线')
  assert.deepEqual(lanes[0].steps.map((step) => step.title), ['文稿起草', '文案审核'])
  assert.deepEqual(lanes[1].steps.map((step) => step.title), ['玩法设计', '游戏实现'])
  assert.deepEqual(lanes[0].steps[1].dependsOnTitles, ['文稿起草'], '同路内要标出在等谁')
  assert.deepEqual(lanes[1].steps[1].dependsOnTitles, ['玩法设计'])
})

test('单线任务不会被无故拆成两路', () => {
  const plan = parallelPlan()
  plan.members = [
    { key: 'game_design', title: '玩法设计', role: 'WORK', task: '', dependsOn: [] },
    { key: 'game_implement', title: '游戏实现', role: 'WORK', task: '', dependsOn: ['game_design'] }
  ]
  assert.equal(planLanesOf(plan).length, 1, '只做井字棋时仍是一条线')
})

test('旧会话没有依赖派工标记：回放仍按当时的一条队，不改画成多路', () => {
  const plan = parallelPlan()
  plan.dependencyDispatch = false
  const lanes = planLanesOf(plan)
  assert.equal(lanes.length, 1, '旧记录不能按今天的 dependsOn 改画多路')
  assert.deepEqual(lanes[0].steps.map((step) => step.seq), [1, 2, 3, 4],
    '旧记录仍按当时落库的步骤顺序回放')
})

test('旧计划回放不拿今天的 stepStates 改写历史：仍只有一个当前步', () => {
  const plan = parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' })
  plan.dependencyDispatch = false
  plan.cursor = { stepIndex: 2, currentKey: 'game_design', round: 1, state: 'EXECUTING' }
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(round)
  assert.equal(round.progress.filter((step) => step.state === 'current').length, 1,
    '旧记录仍按当时的光标只画一个当前步')
})

test('计划卡标题只留轮次与状态，不再出现「第 n/m 步」', () => {
  const title = planRoundTitle(parallelPlan(), '执行中')
  assert.equal(title, '第 1 轮 · 执行中')
  assert.doesNotMatch(title, /第\s*\d+\s*\/\s*\d+\s*步/)
})

test('同一时刻两位 RUNNING：中栏两张成员卡都在跑，不被唯一光标吞掉', () => {
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan: parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' }) })
  assert.ok(round)
  const members = round.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title), ['文稿起草', '玩法设计'],
    '两路第一位都应上场，不能只出数组第一位')
  members.forEach((message) => {
    assert.equal(message.card.pending, true, `${message.title} 应仍在跑`)
    assert.equal(message.streaming, true, `${message.title} 的正文应继续跟滚`)
  })
  assert.equal(round.progress.filter((step) => step.state === 'current').length, 2,
    '进度行允许两位同时是 current')
})

test('开场交接一次点名两位并行成员，不假装还在走一条队', () => {
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan: parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' }) })
  const opening = round?.messages.find((message) => message.head === true)
  assert.ok(opening, '应有方案头开场交接')
  assert.equal(opening.card.answer, '先交给文稿起草 与 玩法设计')
})

test('开场遇到询问 / 闸门屏障只点第一位，不把屏障与普通执行说成同时开跑', () => {
  const plan = parallelPlan({ ask_language: 'RUNNING' })
  plan.members = [
    { key: 'ask_language', title: '询问实现语言', role: 'WORK', task: '确认语言', dependsOn: [], barrier: true },
    { key: 'draft', title: '文稿起草', role: 'WORK', task: '写活动宣传文案', dependsOn: [] },
    { key: 'game_design', title: '玩法设计', role: 'WORK', task: '设计井字棋玩法', dependsOn: [] }
  ]
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  const opening = round?.messages.find((message) => message.head === true)
  assert.ok(opening, '应有方案头开场交接')
  assert.equal(opening.card.answer, '先交给询问实现语言',
    '屏障一次只派一位，开场不能把两路普通成员也报成同时上场')
})

test('A 结束后只派依赖 A 的人；B 未结束前 C 不上场，交接不拿数组下一位凑数', () => {
  /*
   * 事件顺序按真实完成时序：文稿起草已完成，文案审核已开跑，玩法设计仍在跑；
   * 游戏实现（依赖玩法设计）还没上场。计划数组里文案审核排在游戏实现之前，
   * 旧逻辑会把「游戏实现」当成文案审核的下一位，这里必须按 dependsOn 断开。
   */
  const plan = parallelPlan({ draft: 'DONE', copy_review: 'RUNNING', game_design: 'RUNNING' })
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(round)

  const titles = round.messages.filter((message) => message.kind === 'member').map((message) => message.title)
  assert.ok(titles.includes('文案审核'), '依赖已满足的文案审核应上场')
  assert.ok(titles.includes('玩法设计'), '另一路仍在跑，不能被吞')
  assert.ok(!titles.includes('游戏实现'), '依赖未满足的游戏实现不得提前上场')

  const handoffs = round.messages.filter((message) => message.kind === 'handoff' && message.head !== true)
  const toReview = handoffs.find((message) => message.card.answer.includes('文案审核'))
  assert.ok(toReview, '文案审核上场应有交接')
  assert.equal(toReview.card.answer, '文稿起草已完成，交给文案审核',
    '交接对象只能是直接前置，不能是数组里的下一位')
  assert.ok(!handoffs.some((message) => message.card.answer.includes('玩法设计已完成，交给文案审核')),
    '另一路未完成，不能编造交接')
})

test('并行计划不再用 cursor 推断成员状态：未上场成员不标完成、不生成幽灵交接', () => {
  /*
   * 手测现场（826 / 830 中间快照）：光标已经偏后，但「游戏体验检查」还没 STEP。
   * 旧逻辑用 cursor.stepIndex > seq 把实现 / 检查提前标成已完成，
   * 还凭空拼出「游戏实现已完成，交给游戏体验检查」。并行计划只认自己的 STEP。
   */
  const plan = parallelPlan({
    draft: 'DONE',
    game_design: 'DONE',
    game_implement: 'FAILED'
  })
  plan.members = [
    { key: 'draft', title: '文稿起草', role: 'WORK', task: '写活动宣传文案', dependsOn: [] },
    { key: 'game_design', title: '玩法设计', role: 'WORK', task: '设计井字棋玩法', dependsOn: [] },
    { key: 'copy_review', title: '文案审核', role: 'WORK', task: '审核宣传文案', dependsOn: ['draft'] },
    { key: 'game_implement', title: '游戏实现', role: 'WORK', task: '实现井字棋', dependsOn: ['game_design'] },
    { key: 'game_check', title: '游戏体验检查', role: 'GATE', task: '检查体验', dependsOn: ['game_implement'] }
  ]
  plan.steps = plan.members.map((member, index) => ({ seq: index + 1, title: member.title, detail: '' }))
  // 光标仍停在较后位置：检查没有 STEP，不能被它带成已完成
  plan.cursor = { stepIndex: 5, currentKey: 'game_check', round: 1, state: 'EXECUTING' }

  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(round)

  const memberTitles = round.messages.filter((message) => message.kind === 'member').map((message) => message.title)
  assert.ok(!memberTitles.includes('游戏体验检查'), '没有 STEP、没有成员卡的检查不得提前上场')
  const ghost = round.messages.find((message) =>
    message.kind === 'handoff' && message.card.answer.includes('游戏体验检查'))
  assert.equal(ghost, undefined, '检查从未上场，不得生成「实现→检查」幽灵交接')

  const progress = new Map(round.progress.map((step) => [step.title, step.state]))
  assert.equal(progress.get('游戏实现'), 'error', '实现有 FAILED STEP：中栏记失败')
  assert.equal(progress.get('游戏体验检查'), 'pending', '检查没有 STEP：仍是等待')
  assert.equal(progress.get('文案审核'), 'pending', '光标偏后也不能把未上场的审核标成已完成')

  // 计划卡同口径：没有自己 STEP 的成员不得显示已收口
  const checkStep = planLanesOf(plan).flatMap((lane) => lane.steps)
    .find((step) => step.title === '游戏体验检查')
  assert.ok(checkStep)
  assert.equal(planStepSettled(plan, checkStep), false)
})

test('两路计划卡上下分块、块内从 1 单独编号，不再左右并排', () => {
  const lanes = planLanesOf(parallelPlan({ draft: 'DONE', copy_review: 'DONE', game_design: 'DONE', game_implement: 'DONE' }))
  assert.equal(lanes.length, 2)
  // 每条线路的步骤在计划里仍有全局 seq；计划卡按块内下标从 1 单独编号
  assert.deepEqual(lanes[0].steps.map((step, index) => index + 1), [1, 2], '线路 1 应从 1 编到 2')
  assert.deepEqual(lanes[1].steps.map((step, index) => index + 1), [1, 2], '线路 2 也要从 1 重新开始')

  const planCard = readSrc('src/components/runtime/PlanCard.vue')
  assert.match(planCard, /displaySeq\(step, stepIndex\)/, '序号必须按块内下标渲染，不能跨线 1 到 5')
  assert.match(planCard, /v-if="multiLane" class="plan-lane-label"/, '只有多路才加「线路 n」块标题')
  const multiLaneStyle = /\.plan-steps\.is-multi-lane\s*\{([^}]*)\}/s.exec(planCard)
  assert.ok(multiLaneStyle, '应有 is-multi-lane 样式块')
  assert.match(multiLaneStyle[1], /flex-direction:\s*column/, '两路必须上下分块，不能左右并排')
  assert.doesNotMatch(multiLaneStyle[1], /overflow-x:\s*auto/, '上下分块不需要横向滚动')
})

test('全部成员收口后整卡为「已完成」，完成步骤不再挂执行中 / 等待', () => {
  const allDone = {
    draft: 'DONE',
    copy_review: 'DONE',
    game_design: 'DONE',
    game_implement: 'DONE'
  }
  // 状态帧可能还没到：plan.state 仍是 EXECUTING，但成员 STEP 已全部 DONE
  const plan = parallelPlan(allDone)
  assert.equal(planDisplayState(plan), 'DONE', '全员 DONE 时计划卡必须收成已完成')

  const steps = planLanesOf(plan).flatMap((lane) => lane.steps)
  steps.forEach((step) => {
    assert.equal(planStepSettled(plan, step), true, `${step.title} 应已收口`)
    assert.deepEqual(planStepWaitTitles(plan, step), [], `${step.title} 已完成后不能再显示「等待」`)
  })

  const planCard = readSrc('src/components/runtime/PlanCard.vue')
  assert.match(planCard, /planDisplayState\(props\.plan\)/, '计划卡标签与标题必须读展示状态')
  assert.match(planCard, /planStepWaitTitles\(props\.plan, step\)/, '等待标签必须按依赖是否完成过滤')
  assert.match(planCard, /planStepSettled\(props\.plan, step\)/, '已收口步骤不得再挂执行中')
})

test('依赖未满足前才显示等待；前置完成后拿掉', () => {
  const waiting = parallelPlan({ draft: 'RUNNING' })
  const reviewLane = planLanesOf(waiting)[0]
  const review = reviewLane.steps.find((step) => step.title === '文案审核')
  assert.ok(review)
  assert.deepEqual(planStepWaitTitles(waiting, review), ['文稿起草'], '前置还在跑时应标出等待')

  const ready = parallelPlan({ draft: 'DONE' })
  const readyReview = planLanesOf(ready)[0].steps.find((step) => step.title === '文案审核')
  assert.ok(readyReview)
  assert.deepEqual(planStepWaitTitles(ready, readyReview), [], '前置完成后不能看起来还在等')
})

test('单线计划仍是一段主轴：不套线路框，不无故拆两路', () => {
  const plan = parallelPlan()
  plan.members = [
    { key: 'game_design', title: '玩法设计', role: 'WORK', task: '', dependsOn: [] },
    { key: 'game_implement', title: '游戏实现', role: 'WORK', task: '', dependsOn: ['game_design'] }
  ]
  assert.equal(planLanesOf(plan).length, 1, '只有一路')
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(round)
  assert.notEqual(round.parallel, true, '单线方案不进入两路扩展')
  assert.equal(round.sections?.length, 1, '单线方案只有一段主轴，不生成两块线路')
  assert.equal(round.sections?.[0].lane, undefined, '不套「线路 1」框')
  assert.deepEqual(round.sections?.[0].messages.map((message) => message.key),
    round.messages.map((message) => message.key), '主轴顺序与投影消息完全一致')
})

test('旧计划 / dependencyDispatch !== true 仍单列，可保留当时的「第 n/m 步」', () => {
  const plan = parallelPlan({ draft: 'DONE', copy_review: 'DONE' })
  plan.dependencyDispatch = false
  plan.state = 'DONE'
  const lanes = planLanesOf(plan)
  assert.equal(lanes.length, 1, '旧记录不能按今天的 dependsOn 改画多路')
  const review = lanes[0].steps.find((step) => step.title === '文案审核')
  assert.ok(review)
  // 旧计划不按今天的 stepStates 反推步骤已收口，等待关系仍按当时落库回放
  assert.deepEqual(planStepWaitTitles(plan, review), review.dependsOnTitles)

  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(round)
  assert.notEqual(round.parallel, true, '旧会话回放不补线路分块')
  assert.equal(round.sections?.length, 1, '旧会话仍是一段主轴，按当时记录回放')
  assert.equal(round.sections?.[0].lane, undefined)
})

test('两路新计划中栏：方案段按路分块，成员卡只进自己那块，不按时间交叉', () => {
  const plan = parallelPlan({ draft: 'DONE', copy_review: 'RUNNING', game_design: 'RUNNING' })
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(round)
  assert.equal(round.parallel, true, '新计划且两路时才进入中栏分块')

  const sections = round.sections || []
  const laneSections = sections.filter((section) => section.lane)
  assert.deepEqual(laneSections.map((section) => section.lane?.label), ['线路 1', '线路 2'],
    '两路都默认展开成块')

  /** 取某一段里的成员标题；只看成员卡，不看主轴交接 */
  const memberTitlesOf = (section: { messages: Array<{ kind: string; title: string }> }): string[] =>
    section.messages.filter((message) => message.kind === 'member').map((message) => message.title)

  assert.deepEqual(memberTitlesOf(laneSections[0]), ['文稿起草', '文案审核'],
    '线路 1 只放这一路成员，审核紧跟自己的前置')
  assert.deepEqual(memberTitlesOf(laneSections[1]), ['玩法设计'],
    '线路 2 只放这一路已经上场的成员，不被时间线插进起草 / 审核')
  assert.ok(!memberTitlesOf(laneSections[0]).includes('玩法设计'), '另一路不能插进线路 1')
  assert.ok(!memberTitlesOf(laneSections[1]).includes('文稿起草'), '另一路不能插进线路 2')

  // 开场是主轴第一段，不属于任何线路
  assert.equal(sections[0].lane, undefined, '开场留在主轴')
  assert.equal(sections[0].messages[0].head, true, '方案头仍在主轴第一段')

  // 平面 messages 仍是同一条事件流的发生顺序；只有展示按段重排
  const eventTitles = round.messages.filter((message) => message.kind === 'member').map((message) => message.title)
  assert.ok(eventTitles.indexOf('文稿起草') < eventTitles.indexOf('玩法设计'),
    '投影消息仍按真实事件顺序，未拆成两条事件流')
})

test('两路都默认展开：一路尚未派出时仍保留空线路块，不把另一路画成已开跑', () => {
  const plan = parallelPlan({ draft: 'RUNNING' })
  // 光标只落在已派出的第一位；另一路根成员不该被误判成上场
  plan.cursor = { stepIndex: 1, currentKey: 'draft', round: 1, state: 'EXECUTING' }
  const round = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(round)
  const laneSections = (round.sections || []).filter((section) => section.lane)
  assert.equal(laneSections.length, 2, '两路都默认展开，不因一路为空就收掉')
  const membersOf = (section: { messages: Array<{ kind: string; title: string }> }) =>
    section.messages.filter((message) => message.kind === 'member').map((message) => message.title)
  assert.deepEqual(membersOf(laneSections[0]), ['文稿起草'])
  assert.deepEqual(membersOf(laneSections[1]), [], '另一路还没派出，块内保持为空')
})

test('主纠错判定短句跟交卷成员进对应线路，夹在交卷与下一位之间', () => {
  /*
   * 两路并行时，判定短句要是留在主轴，会被排到全部线路块之后，
   * 看起来就像「短句跑到下一位交卷后面」。它必须跟着被判定的人进同一线路块。
   */
  const plan = parallelPlan({ draft: 'DONE', copy_review: 'RUNNING', game_design: 'RUNNING' })
  const turn = parallelTurn()
  turn.blocks.push(
    { kind: 'route', text: '文稿起草（draft）', participantName: '文稿起草' },
    block({ kind: 'assistant', text: '初稿正文', participantName: '文稿起草' }),
    {
      kind: 'route',
      text: '无严重偏离，交给文案审核',
      participantKind: 'scheme-main',
      participantId: 'ma-main-1',
      participantName: '测试方案'
    },
    {
      kind: 'reasoning',
      text: '初稿覆盖了活动主题与日期。',
      participantKind: 'scheme-main',
      participantId: 'ma-main-1',
      participantName: '测试方案'
    },
    { kind: 'route', text: '文案审核（copy_review）', participantName: '文案审核' },
    block({ kind: 'assistant', text: '审核意见正文', participantName: '文案审核' })
  )
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const note = round.messages.find(
    (message) => message.kind === 'handoff' && message.card.answer === '无严重偏离，交给文案审核'
  )
  assert.ok(note, '判定短句仍在投影里')
  assert.ok(note.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('活动主题')), '判定思考挂在这条短句下面')

  const laneSections = (round.sections || []).filter((section) => section.lane)
  const draftLane = laneSections.find((section) =>
    section.messages.some((message) => message.kind === 'member' && message.title === '文稿起草'))
  assert.ok(draftLane, '文稿起草应有自己的线路块')
  const order = draftLane.messages.map((message) => message.kind === 'member'
    ? message.title
    : `交接：${message.card.answer}`)
  assert.deepEqual(order, [
    '文稿起草',
    '交接：无严重偏离，交给文案审核',
    '文案审核'
  ], '短句夹在交卷成员与被他带上场的成员之间，思考跟着这条短句')
  const axisSections = (round.sections || []).filter((section) => !section.lane)
  assert.ok(axisSections.every((section) => !section.messages.includes(note!)),
    '已经认得出线路的判定短句不再堆到主轴尾部')
})

test('真两路 · 开关关着：起点成员不拿另一路上一条伪造机械交接', () => {
  /*
   * 对照真两会话 873：文稿起草 → 文案审核先跑完，玩法设计才上场。
   * 玩法设计的 dependsOn 本来就是空（它是另一条线的起点），旧兜底把「上一条消息」
   * 当成前任，拼出「文案审核已完成，交给玩法设计」，因为两人不同路又被甩到主轴尾。
   */
  const plan = parallelPlan({
    draft: 'DONE', copy_review: 'DONE', game_design: 'DONE', game_implement: 'DONE'
  })
  const turn = turnWithPlan(plan)
  turn.blocks.push(
    memberRoute('本轮计划 1/4 · 文稿起草（draft）', '文稿起草', 'p-draft'),
    block({ kind: 'assistant', text: '文案正文', participantName: '文稿起草', participantId: 'p-draft' }),
    memberRoute('本轮计划 3/4 · 文案审核（copy_review）', '文案审核', 'p-copy'),
    block({ kind: 'assistant', text: '审核正文', participantName: '文案审核', participantId: 'p-copy' }),
    memberRoute('本轮计划 2/4 · 玩法设计（game_design）', '玩法设计', 'p-design'),
    block({ kind: 'assistant', text: '规则稿正文', participantName: '玩法设计', participantId: 'p-design' }),
    memberRoute('本轮计划 4/4 · 游戏实现（game_implement）', '游戏实现', 'p-impl'),
    block({ kind: 'assistant', text: '实现正文', participantName: '游戏实现', participantId: 'p-impl' })
  )
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const texts = round.messages
    .filter((message) => message.kind === 'handoff')
    .map((message) => message.card.answer || '')
  assert.ok(texts.includes('文稿起草已完成，交给文案审核'), '同路文稿线机械交接仍在')
  assert.ok(texts.includes('玩法设计已完成，交给游戏实现'), '同路游戏线机械交接仍在')
  assert.ok(!texts.some((text) => text.includes('文案审核已完成，交给玩法设计')),
    '文稿审核不是玩法设计的前置，不能伪造跨路交棒')
  assert.ok(!texts.some((text) => text.includes('文稿起草已完成，交给玩法设计')),
    '两条线之间不伪造交棒')

  const laneTexts = (label: string) => {
    const lane = (round.sections || []).find((section) => section.lane?.label === label)
    assert.ok(lane, `应保留 ${label} 分块`)
    return lane.messages
      .filter((message) => message.kind === 'handoff')
      .map((message) => message.card.answer || '')
  }
  assert.deepEqual(laneTexts('线路 1'), ['文稿起草已完成，交给文案审核'], '文稿交接留在文稿线')
  assert.deepEqual(laneTexts('线路 2'), ['玩法设计已完成，交给游戏实现'], '游戏交接留在游戏线')
  const axisTexts = (round.sections || [])
    .filter((section) => !section.lane)
    .flatMap((section) => section.messages)
    .filter((message) => message.kind === 'handoff')
    .map((message) => message.card.answer || '')
    .filter((text) => text.includes('已完成，交给'))
  assert.deepEqual(axisTexts, [], '没有机械交接被甩到主轴尾')
})

test('真两路 · 开关开着：判定短句按同路前置落线，不跟另一路上一条消息跑', () => {
  /*
   * 两路交错时，判定短句到达前「上一条消息」常常是另一条线的人。
   * 旧实现按 lastVisit 找锚，于是「交给文案审核」被画进玩法线、
   * 「交给游戏实现」被画进文稿线；这里锁住按 dependsOn 找回真正交卷方。
   */
  const plan = parallelPlan({
    draft: 'DONE', copy_review: 'DONE', game_design: 'DONE', game_implement: 'DONE'
  })
  const turn = turnWithPlan(plan)
  turn.blocks.push(
    memberRoute('本轮计划 1/4 · 文稿起草（draft）', '文稿起草', 'p-draft'),
    block({ kind: 'assistant', text: '文案正文', participantName: '文稿起草', participantId: 'p-draft' }),
    // 另一条线先在短句前说话：它不是这次交接的交卷方
    memberRoute('本轮计划 2/4 · 玩法设计（game_design）', '玩法设计', 'p-design'),
    block({ kind: 'assistant', text: '规则稿正文', participantName: '玩法设计', participantId: 'p-design' }),
    {
      kind: 'route',
      text: '无严重偏离，交给文案审核',
      participantKind: 'scheme-main',
      participantId: 'ma-main-draft-1',
      participantName: '测试方案'
    },
    {
      kind: 'reasoning',
      text: '初稿已覆盖活动主题与日期。',
      participantKind: 'scheme-main',
      participantId: 'ma-main-draft-1',
      participantName: '测试方案'
    },
    memberRoute('本轮计划 3/4 · 文案审核（copy_review）', '文案审核', 'p-copy'),
    block({ kind: 'assistant', text: '审核正文', participantName: '文案审核', participantId: 'p-copy' }),
    {
      kind: 'route',
      text: '无严重偏离，交给游戏实现',
      participantKind: 'scheme-main',
      participantId: 'ma-main-design-1',
      participantName: '测试方案'
    },
    {
      kind: 'reasoning',
      text: '规则稿可直接进入实现。',
      participantKind: 'scheme-main',
      participantId: 'ma-main-design-1',
      participantName: '测试方案'
    },
    memberRoute('本轮计划 4/4 · 游戏实现（game_implement）', '游戏实现', 'p-impl'),
    block({ kind: 'assistant', text: '实现正文', participantName: '游戏实现', participantId: 'p-impl' })
  )
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const laneOrder = (label: string) => {
    const lane = (round.sections || []).find((section) => section.lane?.label === label)
    assert.ok(lane, `应保留 ${label} 分块`)
    return lane.messages.map((message) => (
      message.kind === 'member' ? message.title : `交接：${message.card.answer || ''}`
    ))
  }
  assert.deepEqual(laneOrder('线路 1'), [
    '文稿起草',
    '交接：无严重偏离，交给文案审核',
    '文案审核'
  ], '交给文案审核必须落回文稿线，并在文案审核正文之前')
  assert.deepEqual(laneOrder('线路 2'), [
    '玩法设计',
    '交接：无严重偏离，交给游戏实现',
    '游戏实现'
  ], '交给游戏实现必须落回玩法线，并在游戏实现正文之前')

  const notes = round.messages.filter(
    (message) => message.kind === 'handoff' && (message.card.answer || '').startsWith('无严重偏离')
  )
  assert.equal(notes.length, 2, '两条判定短句都在')
  assert.ok(notes.every((note) => note.card.steps.some((step) => step.type === 'reasoning')),
    '每条带思考的判定短句都要挂上思考折叠')
  assert.ok(!round.messages.some(
    (message) => message.kind === 'handoff' && (message.card.answer || '').includes('已完成，交给')
  ), '开关开着不得再露机械交接')
})

test('续跑计划帧把 dependsOn 清空时，同版本计划保留上一版依赖', () => {
  /*
   * 停等 / 续跑重放偶尔发一帧 members 仍在、dependsOn 为空的 PLAN。
   * 前端不能直接覆盖：算路会从两路塌成一段主轴，后续交接按「上一条消息」串台。
   */
  const turn: ChatTurn = {
    key: 'a-resume-plan', role: 'assistant', text: '', blocks: [],
    phase: 'answering', status: 'streaming', startTime: 0
  }
  upsertPlan(turn, parallelPlan())
  const resumed = parallelPlan()
  resumed.members = (resumed.members || []).map((member) => ({ ...member, dependsOn: [] }))
  upsertPlan(turn, resumed)
  const planBlock = turn.blocks.find((block) => block.kind === 'plan')
  assert.ok(planBlock?.plan)
  assert.deepEqual(
    planBlock.plan.members?.find((member) => member.key === 'copy_review')?.dependsOn,
    ['draft'],
    '同版本续跑帧不能清掉已有依赖'
  )
  assert.deepEqual(
    planBlock.plan.members?.find((member) => member.key === 'game_implement')?.dependsOn,
    ['game_design'],
    '另一条线的依赖也要保留'
  )
})

test('方案主的机械收口留在主轴，不塞进成员所在线路', () => {
  /*
   * 用户停下时的机械收口也走 scheme-main，但它不是一次判定，也不是某一路的交接，
   * 不能因为锚在最后一位成员上就被收进那条线路块。
   */
  const plan = parallelPlan({ draft: 'DONE', copy_review: 'RUNNING', game_design: 'RUNNING' })
  const turn = parallelTurn()
  turn.blocks.push(
    { kind: 'route', text: '文稿起草（draft）', participantName: '文稿起草' },
    block({ kind: 'assistant', text: '初稿正文', participantName: '文稿起草' }),
    {
      kind: 'route',
      text: '已按要求停下本轮',
      participantKind: 'scheme-main',
      participantId: 'ma-main-stop-1',
      participantName: '测试方案'
    }
  )
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const note = round.messages.find(
    (message) => message.kind === 'handoff' && message.card.answer === '已按要求停下本轮'
  )
  assert.ok(note, '机械收口仍在投影里')
  const laneSections = (round.sections || []).filter((section) => section.lane)
  assert.ok(laneSections.every((section) => !section.messages.includes(note!)),
    '机械收口不进线路块')
  const axisSections = (round.sections || []).filter((section) => !section.lane)
  assert.ok(axisSections.some((section) => section.messages.includes(note!)), '机械收口留在主轴')
  assert.ok(!note.card.steps.some((step) => step.type === 'reasoning'), '机械收口不补判定说明')
})

test('两路分块在回放里同样成立：刷新不退回交叉时间线', () => {
  const plan = parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' })
  const live = buildMaRoundConversation({ turn: parallelTurn(), plan })
  assert.ok(live)

  // 用落库事件重建同一轮：计划 + 两位根成员的 STEP
  const turns = turnsFromEvents([
    event(1, 'user', '一边做井字棋，一边写宣传文案'),
    event(2, 'plan', JSON.stringify(plan), '本轮计划 · 第 1 轮 · 执行中'),
    event(3, 'step', JSON.stringify({
      seq: 1, title: '文稿起草', state: 'RUNNING', text: '', planId: PLAN_ID, memberKey: 'draft', round: 1
    })),
    event(4, 'step', JSON.stringify({
      seq: 2, title: '玩法设计', state: 'RUNNING', text: '', planId: PLAN_ID, memberKey: 'game_design', round: 1
    }))
  ])
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  const planBlock = assistant.blocks.find((block) => block.kind === 'plan')
  assert.ok(planBlock?.plan, '回放应还原计划块')
  const replay = buildMaRoundConversation({ turn: assistant, plan: planBlock.plan })
  assert.ok(replay, '回放仍走同一套方案投影')

  /** 只比较结构：段类型 / 线路标题 / 成员顺序 */
  const shapeOf = (round: typeof live) => (round?.sections || []).map((section) => ({
    lane: section.lane?.label || '',
    members: section.messages.filter((message) => message.kind === 'member').map((message) => message.title)
  }))
  assert.deepEqual(shapeOf(replay), shapeOf(live), '直播与回放的分块结构一致')
})

test('中栏按路分块的实现只在方案段门槛分支：组件读 sections，不保留跨线标记 / 同波提示', () => {
  const turnView = readSrc('src/components/runtime/ma/MaRoundTurn.vue')
  assert.match(turnView, /v-for="section in displaySections"/, '组件按投影的分段渲染')
  assert.match(turnView, /v-if="section\.lane" class="ma-round-lane-head"/, '线路块有自己的块标题')
  assert.match(turnView, /is-lane-body/, '线路块的消息区单独成层')
  assert.match(turnView, /max-height:\s*420px/, '线路块固定高度')
  assert.match(turnView, /overflow-y:\s*auto/, '线路块内部滚动，避免一路顶走另一路')
  assert.match(turnView, /return !parallelMode\.value && message\.head === true/,
    '跨线「1…N」步进条只在单线方案出现')
  assert.doesNotMatch(turnView, /同一波并行上场/, '两路已分开，不再用同波提示表达并行')
  assert.doesNotMatch(turnView, /message\.wave/, '不再按波次成组')
  assert.doesNotMatch(turnView, /message\.lanes/, '块内成员卡不重复打同一线路标签')

  const conversation = readSrc('src/components/runtime/ma/maRoundConversation.ts')
  assert.match(conversation, /sectionsOf\(visible, laneMeta\)/, '一段投影后按线路分桶')
  assert.match(conversation, /laneMetaOf/, '线路仍由当前计划 dependsOn 计算')
  assert.match(conversation, /plan\.dependencyDispatch !== true/, '门槛一：必须开启依赖派工')
  assert.match(conversation, /lanes\.length < 2/, '门槛二：按 dependsOn 至少拆出两路')
})

test('收口汇总仍按主轴输出；同路交接进该线路框，跨路交接才留主轴', () => {
  const plan = parallelPlan({ draft: 'DONE', copy_review: 'DONE', game_design: 'DONE', game_implement: 'DONE' })
  const turn = parallelTurn()
  turn.status = 'done'
  turn.blocks.push({
    kind: 'assistant',
    text: JSON.stringify({
      roundClosing: true,
      planId: PLAN_ID,
      text: '本轮结论：已完成',
      artifacts: []
    }),
    participantId: 'ma-close-1',
    participantKind: 'scheme-main',
    participantName: '测试方案'
  })
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const closing = round.messages[round.messages.length - 1]
  assert.equal(closing.closingLines?.[0]?.text, '本轮结论：已完成')

  // 收口属于整轮主轴：最后一段主轴的最后一条，不进任何线路块
  const sections = round.sections || []
  const laneSections = sections.filter((section) => section.lane)
  assert.ok(laneSections.every((section) => !section.messages.includes(closing)), '收口不进线路块')
  const tail = sections[sections.length - 1]
  assert.equal(tail.lane, undefined, '收口在主轴')
  assert.equal(tail.messages[tail.messages.length - 1].key, closing.key, '收口是主轴最后一条')

  // 交接双方同属线路 1：「文稿起草已完成，交给文案审核」跟着进线路 1，不堆在框外主轴
  const toReview = round.messages.find(
    (message) => message.kind === 'handoff' && message.card.answer === '文稿起草已完成，交给文案审核'
  )
  assert.ok(toReview, '交接仍只认直接前置')
  const laneOne = laneSections.find((section) => section.lane?.label === '线路 1')
  assert.ok(laneOne)
  assert.ok(laneOne.messages.includes(toReview), '同一路内部的机械交接进该线路块')
  assert.equal(tail.messages.includes(toReview), false, '同路交接不再掉到主轴尾部')
  // 线路块内顺序：起草 → 交接 → 审核，交接夹在该路成员卡之间
  const laneOneAnswers = laneOne.messages.map((message) => message.kind === 'handoff'
    ? `交接：${message.card.answer}`
    : message.title)
  assert.deepEqual(laneOneAnswers, ['文稿起草', '交接：文稿起草已完成，交给文案审核', '文案审核'])
})

test('回归：单 Agent 计划与工作流不进入两路中栏，投影与改前一致', () => {
  const singleAgentTurn: ChatTurn = {
    key: 'a-single',
    role: 'assistant',
    text: '',
    blocks: [
      { kind: 'plan', text: '计划共 2 步', plan: {
        planId: 'p-single',
        state: 'EXECUTING',
        steps: [
          { seq: 1, title: '拆步骤', detail: '' },
          { seq: 2, title: '执行', detail: '' }
        ]
      } },
      { kind: 'step', text: '', step: { seq: 1, title: '拆步骤', state: 'RUNNING', text: '' } }
    ],
    phase: 'answering',
    status: 'streaming',
    startTime: 0
  }
  assert.equal(buildMaRoundConversation({ turn: singleAgentTurn }), undefined,
    '单 Agent P&E 没有成员名单，仍走原计划卡与逐步执行')

  const workflowTurn: ChatTurn = {
    key: 'a-workflow',
    role: 'assistant',
    text: '',
    blocks: [{ kind: 'route', text: '运行工作流', participantKind: 'workflow' }],
    phase: 'answering',
    status: 'streaming',
    startTime: 0
  }
  assert.equal(buildMaRoundConversation({ turn: workflowTurn }), undefined,
    '工作流不进入方案中栏投影')
})

test('回归：单 Agent 计划卡仍按原 steps 单列，不套线路框也不补新标签', () => {
  const plan: TrialPlanView = {
    planId: 'p-single-card',
    state: 'EXECUTING',
    steps: [
      { seq: 1, title: '拆步骤', detail: '角色：执行 · 顺序 1/2' },
      { seq: 2, title: '执行', detail: '角色：执行 · 顺序 2/2' }
    ],
    cursor: { stepIndex: 1, round: 1, state: 'EXECUTING' }
  }
  const lanes = planLanesOf(plan)
  assert.equal(lanes.length, 1, '单 Agent 计划仍是一条单列')
  assert.deepEqual(lanes[0].steps.map((step) => [step.seq, step.title]), [[1, '拆步骤'], [2, '执行']])
  assert.deepEqual(lanes[0].steps.map((step) => step.role), ['', ''], '没有成员名单时不硬造执行 / 检查角色')

  const planCard = readSrc('src/components/runtime/PlanCard.vue')
  assert.match(planCard, /legacyPlanCursorText/, '旧计划仍保留「第 n/m 步」光标文案')
  assert.match(planCard, /legacyParallelSeqs/, '旧计划的「可并行」标签不能被新布局吞掉')
  assert.match(planCard, /roleBySeq/, '旧计划仍按原名单序号补角色标签')
  assert.match(planCard, /props\.plan\.dependencyDispatch === true/, '多路布局必须由依赖派工门槛控制')
})

test('对话页与 MA 调试页仍同源：两处都走 buildMaRoundConversation + MaRoundTurn', () => {
  const chat = readSrc('src/components/runtime/ChatPanel.vue')
  const flow = readSrc('src/components/runtime/ma/MaRunFlow.vue')
  assert.match(chat, /<MaRoundTurn[\s\S]*?:conversation="row\.schemeRound"/, '对话页复用同一套方案投影')
  assert.match(flow, /<MaRoundTurn[\s\S]*?:conversation="schemeRoundOf\(group\)!"/, 'MA 调试页复用同一套方案投影')
  const rowModel = readSrc('src/components/runtime/chatRowModel.ts')
  assert.match(rowModel, /buildMaRoundConversation\(\{ turn, plan: flow\?\.plan \}\)/)
  assert.match(flow, /buildMaRoundConversation\(\{\s*turn: group\.assistant,\s*plan: group\.plan/, '两页同一纯函数')
})

test('刷新回放保留 dependsOn 与 stepStates，计划卡仍能画多路', () => {
  const planJson = JSON.stringify({
    ...parallelPlan(),
    steps: parallelPlan().steps,
    stepStates: undefined,
    cursor: { stepIndex: 2, currentKey: 'game_design', round: 1, state: 'EXECUTING' }
  })
  const turns = turnsFromEvents([
    event(1, 'user', '一边做井字棋，一边写宣传文案'),
    event(2, 'plan', planJson, '本轮计划 · 第 1 轮 · 执行中'),
    event(3, 'step', JSON.stringify({
      seq: 1, title: '文稿起草', state: 'RUNNING', text: '', planId: PLAN_ID, memberKey: 'draft', round: 1
    })),
    event(4, 'step', JSON.stringify({
      seq: 2, title: '玩法设计', state: 'RUNNING', text: '', planId: PLAN_ID, memberKey: 'game_design', round: 1
    }))
  ])
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  const planBlock = assistant.blocks.find((block) => block.kind === 'plan')
  assert.ok(planBlock?.plan)
  assert.equal(planBlock.plan.dependencyDispatch, true)
  assert.deepEqual(planBlock.plan.members?.[2].dependsOn, ['draft'], '回放不得丢掉依赖关系')
  assert.equal(planBlock.plan.stepStates?.draft, 'RUNNING')
  assert.equal(planBlock.plan.stepStates?.game_design, 'RUNNING')
  assert.equal(planLanesOf(planBlock.plan).length, 2, '刷新后仍画两条线')
})

/* ------------------------------------------------------------------ *
 * 本刀：分块门槛收紧为「真正有并行支路」，假多路收成单段主轴
 * ------------------------------------------------------------------ */

/**
 * 单任务五子棋计划：名单是「询问语言 → 玩法设计 → 实现 → 检查」，
 * 但方案主没把 dependsOn 写全，四个人看起来都像起点。
 *
 * @return 计划视图
 */
function wuziqiPlan(): TrialPlanView {
  return {
    planId: 'ma-9-0-root-wuziqi',
    version: 1,
    state: 'EXECUTING',
    summary: '本轮计划 · 第 1 轮 · 执行中',
    dependencyDispatch: true,
    members: [
      { key: 'ask', title: '询问实现语言', role: 'WORK', task: '确认实现语言', dependsOn: [], barrier: true },
      { key: 'design', title: '游戏玩法设计', role: 'WORK', task: '设计五子棋玩法', dependsOn: [] },
      { key: 'implement', title: '游戏实现', role: 'WORK', task: '按所选语言写代码', dependsOn: [] },
      { key: 'check', title: '游戏体验检查', role: 'GATE', task: '检查棋盘与胜负', dependsOn: [] }
    ],
    steps: [
      { seq: 1, title: '询问实现语言', detail: '' },
      { seq: 2, title: '游戏玩法设计', detail: '' },
      { seq: 3, title: '游戏实现', detail: '' },
      { seq: 4, title: '游戏体验检查', detail: '' }
    ],
    // 直播单线：询问已 DONE，玩法设计刚派工并 RUNNING；中栏仍只按成员自己的 STEP 出卡
    stepStates: { ask: 'DONE', design: 'RUNNING' },
    cursor: { stepIndex: 2, currentKey: 'design', round: 1, state: 'EXECUTING' }
  }
}

/**
 * 带方案身份与本轮计划块的助手轮。
 *
 * @param plan 本轮计划
 * @return 可直接交给投影的轮次
 */
function turnWithPlan(plan: TrialPlanView): ChatTurn {
  return {
    key: 'a-plan',
    role: 'assistant',
    text: '',
    blocks: [
      { kind: 'route', text: '路由到 测试方案', participantKind: 'scheme', participantName: '测试方案' },
      { kind: 'plan', text: '本轮计划', plan }
    ],
    phase: 'answering',
    status: 'streaming',
    startTime: 0
  }
}

/** 只比较分块结构：段类型 / 线路标题 / 成员顺序。 */
function shapeOf(round?: MaRoundConversation) {
  return (round?.sections || []).map((section) => ({
    lane: section.lane?.label || '',
    members: section.messages.filter((message) => message.kind === 'member').map((message) => message.title)
  }))
}

test('单任务五子棋：多人 dependsOn 为空也收成一段主轴，不出现线路框、不留空线路块', () => {
  const plan = wuziqiPlan()

  // 计划卡：一条先后链收成单列，不出现四块线路
  const lanes = planLanesOf(plan)
  assert.equal(lanes.length, 1, '一串单成员线不是两条真并行支路')
  assert.deepEqual(lanes[0].steps.map((step) => step.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现', '游戏体验检查'],
    '单列仍按名单顺序排，不丢人也不改顺序')

  const round = buildMaRoundConversation({ turn: turnWithPlan(plan), plan })
  assert.ok(round)
  assert.notEqual(round.parallel, true, '不进入分块模式')
  assert.equal(round.sections?.length, 1, '只有一段主轴')
  assert.equal(round.sections?.[0].lane, undefined, '不套「线路 1」框')
  assert.ok((round.sections || []).every((section) => section.lane === undefined), '不留空线路块')
  // 开场与成员都在主轴：开场点名第一位屏障，成员卡按上场顺序往下排
  assert.equal(round.sections?.[0].messages[0].head, true, '开场仍在主轴第一条')
  assert.deepEqual(
    round.sections?.[0].messages.filter((message) => message.kind === 'member').map((message) => message.title),
    ['询问实现语言', '游戏玩法设计'],
    '已上场的成员卡按顺序挂在主轴，不落进线路块'
  )
})

test('dependsOn 没写全的假多路：只有一条线带后续，仍保持单段，不拆成 N 路', () => {
  const plan = wuziqiPlan()
  // 只写了后半段依赖：设计 → 实现 → 检查；询问者仍然是「看起来像起点」的孤儿
  plan.members = [
    { key: 'ask', title: '询问实现语言', role: 'WORK', task: '确认实现语言', dependsOn: [], barrier: true },
    { key: 'design', title: '游戏玩法设计', role: 'WORK', task: '设计五子棋玩法', dependsOn: [] },
    { key: 'implement', title: '游戏实现', role: 'WORK', task: '按所选语言写代码', dependsOn: ['design'] },
    { key: 'check', title: '游戏体验检查', role: 'GATE', task: '检查棋盘与胜负', dependsOn: ['implement'] }
  ]
  const lanes = planLanesOf(plan)
  assert.equal(lanes.length, 1, '两条起点里只有一条带后续，不算两条并行支路')
  assert.deepEqual(lanes[0].steps.map((step) => step.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现', '游戏体验检查'])

  const round = buildMaRoundConversation({ turn: turnWithPlan(plan), plan })
  assert.ok(round)
  assert.notEqual(round.parallel, true, '假多路不得进入分块模式')
  assert.equal(round.sections?.length, 1)
  assert.ok(!(round.sections || []).some((section) => /线路/.test(section.lane?.label || '')))
})

test('真两路仍是两条支路：门槛不误伤，计划卡与中栏都保留上下分块', () => {
  const plan = parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' })
  const lanes = planLanesOf(plan)
  assert.equal(lanes.length, 2, '两条线各自带后续成员，仍是真并行')
  assert.deepEqual(lanes.map((lane) => lane.steps.map((step) => step.title)),
    [['文稿起草', '文案审核'], ['玩法设计', '游戏实现']])
})

test('同一轮：对话页方案段与 MA 调试页中栏分块结论一致', () => {
  const plans = [
    wuziqiPlan(),
    parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' })
  ]
  for (const plan of plans) {
    const turn = turnWithPlan(plan)
    // 对话页：buildChatRows 走 buildMaRoundConversation；MA 调试页：MaRunFlow 也走同一个纯函数
    const chatRound = buildChatRows([turn])[0].schemeRound
    const maRound = buildMaRoundConversation({ turn, plan })
    assert.deepEqual(shapeOf(chatRound), shapeOf(maRound), `${plan.planId}：同一轮两边必须长一样`)
  }
  // 一个单段、一个两路：两边都不是各算一套门槛
  assert.equal(shapeOf(buildChatRows([turnWithPlan(wuziqiPlan())])[0].schemeRound).length, 1)
  assert.equal(
    shapeOf(buildChatRows([turnWithPlan(parallelPlan({ draft: 'RUNNING', game_design: 'RUNNING' }))])[0].schemeRound)
      .filter((section) => section.lane).length,
    2
  )
})

test('分块门槛与计划卡同源：只在真正有并行支路时分块，假多路收成单列', () => {
  const lanesSrc = readSrc('src/components/runtime/planLanes.ts')
  assert.match(lanesSrc, /hasRealParallelBranches/, '门槛写成一个共用函数')
  assert.match(lanesSrc, /lane\.steps\.length >= 2/, '每条支路要各自带后续成员')
  assert.match(lanesSrc, /hasRealParallelBranches\(lanes\) \? lanes : \[mergedLaneOf/,
    '不满足门槛时整份名单收成一段主轴')
  assert.match(lanesSrc, /mergedLaneOf/, '假多路收成单列，不是隐藏空块')

  const planCard = readSrc('src/components/runtime/PlanCard.vue')
  assert.match(planCard, /planLanesOf\(props\.plan\)/, '计划卡与中栏读同一个算路函数')
  assert.match(planCard, /planLanes\.value\.length > 1/, '计划卡分块也只看是否真有两路')
})

test('真两路线路块里的未答复选项撑开整块，不再被 420px 滚动裁掉', () => {
  /*
   * 真两路里一条路以询问者开场：询问 / 闸门是屏障，它自己起一条支路，
   * 后面跟着实现；另一条是文案起草 → 审核。
   */
  const plan = parallelPlan()
  plan.members = [
    { key: 'ask', title: '询问实现语言', role: 'WORK', task: '确认实现语言', dependsOn: [], barrier: true },
    { key: 'draft', title: '文稿起草', role: 'WORK', task: '写宣传文案', dependsOn: [] },
    { key: 'copy_review', title: '文案审核', role: 'WORK', task: '审核文案', dependsOn: ['draft'] },
    { key: 'implement', title: '游戏实现', role: 'WORK', task: '实现井字棋', dependsOn: ['ask'] }
  ]
  const turn = turnWithPlan(plan)
  turn.blocks.push(
    { kind: 'route', text: '路由到 询问实现语言', participantName: '询问实现语言' },
    { kind: 'assistant', text: '希望用哪种语言实现？', participantName: '询问实现语言' },
    {
      kind: 'choice',
      participantName: '询问实现语言',
      choice: {
        question: '希望用哪种语言实现？',
        options: [
          { id: 'html', label: 'HTML/CSS/JavaScript 单页' },
          { id: 'py', label: 'Python 桌面版' }
        ],
        waiting: true
      }
    }
  )

  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const laneSections = (round.sections || []).filter((section) => section.lane)
  assert.equal(laneSections.length, 2, '仍是两条真并行支路')
  const withChoice = laneSections.find((section) =>
    section.messages.some((message) => (message.choice?.options.length || 0) > 0))
  assert.ok(withChoice, '询问选项仍挂在发问成员所在的线路块里')
  const choiceMessage = withChoice.messages.find((message) => (message.choice?.options.length || 0) > 0)
  assert.ok(choiceMessage)
  assert.equal(choiceMessage.choice?.reply || '', '', '还没答复时选项必须完整保留')
  assert.equal(choiceMessage.choice?.options.length, 2)

  // 组件按「块里有没有未答复选项」撑开线路块；默认 420px 只作用于没有选项的块
  const turnView = readSrc('src/components/runtime/ma/MaRoundTurn.vue')
  assert.match(turnView, /hasPendingChoice/, '组件要能认出未答复选项')
  assert.match(turnView, /'is-choice-open': !!section\.lane && hasPendingChoice\(section\)/,
    '只有线路块需要按选项撑开')
  const openStyle = /\.ma-round-section-body\.is-lane-body\.is-choice-open\s*\{([^}]*)\}/s.exec(turnView)
  assert.ok(openStyle, '应有选项撑开样式')
  assert.match(openStyle[1], /max-height:\s*none/, '有选项时取消 420px 限高')
  assert.match(turnView, /\.ma-round-section-body\.is-lane-body\s*\{[^}]*max-height:\s*420px/s,
    '没有选项的线路块仍固定高度、块内滚动')
  // 单段主轴没有线路块，本来就没有 420px 裁切
  const singleRound = buildMaRoundConversation({ turn: turnWithPlan(wuziqiPlan()), plan: wuziqiPlan() })
  assert.ok((singleRound?.sections || []).every((section) => section.lane === undefined))
})

/* ------------------------------------------------------------------ *
 * 本刀：同路打回 / 复检进框，再上场的成员卡不空壳
 * ------------------------------------------------------------------ */

/** 打回 / 复检用例的计划 id：两路真并行 + 游戏这一路带闸门。 */
const REWORK_PLAN_ID = 'ma-9-0-root-rework'

/**
 * 带闸门的真两路计划：线路 1（文稿起草 → 文案审核）、
 * 线路 2（玩法设计 → 游戏实现 → 游戏体验检查）。
 *
 * @param stepStates 成员状态；缺省只标已上场的那几位，避免未上场的成员被凭空造卡
 * @return 计划视图
 */
function reworkPlan(stepStates: Record<string, string> = {}): TrialPlanView {
  const members = [
    { key: 'draft', title: '文稿起草', role: 'WORK', task: '写宣传文案', dependsOn: [] },
    { key: 'game_design', title: '玩法设计', role: 'WORK', task: '设计井字棋玩法', dependsOn: [] },
    { key: 'copy_review', title: '文案审核', role: 'WORK', task: '审核文案', dependsOn: ['draft'] },
    { key: 'game_implement', title: '游戏实现', role: 'WORK', task: '实现井字棋', dependsOn: ['game_design'] },
    { key: 'game_check', title: '游戏体验检查', role: 'GATE', task: '检查体验', dependsOn: ['game_implement'] }
  ]
  return {
    planId: REWORK_PLAN_ID,
    version: 1,
    state: 'DONE',
    summary: '本轮计划 · 第 1 轮 · 已完成',
    dependencyDispatch: true,
    members,
    steps: members.map((member, index) => ({ seq: index + 1, title: member.title, detail: '' })),
    stepStates
  }
}

/**
 * 一条成员上场路由块（直播形状：块上带展示名与参与者 id）。
 *
 * @param text  路由行正文
 * @param name  成员展示名
 * @param id    参与者 id
 * @return 路由块
 */
function memberRoute(text: string, name: string, id: string): AssistantBlock {
  return { kind: 'route', text, participantName: name, participantId: id }
}

/**
 * 真两路的直播块：检查打回、实现修复、检查复检，中间夹一条另一路的成员块。
 *
 * <p>刻意把文稿起草放在「交回」之前：投影里的「上一条消息」不是这一路的人，
 * 交接仍必须按交棒双方（检查 ↔ 实现）落在游戏这一路，而不是被甩到主轴尾。
 *
 * @return 助手轮
 */
function reworkLiveTurn(): ChatTurn {
  return {
    key: 'a-rework',
    role: 'assistant',
    text: '',
    blocks: [
      { kind: 'route', text: '路由到 测试方案', participantKind: 'scheme', participantName: '测试方案' },
      { kind: 'plan', text: '本轮计划', plan: reworkPlan({
        draft: 'DONE', game_design: 'DONE', game_implement: 'DONE', game_check: 'DONE'
      }) },
      memberRoute('本轮计划 2/5 · 玩法设计（game_design）', '玩法设计', 'p-design'),
      { kind: 'assistant', text: '规则稿正文', participantName: '玩法设计', participantId: 'p-design', conclusion: '交付规则稿' },
      memberRoute('本轮计划 4/5 · 游戏实现（game_implement）', '游戏实现', 'p-implement'),
      { kind: 'assistant', text: '首版实现正文', participantName: '游戏实现', participantId: 'p-implement', conclusion: '已交付首版' },
      memberRoute('本轮计划 5/5 · 游戏体验检查（game_check）', '游戏体验检查', 'p-check'),
      { kind: 'assistant', text: '走查正文', participantName: '游戏体验检查', participantId: 'p-check', conclusion: '不通过：定时器残留' },
      // 另一路的成员块插在中间：它是投影里的「上一条消息」，但不是这次交接的交棒方
      memberRoute('本轮计划 1/5 · 文稿起草（draft）', '文稿起草', 'p-draft'),
      { kind: 'assistant', text: '文案正文', participantName: '文稿起草', participantId: 'p-draft', conclusion: '交付文案' },
      { kind: 'route', text: '未通过检查，交回游戏实现' },
      { kind: 'reasoning', text: '读回上一版文件', participantName: '游戏实现', participantId: 'p-implement' },
      { kind: 'tool', text: '调用工具 workspaceWriteFile', participantName: '游戏实现', participantId: 'p-implement' },
      { kind: 'assistant', text: '修复正文', participantName: '游戏实现', participantId: 'p-implement', conclusion: '已修补定时器' },
      { kind: 'route', text: '修复完成，交给游戏体验检查复检' },
      { kind: 'reasoning', text: '逐条复核', participantName: '游戏体验检查', participantId: 'p-check' },
      { kind: 'assistant', text: '复核正文', participantName: '游戏体验检查', participantId: 'p-check', conclusion: '通过：问题清单为空' }
    ],
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

/** 把一段消息列表压成「成员名 / 交接句」的易读序列，便于断言框内顺序。 */
function laneSequenceOf(section: { messages: Array<{ kind: string; title: string; card: { answer: string } }> }): string[] {
  return section.messages.map((message) => (message.kind === 'handoff'
    ? `交接：${message.card.answer}`
    : message.title))
}

test('同路打回与复检交接进该线路框，夹在检查、修复、再检查之间', () => {
  const plan = reworkPlan({ draft: 'DONE', game_design: 'DONE', game_implement: 'DONE', game_check: 'DONE' })
  const round = buildMaRoundConversation({ turn: reworkLiveTurn(), plan })
  assert.ok(round)

  const laneSections = (round.sections || []).filter((section) => section.lane)
  assert.deepEqual(laneSections.map((section) => section.lane?.label), ['线路 1', '线路 2'],
    '两条真并行支路，各一个线路块')

  const gameLane = laneSections.find((section) =>
    section.messages.some((message) => message.title === '游戏体验检查'))
  assert.ok(gameLane, '游戏这一路应有线路块')
  assert.deepEqual(laneSequenceOf(gameLane), [
    '玩法设计',
    '交接：玩法设计已完成，交给游戏实现',
    '游戏实现',
    '交接：游戏实现已完成，交给游戏体验检查',
    '游戏体验检查',
    '交接：未通过检查，交回游戏实现',
    '游戏实现',
    '交接：修复完成，交给游戏体验检查复检',
    '游戏体验检查'
  ], '打回 / 复检交接夹在检查、修复、再检查之间，不堆到框外主轴底部')

  // 两条交回句都不在主轴尾（另一路的成员块插在中间也不能改变归属）
  const axisSections = (round.sections || []).filter((section) => !section.lane)
  for (const axis of axisSections) {
    const answers = axis.messages.map((message) => message.card.answer)
    assert.ok(!answers.includes('未通过检查，交回游戏实现'), '打回交接不在主轴')
    assert.ok(!answers.includes('修复完成，交给游戏体验检查复检'), '复检交接不在主轴')
  }

  // 开场 / 收口这类整轮动作仍留主轴
  assert.equal((round.sections || [])[0].lane, undefined, '开场仍在主轴')
  assert.equal((round.sections || [])[0].messages[0].head, true, '开场是方案头那一条')
})

test('同一成员再上场是两张独立成员卡：后一张也有自己的结论与正文', () => {
  const plan = reworkPlan({ draft: 'DONE', game_design: 'DONE', game_implement: 'DONE', game_check: 'DONE' })
  const round = buildMaRoundConversation({ turn: reworkLiveTurn(), plan })
  assert.ok(round)

  const implementCards = round.messages.filter(
    (message) => message.kind === 'member' && message.title === '游戏实现')
  assert.equal(implementCards.length, 2, '两次出场都要保留，不能被后一次覆盖')
  assert.notEqual(implementCards[0].key, implementCards[1].key, '两次出场是不同的消息 key')

  const [first, second] = implementCards
  assert.equal(first.card.answer, '首版实现正文')
  assert.equal(first.card.conclusion, '已交付首版')
  assert.equal(second.card.answer, '修复正文', '再上场仍有自己的正文，不是空壳')
  assert.equal(second.card.conclusion, '已修补定时器', '再上场有自己的结论')
  assert.ok(second.card.steps.length >= 2, '再上场的过程（思考 / 工具）也进自己的卡')
  assert.match(second.key, /:v2$/, '第二次上场用访次后缀，时间顺序留在同一路里')
})

test('回放：打回后没有新的 begin 帧，修复正文仍归再上场的成员，不是空标题', () => {
  /*
   * 现场（会话 831）：打回后后端不再重发 begin 帧，落库的事件流里修复正文前面
   * 没有任何身份行。旧回放把它整段贴给闸门那位，再上场的成员卡只剩标题。
   */
  const plan = reworkPlan({
    draft: 'DONE', game_design: 'DONE', game_implement: 'DONE', game_check: 'DONE'
  })
  const begin = (seq: number, name: string, key: string): TrialEvent =>
    event(seq, 'participant', JSON.stringify({ id: key, name, kind: 'agent', routeKey: key, depth: 1, begin: true }))
  const end = (seq: number, name: string, key: string, state: string, conclusion: string): TrialEvent =>
    event(seq, 'participant', JSON.stringify({
      id: key, name, kind: 'agent', routeKey: key, depth: 1, begin: false, state, conclusion
    }))

  const turns = turnsFromEvents([
    event(1, 'user', '一边做井字棋，一边写宣传文案'),
    event(2, 'plan', JSON.stringify(plan), '本轮计划 · 第 1 轮 · 执行中'),
    begin(3, '玩法设计', 'p-design'),
    event(4, 'route', '本轮计划 2/5 · 玩法设计（game_design）'),
    event(5, 'assistant', '规则稿正文', '交付规则稿'),
    end(6, '玩法设计', 'p-design', 'done', '交付规则稿'),
    begin(7, '游戏实现', 'p-implement'),
    event(8, 'route', '本轮计划 4/5 · 游戏实现（game_implement）'),
    event(9, 'assistant', '首版实现正文', '已交付首版'),
    end(10, '游戏实现', 'p-implement', 'done', '已交付首版'),
    begin(11, '游戏体验检查', 'p-check'),
    event(12, 'route', '本轮计划 5/5 · 游戏体验检查（game_check）'),
    event(13, 'assistant', '走查正文', '不通过：定时器残留'),
    end(14, '游戏体验检查', 'p-check', 'done', '不通过：定时器残留'),
    begin(15, '文稿起草', 'p-draft'),
    event(16, 'route', '本轮计划 1/5 · 文稿起草（draft）'),
    event(17, 'assistant', '文案正文', '交付文案'),
    end(18, '文稿起草', 'p-draft', 'done', '交付文案'),
    // 打回：没有新的 begin 帧，只有这一句机械交回
    event(19, 'route', '未通过检查，交回游戏实现'),
    event(20, 'reasoning', '读回上一版文件'),
    event(21, 'tool', '调用工具 workspaceWriteFile'),
    event(22, 'assistant', '修复正文', '已修补定时器'),
    end(23, '游戏实现', 'p-implement', 'done', '已修补定时器'),
    event(24, 'route', '修复完成，交给游戏体验检查复检'),
    event(25, 'reasoning', '逐条复核'),
    event(26, 'assistant', '复核正文', '通过：问题清单为空'),
    end(27, '游戏体验检查', 'p-check', 'done', '通过：问题清单为空')
  ])

  const assistant = turns.filter((turn) => turn.role === 'assistant').pop()
  assert.ok(assistant)
  const planBlock = assistant.blocks.find((block) => block.kind === 'plan')
  assert.ok(planBlock?.plan)
  const round = buildMaRoundConversation({ turn: assistant, plan: planBlock.plan })
  assert.ok(round)

  const gameLane = (round.sections || []).find((section) =>
    section.messages.some((message) => message.title === '游戏体验检查'))
  assert.ok(gameLane, '回放也要有游戏这一路的线路块')
  assert.deepEqual(laneSequenceOf(gameLane), [
    '玩法设计',
    '交接：玩法设计已完成，交给游戏实现',
    '游戏实现',
    '交接：游戏实现已完成，交给游戏体验检查',
    '游戏体验检查',
    '交接：未通过检查，交回游戏实现',
    '游戏实现',
    '交接：修复完成，交给游戏体验检查复检',
    '游戏体验检查'
  ], '回放的打回 / 复检也要进框，且顺序与直播一致')

  const implementCards = gameLane.messages.filter(
    (message) => message.kind === 'member' && message.title === '游戏实现')
  assert.equal(implementCards.length, 2, '回放保留两次出场')
  const second = implementCards[1]
  assert.equal(second.card.answer, '修复正文', '修复正文不能丢，也不能挂到闸门那位名下')
  assert.equal(second.card.conclusion, '已修补定时器', '再上场的结论归自己')
  assert.ok(second.card.steps.length >= 2, '再上场的思考 / 工具仍在这张卡上')

  const checkCards = gameLane.messages.filter(
    (message) => message.kind === 'member' && message.title === '游戏体验检查')
  assert.equal(checkCards.length, 2, '检查的首次与复检各一张')
  assert.match(checkCards[0].card.conclusion || '', /不通过/, '首次检查保留不通过结论')
  assert.match(checkCards[1].card.conclusion || '', /通过/, '复检保留通过结论')
})

test('单线方案的打回仍走主轴：没有线路框，也不被硬塞进不存在的线路', () => {
  const plan = reworkPlan()
  plan.members = [
    { key: 'game_design', title: '玩法设计', role: 'WORK', task: '', dependsOn: [] },
    { key: 'game_implement', title: '游戏实现', role: 'WORK', task: '', dependsOn: ['game_design'] },
    { key: 'game_check', title: '游戏体验检查', role: 'GATE', task: '', dependsOn: ['game_implement'] }
  ]
  plan.steps = plan.members.map((member, index) => ({ seq: index + 1, title: member.title, detail: '' }))
  plan.stepStates = { game_design: 'DONE', game_implement: 'DONE', game_check: 'DONE' }
  const turn = reworkLiveTurn()
  turn.blocks = turn.blocks.filter((block) => block.kind !== 'plan')
  turn.blocks.splice(1, 0, { kind: 'plan', text: '本轮计划', plan })
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  assert.equal(round.parallel, false, '一条先后链不进入分块')
  assert.ok((round.sections || []).every((section) => section.lane === undefined), '单线不出现线路框')
  const answers = (round.sections || []).flatMap((section) => section.messages).map((message) => message.card.answer)
  assert.ok(answers.includes('未通过检查，交回游戏实现'), '单线的打回仍按主轴顺序出现')
})

test('跨路交接不进任何一路：两位成员不在同一线路时仍留主轴', () => {
  /*
   * 文案审核同时依赖两路的前置（脏计划也会这样写）：交棒方分属两路，
   * 这句机械交接不能塞进其中任何一路，必须在主轴。
   */
  const plan = reworkPlan()
  plan.members = [
    { key: 'draft', title: '文稿起草', role: 'WORK', task: '', dependsOn: [] },
    { key: 'game_design', title: '玩法设计', role: 'WORK', task: '', dependsOn: [] },
    { key: 'copy_review', title: '文案审核', role: 'WORK', task: '', dependsOn: ['draft', 'game_design'] },
    { key: 'game_implement', title: '游戏实现', role: 'WORK', task: '', dependsOn: ['game_design'] }
  ]
  plan.steps = plan.members.map((member, index) => ({ seq: index + 1, title: member.title, detail: '' }))
  plan.stepStates = { draft: 'DONE', game_design: 'DONE', copy_review: 'DONE', game_implement: 'DONE' }
  const turn = turnWithPlan(plan)
  turn.blocks.push(
    memberRoute('本轮计划 1/4 · 文稿起草（draft）', '文稿起草', 'p-draft'),
    { kind: 'assistant', text: '文案正文', participantName: '文稿起草', participantId: 'p-draft' },
    memberRoute('本轮计划 2/4 · 玩法设计（game_design）', '玩法设计', 'p-design'),
    { kind: 'assistant', text: '规则稿正文', participantName: '玩法设计', participantId: 'p-design' },
    memberRoute('本轮计划 3/4 · 文案审核（copy_review）', '文案审核', 'p-copy'),
    { kind: 'assistant', text: '审核正文', participantName: '文案审核', participantId: 'p-copy' }
  )
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const cross = round.messages.find((message) => message.kind === 'handoff'
    && message.card.answer === '文稿起草、玩法设计已完成，交给文案审核')
  assert.ok(cross, '跨路交接仍然生成')
  const laneSections = (round.sections || []).filter((section) => section.lane)
  assert.ok(laneSections.every((section) => !section.messages.includes(cross!)),
    '跨路交接不能塞进任何一路')
  const axisSections = (round.sections || []).filter((section) => !section.lane)
  assert.ok(axisSections.some((section) => section.messages.includes(cross!)), '跨路交接留在主轴')
})

test('线路块轻分组：组头在卡片上方、右边留空、只留一条左侧强调线', () => {
  const turnView = readSrc('src/components/runtime/ma/MaRoundTurn.vue')
  assert.match(turnView, /<div v-if="section\.lane" class="ma-round-lane-head">\{\{ section\.lane\.label \}\}<\/div>\s*<div/,
    '组头在成员卡之前单独一行，不是骑在框角上的徽章')
  const laneStyle = /\.ma-round-section\.is-lane\s*\{([^}]*)\}/s.exec(turnView)
  assert.ok(laneStyle, '应有线路块容器样式')
  assert.doesNotMatch(laneStyle[1], /background\s*:/, '不再铺一层灰底')
  assert.doesNotMatch(laneStyle[1], /border\s*:\s*1px/, '不再套整圈细框')
  assert.match(laneStyle[1], /border-left:\s*2px/, '只用左侧一条细强调线示意「这是一组」')
  const margin = /margin-right:\s*(\d+)px/.exec(laneStyle[1])
  assert.ok(margin, '线路块右边要留出稳定空隙')
  assert.ok(Number(margin[1]) >= 16, '空隙要够操作块内滚动条，不能只留 1–2px')

  const bodyStyle = /\.ma-round-section-body\.is-lane-body\s*\{([^}]*)\}/s.exec(turnView)
  assert.ok(bodyStyle)
  assert.match(bodyStyle[1], /padding:[^;]*12px/, '滚动区底部留内边距，不把卡片切在视口边')
  assert.match(bodyStyle[1], /mask-image:\s*linear-gradient/, '底部淡出到透明，两页底色不同也正确')
  assert.doesNotMatch(turnView, /\.ma-round-section\.is-lane::after\s*\{/,
    '淡出不用额外遮罩层，避免挡住块内滚动条 / 点击')
})

test('三页共用同一套线路块样式与投影：对话页 / MA 调试页都只读 MaRoundTurn', () => {
  const chat = readSrc('src/components/runtime/ChatPanel.vue')
  const flow = readSrc('src/components/runtime/ma/MaRunFlow.vue')
  assert.match(chat, /from '@\/components\/runtime\/ma\/MaRoundTurn\.vue'/)
  assert.match(flow, /from '@\/components\/runtime\/ma\/MaRoundTurn\.vue'/)
})


test('直播里判定短句晚到：不先出机械交接，短句仍夹在交卷成员与被点名的下一位之间', () => {
  /*
   * 手测现象：直播先闪「文稿起草已完成，交给文案审核」，下一位先开跑，
   * 过一会儿判定短句才顶上来。根因是投影按「块到达时最近有内容的那位」锚短句：
   * 短句块比下一位的路由行晚到一步，锚点就落到下一位身上，机械交接先被投影出来。
   * 现在先整体扫判定再逐位渲染，落点按依赖回收到交卷成员；短句晚到也排在下一位之前。
   */
  const plan: TrialPlanView = {
    planId: PLAN_ID,
    version: 1,
    state: 'EXECUTING',
    summary: '本轮计划 · 第 2 轮 · 执行中',
    dependencyDispatch: true,
    members: [
      { key: 'draft', title: '文稿起草', role: 'WORK', task: '写活动宣传文案', dependsOn: [] },
      { key: 'copy_review', title: '文案审核', role: 'WORK', task: '审核宣传文案', dependsOn: ['draft'] }
    ],
    steps: [
      { seq: 1, title: '文稿起草', detail: '' },
      { seq: 2, title: '文案审核', detail: '' }
    ],
    stepStates: { draft: 'DONE', copy_review: 'RUNNING' },
    cursor: { stepIndex: 2, currentKey: 'copy_review', round: 1, state: 'EXECUTING' }
  }
  const turn: ChatTurn = {
    key: 'a-late-note',
    role: 'assistant',
    text: '',
    phase: 'answering',
    status: 'streaming',
    startTime: 0,
    blocks: [
      { kind: 'route', text: '路由到 测试方案', participantKind: 'scheme', participantName: '测试方案' },
      { kind: 'plan', text: '本轮计划', plan },
      block({ kind: 'route', text: '本轮计划 1/2 · 文稿起草（draft）', participantName: '文稿起草' }),
      block({ kind: 'assistant', text: '初稿正文', participantName: '文稿起草' }),
      // 下一位已经先到（直播帧里比判定短句早一步）
      block({ kind: 'route', text: '本轮计划 2/2 · 文案审核（copy_review）', participantName: '文案审核' }),
      block({ kind: 'assistant', text: '审核意见正文', participantName: '文案审核' }),
      // 判定短句晚到：真实文案不是机械交接
      {
        kind: 'route',
        text: '无严重偏离，交给文案审核',
        participantKind: 'scheme-main',
        participantId: 'ma-main-late-1',
        participantName: '测试方案'
      },
      {
        kind: 'reasoning',
        text: '初稿覆盖了活动主题与日期。',
        participantKind: 'scheme-main',
        participantId: 'ma-main-late-1',
        participantName: '测试方案'
      }
    ]
  }
  const round = buildMaRoundConversation({ turn, plan })
  assert.ok(round)
  const answers = round.messages.map((message) => `${message.kind}:${message.card.answer || ''}`)
  assert.ok(!answers.some((text) => text.includes('文稿起草已完成，交给文案审核')),
    '短句点了名，就不能再先出机械交接：' + answers.join(' | '))
  const draftAt = round.messages.findIndex((message) => message.kind === 'member'
    && message.title === '文稿起草')
  const noteAt = round.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === '无严重偏离，交给文案审核')
  const reviewAt = round.messages.findIndex((message) => message.kind === 'member'
    && message.title === '文案审核')
  assert.ok(draftAt >= 0 && noteAt >= 0 && reviewAt >= 0)
  assert.ok(draftAt < noteAt, '短句仍在交卷成员之后')
  assert.ok(noteAt < reviewAt, '短句晚到也必须排在被点名的下一位之前：' + answers.join(' | '))
  const note = round.messages[noteAt]
  assert.ok(note.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('活动主题')), '判定思考仍挂在这条短句下面')
  // 名单进度不被短句挤掉：过程进度句（直播里那条「本轮计划 N/M · X」）仍走原路，未合并
  assert.deepEqual(round.progress.map((step) => step.title), ['文稿起草', '文案审核'], '名单进度仍在')
  assert.deepEqual(plan.steps.map((step) => step.title), ['文稿起草', '文案审核'], '计划步骤未被改写')
})
