/**
 * 方案本轮计划：落块、原位合并与两页同源投影的单测。所属域：runtime（前端展示）。
 *
 * <p>覆盖验收点：
 * <ol>
 *   <li>plan / step 事件能落成计划块，并给 {@link turnSections} 切出唯一 plan；</li>
 *   <li>同一 planId 的状态推进原位合并，时间线不堆第二张计划卡；</li>
 *   <li>方案试跑三栏（maRunView / MaRunFlow / MaRunChain）与对话页共用同一套投影；</li>
 *   <li>生成态的计划卡不出现「待批准」；</li>
 *   <li>停等续跑另开的 trace 并回同一轮：设计 / 实现上场，已完成的路由不翻回进行中；</li>
 *   <li>多成员计划的正文按参与者挂回各自的卡，不拼成一段总答。</li>
 * </ol>
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-round-plan-projection.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import type { ChatTurn, TrialEvent } from '../src/types/runtime.ts'
import type { ObsSpan } from '../src/types/obs.ts'
import {
  appendRoute,
  isPlanFlow,
  planStateText,
  turnSections,
  turnsFromEvents,
  upsertPlan
} from '../src/components/runtime/trialMessages.ts'
import { buildMaRunGroups } from '../src/components/runtime/ma/maRunView.ts'
import type { MaTurnTrace } from '../src/components/runtime/ma/maRunView.ts'
import { buildMaRoundConversation, isMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'
import { alignTurnsAfterRun } from '../src/components/runtime/trialMerge.ts'
import { lastRoundPlanOf } from '../src/components/runtime/chatRowModel.ts'
import { buildOrchestrationLane } from '../src/utils/orchestrationLane.ts'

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

/** 构造一条落库事件；只填用例关心的字段。 */
function event(seq: number, eventType: string, contentText: string, summary = ''): TrialEvent {
  return {
    id: seq,
    sessionId: 733,
    seq,
    eventType,
    contentText,
    summary
  }
}

/** 计划 JSON：与后端 PlanJson 同形（锁定 2 位成员，光标停在第 1 步）。 */
function planJson(overrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    planId: 'ma-9-0-root-13',
    version: 1,
    state: 'EXECUTING',
    summary: '计划共 2 步 · 执行中',
    members: [
      { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' }
    ],
    steps: [
      { seq: 1, title: '询问实现语言', detail: '确认实现语言' },
      { seq: 2, title: '游戏玩法设计', detail: '输出玩法方案' }
    ],
    cursor: { stepIndex: 1, currentKey: 'game_ask_language', round: 1, state: 'EXECUTING' },
    ...overrides
  })
}

/** 一条已完成的第一问：用户提问 → 计划 → 第 1 步开始 / 结束 → 停等发问。 */
function firstRoundEvents(): TrialEvent[] {
  return [
    event(1, 'user', '做一个贪吃蛇小游戏'),
    event(2, 'plan', planJson(), '计划共 2 步 · 执行中'),
    event(3, 'step', JSON.stringify({
      seq: 1,
      title: '询问实现语言',
      state: 'RUNNING',
      text: '',
      line: '第 1/2 步 · 询问实现语言 · 执行中',
      planId: 'ma-9-0-root-13',
      memberKey: 'game_ask_language',
      round: 1,
      dispatchId: 'p-0-root-game_ask_language'
    })),
    event(4, 'choice', JSON.stringify({
      question: '希望用哪种语言实现？',
      options: [
        { id: 'html', label: 'HTML/CSS/JavaScript单页' },
        { id: 'py', label: 'Python 桌面版' }
      ]
    }), '希望用哪种语言实现？')
  ]
}

test('plan / step 事件落成计划块，turnSections 切出唯一 plan 与光标', () => {
  const turns = turnsFromEvents(firstRoundEvents())
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant, '应有助手轮')
  assert.equal(assistant.blocks.filter((block) => block.kind === 'plan').length, 1)
  assert.equal(isPlanFlow(assistant), true, '带 plan 块即计划流')

  const sections = turnSections(assistant.blocks)
  assert.ok(sections.plan, '应切出计划卡')
  assert.equal(sections.plan.planId, 'ma-9-0-root-13')
  assert.equal(sections.plan.cursor?.stepIndex, 1)
  assert.equal(sections.plan.cursor?.currentKey, 'game_ask_language')
  assert.deepEqual(sections.plan.members?.map((member) => member.key), ['game_ask_language', 'game_play_design'])
  // 方案本轮计划的 STEP 是派工坐标，不应在计划卡下再铺一排空的执行步桶
  assert.equal(sections.execution.length, 0)
})

test('动态补人：重排路线与补人键随 plan 事件落块，第一轮规划条不混进补上的人', () => {
  const route = [
    { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' },
    { key: 'game_implement', title: '游戏实现', role: 'WORK' },
    { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' }
  ]
  // 提议帧：成员仍是开跑那两人，只有路线与补人键先到
  const turns = turnsFromEvents([
    event(1, 'user', '做一个井字棋小游戏'),
    event(2, 'plan', planJson({ addedKeys: ['game_implement'], replannedRoute: route }))
  ])
  const assistant = turns.find((turn) => turn.role === 'assistant') as ChatTurn
  const plan = turnSections(assistant.blocks).plan
  assert.deepEqual(plan?.replannedRoute?.map((member) => member.title),
    ['游戏玩法设计', '游戏实现', '询问实现语言'], '路线要按展示顺序回读')
  assert.deepEqual(plan?.addedKeys, ['game_implement'])

  const proposed = buildMaRoundConversation({ turn: assistant, plan })
  assert.ok(proposed)
  assert.deepEqual(proposed.progress.map((step) => step.title),
    ['询问实现语言', '游戏玩法设计'], '第一轮规划条只读开跑成员')
  assert.equal(proposed.messages.filter((message) => (message.replannedProgress?.length || 0) > 0).length, 0,
    '没有提议短句时不把重排路线挂到方案头')

  // 确认帧：新人进名单，补人键与路线都在；第一轮规划条仍只画开跑两人
  upsertPlan(assistant, {
    ...plan!,
    version: 2,
    members: [...(plan?.members || []), { key: 'game_implement', title: '游戏实现', role: 'WORK' }],
    addedKeys: ['game_implement'],
    replannedRoute: route
  })
  const confirmed = turnSections(assistant.blocks).plan
  const after = buildMaRoundConversation({ turn: assistant, plan: confirmed })
  assert.ok(after)
  assert.deepEqual(after.progress.map((step) => step.title),
    ['询问实现语言', '游戏玩法设计'], '补上的人不画进第一轮规划条')
  assert.equal(after.messages.filter((message) => (message.replannedProgress?.length || 0) > 0).length, 0,
    '重排路线不挂方案头，只在提议短句处出现')
})

test('直播 plan 帧：两个页面的映射都把重排路线与补人键交给计划块（源码契约）', () => {
  /*
   * 后端已把 replannedRoute / addedKeys 随 SSE 帧与落库一起给出；直播映射若只挑
   * members / cursor，补人提议那一刻的计划卡就少「重排后的路线」，确认后第一轮
   * 规划条也会把新人画进去——正好与刷新回放不一致。
   */
  const liveMappings = [
    ['对话页', readSrc('src/components/runtime/workbench/useWorkbenchChat.ts')],
    ['方案调试页', readSrc('src/components/runtime/TrialPanel.vue')]
  ] as const
  for (const [page, src] of liveMappings) {
    assert.match(
      src,
      /onPlan: \(plan\) => \{[\s\S]*?replannedRoute: plan\.replannedRoute,[\s\S]*?addedKeys: plan\.addedKeys,/,
      `${page}直播的 onPlan 必须带上 replannedRoute 与 addedKeys`
    )
  }
  // 直播帧类型与落库字段同名，避免只在回放解析里有、直播对象上却没有
  const api = readSrc('src/api/runtime.ts')
  assert.match(
    api,
    /export interface TrialPlanChunk \{[\s\S]*?replannedRoute\?: TrialPlanMember\[\][\s\S]*?addedKeys\?: string\[\]/
  )
})

test('同一 planId 的状态推进原位合并，不堆第二张计划卡', () => {
  const turns = turnsFromEvents(firstRoundEvents())
  const assistant = turns.find((turn) => turn.role === 'assistant') as ChatTurn
  const before = assistant.blocks.filter((block) => block.kind === 'plan').length

  upsertPlan(assistant, {
    ...turnSections(assistant.blocks).plan!,
    state: 'EXECUTING',
    cursor: { stepIndex: 2, currentKey: 'game_play_design', round: 1, state: 'EXECUTING' }
  })

  assert.equal(assistant.blocks.filter((block) => block.kind === 'plan').length, before, '同一 planId 不得新增计划块')
  const plan = turnSections(assistant.blocks).plan
  assert.equal(plan?.planId, 'ma-9-0-root-13')
  assert.equal(plan?.cursor?.stepIndex, 2, '光标应原位推进')
  assert.equal(plan?.cursor?.currentKey, 'game_play_design')
  assert.equal(plan?.members?.length, 2, '名单沿用首次锁定，不因推进而变长')
})

test('试跑三栏与对话页共用同一套投影（源码契约）', () => {
  const view = readSrc('src/components/runtime/ma/maRunView.ts')
  // 中栏 / 右栏的 group.plan 必须直接取 turnSections，不能从 obs 另推一份
  assert.match(view, /group\.plan\s*=\s*turnSections\(group\.assistant\.blocks\)\.plan/)

  const flow = readSrc('src/components/runtime/ma/MaRunFlow.vue')
  // 中栏单 Agent / 工作流分支不再画计划卡：方案轮看方案头下的名单进度，单 Agent 回到协作卡
  assert.equal(flow.includes('ma-turn__plan'), false, '中栏不再出计划卡区块')
  assert.equal(flow.includes('PlanCard'), false, '中栏不再引 PlanCard')
  assert.match(flow, /class="ma-run"/, '协作卡仍在')
  // 方案运行页以方案自己为根：旧协作卡整段不参与渲染，计划帧到达前也不抢先画错东西
  assert.match(flow, /<template v-else-if="!schemeRun">/, '方案页不得回落旧协作卡')
  assert.match(flow, /!schemeRun && !schemeRoundOf\(group\)/, '方案页不再铺「思考中…」旧提示')
  assert.match(flow, /expectScheme: props\.schemeRun === true/, '方案页要放宽方案轮准入')

  const chain = readSrc('src/components/runtime/ma/MaRunChain.vue')
  // 右栏只加回「本轮名单」那一张计划卡：带 members 的方案轮才渲染，单 Agent P&E 卡不回右栏
  assert.match(chain, /<PlanCard :plan="roundPlan" \/>/, '右栏要加回本轮名单计划卡')
  assert.match(chain, /ma-chain__plan/, '右栏计划卡要有独立区块')
  assert.match(chain, /\(plan\.members \|\| \[\]\)\.length > 0/, '计划卡只认带名单的方案轮')

  const panel = readSrc('src/components/runtime/TrialPanel.vue')
  assert.match(panel, /:scheme-run="maMode"/, '虚拟根方案运行页要告诉中栏「以方案为根」')

  const planCard = readSrc('src/components/runtime/PlanCard.vue')
  // 步骤名旁边的角色标签直接读本轮名单，不靠前端从 detail 里猜
  assert.match(planCard, /roleBySeq/)
  assert.match(planCard, /role === 'GATE' \? '检查' : role === 'WORK' \? '执行' : ''/)

  // 计划卡按 dependsOn 画多路；标题不再回到「第 n/m 步」一条龙光标
  assert.match(planCard, /planLanesOf/)
  assert.match(planCard, /planRoundTitle/)
  assert.doesNotMatch(planCard, /Math\.min\(cursor\.stepIndex, total\)/)

  const chat = readSrc('src/components/runtime/ChatPanel.vue')
  // 对话页 / 工作台读 row.flow.plan；两页共用 PlanCard，不各画一套
  assert.match(chat, /<PlanCard[\s\S]*?:plan="row\.flow\.plan"/)
  // 计划卡要排在路由卡（RouterTimeline）之前，位于用户发言和「路由」之间
  assert.ok(chat.indexOf('<PlanCard') < chat.indexOf('<RouterTimeline'), '对话页计划卡必须在路由卡之前')
})

test('方案段准入只认方案名单 / 方案身份 / 带 planId 的步骤，单 Agent 与工作流不被吞', () => {
  /**
   * 造一条仍在直播的助手轮，只关心块。
   *
   * @param blocks 该轮助手块
   * @return 可直接交给投影的轮次
   */
  const streamingTurn = (blocks: ChatTurn['blocks']): ChatTurn => ({
    key: 'a',
    role: 'assistant',
    text: '',
    blocks,
    phase: 'reasoning',
    status: 'streaming',
    startTime: 0
  })

  // 方案身份帧：方案段准入命中（先建立方案段，等名单再补方案头）
  assert.equal(isMaRoundConversation(streamingTurn([
    { kind: 'route', text: '路由到 游戏研发团队', participantKind: 'scheme', participantName: '游戏研发团队' }
  ])), true, '方案身份帧一到就进方案段（先建立方案段，等名单再补方案头）')

  // 纯工作流：不进方案段，中栏仍走原来的协作卡
  assert.equal(isMaRoundConversation(streamingTurn([
    { kind: 'route', text: '运行工作流', participantKind: 'workflow' }
  ])), false, '纯工作流轮次不得被吞进方案段')

  // 单 Agent 的步骤块没有方案 planId：不进方案段，仍走 PlanCard + 逐步执行
  assert.equal(isMaRoundConversation(streamingTurn([
    { kind: 'step', text: '', step: { seq: 1, title: '拆步骤', state: 'RUNNING', text: '' } }
  ])), false, '单 Agent 步骤块不得被吞进方案段')

  // 带 planId 的步骤是方案派工坐标：进方案段
  assert.equal(isMaRoundConversation(streamingTurn([
    {
      kind: 'step',
      text: '',
      step: { seq: 1, title: '询问实现语言', state: 'RUNNING', text: '', planId: 'ma-plan-1' }
    }
  ])), true, '方案派工步骤进方案段')
})

test('方案运行页：入口帧一到就进方案段，不等计划帧，也不回落到旧协作卡', () => {
  /*
   * 虚拟根方案的入口是 gw-ma-<maDefId> 的网关身份，不会有 participantKind=scheme 的块；
   * 判路由的思考帧又先于计划帧到达。只按块 / 计划判准入时这段会落到旧协作卡，
   * 正是「先闪一下路由 / 运行中再切新样式」的来源。
   */
  const turn: ChatTurn = {
    key: 'local-a-live',
    role: 'assistant',
    text: '',
    blocks: [],
    phase: 'reasoning',
    status: 'streaming',
    startTime: 0,
    entryParticipantId: 'gw-ma-9',
    entryParticipantName: '游戏研发团队'
  }
  assert.equal(isMaRoundConversation(turn), false, '没有方案身份块 / 计划时默认不是方案轮')
  assert.equal(buildMaRoundConversation({ turn }), undefined, '默认口径不抢单 Agent 与工作流')

  const round = buildMaRoundConversation({ turn, expectScheme: true })
  assert.ok(round, '方案运行页第一帧就进方案段，不回落旧协作卡')
  assert.equal(round?.mainName, '游戏研发团队')
  assert.deepEqual(round?.progress, [], '计划还没到，进度先空着')
  assert.equal(round?.messages.length, 0, '没有交接文案就不出空白方案主卡')

  // 连入口名都没有时不硬造一张空头：宁可空白一拍，也不画错名字
  const bare: ChatTurn = { ...turn, entryParticipantId: '', entryParticipantName: '' }
  assert.equal(buildMaRoundConversation({ turn: bare, expectScheme: true }), undefined)
})

test('直播中 plan 帧先到：同一轮立刻出计划卡，且不因随后路由帧丢卡', () => {
  const assistant: ChatTurn = {
    key: 'local-a-live',
    role: 'assistant',
    text: '',
    blocks: [],
    phase: 'answering',
    status: 'streaming',
    startTime: 0
  }
  const turns: ChatTurn[] = [
    {
      key: 'u-live',
      role: 'user',
      text: '做一个井字棋小游戏',
      blocks: [],
      phase: 'done',
      status: 'done',
      startTime: 0
    },
    assistant
  ]
  // 模拟 SSE：plan 先到（执行中），紧接着路由行；顺序不能被路由覆盖
  upsertPlan(assistant, turnSections(turnsFromEvents([
    event(2, 'plan', planJson(), '计划共 2 步 · 执行中')
  ]).find((turn) => turn.role === 'assistant')!.blocks).plan!)
  appendRoute(assistant, '路由后串行 1/2 · 询问实现语言（game_ask_language）')

  const group = buildMaRunGroups(turns, [])[0]
  assert.ok(group.plan, '直播中开跑即可见计划卡')
  assert.equal(group.plan?.state, 'EXECUTING')
  assert.equal(group.plan?.cursor?.stepIndex, 1)
  assert.equal(group.cards[0]?.kind, 'router', '计划卡下面的第一张是路由卡')
})

test('生成态计划卡不出现「待批准」', () => {
  assert.equal(planStateText('EXECUTING'), '执行中')
  assert.notEqual(planStateText('EXECUTING'), '待批准')
  const turns = turnsFromEvents(firstRoundEvents())
  const plan = turnSections(turns.find((turn) => turn.role === 'assistant')!.blocks).plan
  assert.notEqual(planStateText(plan?.state), '待批准')
})

test('刷新回放：停等回复后计划仍是同一张、同一 planId，光标继续且名单不变长', () => {
  /*
   * 模拟真实落库顺序：第一轮 用户 → 计划(执行中/第1步) → 第1步 → 询问；
   * 续跑轮服务端不写 USER 事件，紧接着追加计划光标帧与完成帧。
   * 回放必须并回同一张助手轮、同一张计划卡，不能出现第二张「已完成」的卡。
   */
  const events: TrialEvent[] = [
    ...firstRoundEvents(),
    // 续跑：计划光标推进到第 2 步（状态帧不带 steps，必须沿用首版）
    event(5, 'plan', planJson({
      state: 'EXECUTING',
      summary: '计划共 2 步 · 执行中',
      steps: [],
      cursor: { stepIndex: 2, currentKey: 'game_play_design', round: 1, state: 'EXECUTING' }
    }), '计划共 2 步 · 执行中'),
    event(6, 'step', JSON.stringify({
      seq: 2,
      title: '游戏玩法设计',
      state: 'RUNNING',
      text: '',
      line: '第 2/2 步 · 游戏玩法设计 · 执行中',
      planId: 'ma-9-0-root-13',
      memberKey: 'game_play_design',
      round: 1,
      dispatchId: 'ma-9-0-root-13#2@1'
    })),
    event(7, 'plan', planJson({
      state: 'DONE',
      summary: '计划共 2 步 · 已完成',
      steps: [],
      cursor: { stepIndex: 2, currentKey: 'game_play_design', round: 1, state: 'DONE' }
    }), '计划共 2 步 · 已完成')
  ]
  const turns = turnsFromEvents(events)
  const assistants = turns.filter((turn) => turn.role === 'assistant')
  assert.equal(assistants.length, 1, '续跑不新开助手轮')
  const planBlocks = assistants[0].blocks.filter((block) => block.kind === 'plan')
  assert.equal(planBlocks.length, 1, '同一 planId 只保留一张计划卡')
  const plan = turnSections(assistants[0].blocks).plan
  assert.equal(plan?.planId, 'ma-9-0-root-13')
  assert.equal(plan?.state, 'DONE')
  assert.equal(plan?.cursor?.stepIndex, 2, '光标原位推进')
  assert.equal(plan?.steps.length, 2, '状态帧不带 steps 时沿用首版步骤')
  assert.deepEqual(plan?.members?.map((member) => member.key), ['game_ask_language', 'game_play_design'],
    '名单不变长')
})

/**
 * 造一个 obs 步骤；只填用例关心的字段。
 *
 * @param patch 覆盖项
 * @return 完整 ObsSpan
 */
function span(patch: Partial<ObsSpan> = {}): ObsSpan {
  return {
    id: 1,
    parentId: null,
    stepNo: '1',
    seq: 1,
    spanType: 'AGENT',
    name: 'agent',
    agentId: 201,
    agentName: '子 Agent',
    status: 'OK',
    startTime: '2026-11-27 20:00:00',
    endTime: '2026-11-27 20:00:01',
    latencyMs: 1000,
    inputText: null,
    outputText: null,
    errorSummary: null,
    attrsJson: null,
    routeDecision: null,
    depth: 0,
    ...patch
  }
}

/**
 * 主页嵌套方案的 trace：入口网关 → 方案外壳 → 方案编排根 → 真专家。
 *
 * <p>外壳与编排根都不是本次派发的专家，但旧投影会把它们算进「派发 N 个」。
 *
 * @return 步骤树
 */
function nestedSchemeSpans(): ObsSpan[] {
  return [
    span({
      id: 1,
      seq: 1,
      spanType: 'ROUTE',
      name: 'judge',
      agentId: null,
      agentName: '智能网关',
      attrsJson: JSON.stringify({ 'ma.template': 'ROUTER_PARALLEL' }),
      routeDecision: JSON.stringify([{ route_key: 'game_team', sub_query: '做一局井字棋' }])
    }),
    span({
      id: 2,
      seq: 2,
      parentId: 1,
      name: '游戏研发团队',
      agentId: null,
      agentName: '智能网关',
      attrsJson: JSON.stringify({ 'obs.role': 'scheme' })
    }),
    span({
      id: 3,
      seq: 3,
      parentId: 2,
      name: '游戏研发团队',
      agentId: null,
      agentName: '游戏研发团队',
      attrsJson: JSON.stringify({ 'ma.root': 'SCHEME' })
    }),
    span({
      id: 4,
      seq: 4,
      parentId: 3,
      name: '询问实现语言',
      agentId: 71,
      agentName: '询问实现语言'
    })
  ]
}

/**
 * 带计划的一轮：用户问题 → 计划 → 第 1 步 → 路由行。
 *
 * @return 落库事件
 */
function plannedRoundEvents(): TrialEvent[] {
  return [
    event(1, 'user', '做一个井字棋小游戏'),
    event(2, 'plan', planJson(), '计划共 2 步 · 执行中'),
    event(3, 'step', JSON.stringify({
      seq: 1,
      title: '询问实现语言',
      state: 'RUNNING',
      text: '',
      line: '第 1/2 步 · 询问实现语言 · 执行中',
      planId: 'ma-9-0-root-13',
      memberKey: 'game_ask_language',
      round: 1,
      dispatchId: 'ma-9-0-root-13#1@1'
    })),
    event(4, 'route', '路由后串行 1/2 · 询问实现语言（game_ask_language）')
  ]
}

test('中栏计划卡在执行中可见，且排在路由 / 子 Agent 卡之前', () => {
  const groups = buildMaRunGroups(turnsFromEvents(plannedRoundEvents()), [])
  assert.equal(groups.length, 1, '同一轮不应因为计划帧另起一组')
  const group = groups[0]
  assert.ok(group.plan, '开跑后应有计划卡')
  assert.equal(group.plan?.state, 'EXECUTING', '开跑时是执行中，不是已完成')
  assert.equal(group.plan?.cursor?.stepIndex, 1)
  assert.equal(group.plan?.members?.length, 2, '名单在计划生成时锁定')
  assert.equal(group.cards[0]?.kind, 'router', '路由卡恒在最上')
  assert.equal(group.cards[1]?.kind, 'agent')
})

test('「派发 N 个」不含方案外壳与编排根，只算计划里的真专家', () => {
  const turns = turnsFromEvents(plannedRoundEvents())
  const model = buildOrchestrationLane(nestedSchemeSpans())
  const groups = buildMaRunGroups(turns, [
    {
      traceId: 't-1',
      sessionId: 733,
      title: '做一个井字棋小游戏',
      status: 'OK',
      startTime: '2026-11-27 20:00:00',
      endTime: '2026-11-27 20:00:05',
      latencyMs: 5000,
      spans: nestedSchemeSpans(),
      model,
      loading: false,
      error: ''
    }
  ])
  const group = groups[0]
  assert.ok(group)
  const agents = group.cards.filter((card) => card.kind === 'agent')
  assert.deepEqual(agents.map((card) => card.title), ['询问实现语言'], '外壳 / 编排根不得出子卡')
  const router = group.cards.find((card) => card.kind === 'router')
  assert.ok(router)
  assert.equal(router.summary, '派发 1 个：询问实现语言', '只派了询问实现语言，应是 1 个')
  assert.ok(!router.summary.includes('游戏研发团队'), `外壳不应出现在派发摘要：${router.summary}`)
})

test('主页 / 试跑中栏共用同一张计划卡和同一套选项（源码契约）', () => {
  const flow = readSrc('src/components/runtime/ma/MaRunFlow.vue')
  assert.match(flow, /<ChoiceChips[\s\S]*?:waiting="group\.choice\.waiting === true"/)
  // 点选必须回传所属助手轮 + 被点卡主键：试跑页要在等待中的那一轮原位续跑，不能新开一轮
  assert.match(flow, /@choose="\(option, choiceEventId\) => onRoundChoose\(group, option, choiceEventId\)"/)
  assert.match(flow,
    /'choice-selected': \[turnKey: string, optionId: string, label: string, choiceEventId\?: number\]/)
  const panel = readSrc('src/components/runtime/TrialPanel.vue')
  assert.match(panel, /<MaRunFlow[\s\S]*?@choice-selected="onChoiceSelected"/)
  // 直播 choice 帧也要立刻出选项，不能等整轮落库回放
  assert.match(panel, /onChoice: \(choice\) => \{/)
  assert.match(panel, /appendChoice\(/)
  // 方案页点选续跑：复用等待中的助手轮，不插用户气泡、不新起助手轮
  assert.match(panel, /sendReplyInTurn\(text, schemeTurnKey\)/)
  assert.match(panel, /const replyTurn = replyTurnKey[\s\S]*?turns\.value\.find/)
})

/* ------------------------------------------------------------------ *
 * 停等续跑：第二轮 trace 并回同一轮，路由不翻回进行中，成员正文分得清
 * ------------------------------------------------------------------ */

/** 三位成员的本轮计划：询问 → 设计 → 实现；光标由状态帧推进。 */
function threeMemberPlan(overrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    planId: 'ma-9-0-root-740',
    version: 1,
    state: 'EXECUTING',
    summary: '计划共 3 步 · 执行中',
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
    cursor: { stepIndex: 1, currentKey: 'game_ask_language', round: 1, state: 'EXECUTING' },
    ...overrides
  })
}

/** 一条身份行正文；与后端 ParticipantJson 同形。 */
function participantJson(patch: Record<string, unknown>): string {
  return JSON.stringify({ kind: 'agent', begin: true, depth: 1, ...patch })
}

/** 一条第 N 步的 STEP 帧。 */
function stepJson(seq: number, title: string, memberKey: string, state: string): string {
  return JSON.stringify({
    seq,
    title,
    state,
    text: '',
    line: `第 ${seq}/3 步 · ${title} · ${state === 'DONE' ? '已完成' : '执行中'}`,
    planId: 'ma-9-0-root-740',
    memberKey,
    round: 1,
    dispatchId: `ma-9-0-root-740#${seq}@1`
  })
}

/**
 * 一整轮「问 → 计划 → 询问停等 → 点选续跑 → 设计 → 实现」的落库事件。
 *
 * <p>顺序按真实库里那一轮（session 740）：续跑不写 USER，先落答复回执，
 * 再依次落计划光标 / STEP / 成员身份与正文，末尾一条空正文收口。
 *
 * @return 落库事件
 */
function resumedThreeMemberEvents(): TrialEvent[] {
  return [
    event(1, 'user', '做一局井字棋；要有 3×3 棋盘、双方轮流、已下棋格不能再点、能分出胜负或平局、有再来一局'),
    event(2, 'plan', threeMemberPlan(), '计划共 3 步 · 执行中'),
    event(3, 'step', stepJson(1, '询问实现语言', 'game_ask_language', 'RUNNING')),
    event(4, 'participant', participantJson({
      id: 'p-0-root-game_ask_language',
      name: '询问实现语言',
      routeKey: 'game_ask_language',
      depth: 0
    }), '询问实现语言'),
    event(5, 'route', '路由后串行 1/3 · 询问实现语言（game_ask_language）'),
    event(6, 'assistant', '希望用哪种语言实现？'),
    event(7, 'choice', JSON.stringify({
      question: '希望用哪种语言实现？',
      options: [
        { id: 'html', label: 'HTML/CSS/JavaScript 单页' },
        { id: 'py', label: 'Python 桌面版' }
      ],
      waiting: true
    }), '希望用哪种语言实现？'),
    event(8, 'assistant', ''),
    // —— 用户点选：同一轮续跑（不写 USER）——
    event(9, 'choice', JSON.stringify({
      question: '希望用哪种语言实现？',
      options: [],
      reply: 'HTML/CSS/JavaScript 单页',
      waiting: false
    }), 'HTML/CSS/JavaScript 单页'),
    event(10, 'step', stepJson(1, '询问实现语言', 'game_ask_language', 'DONE')),
    event(11, 'plan', threeMemberPlan({
      steps: [],
      cursor: { stepIndex: 2, currentKey: 'game_play_design', round: 1, state: 'EXECUTING' }
    }), '计划共 3 步 · 执行中'),
    event(12, 'step', stepJson(2, '游戏玩法设计', 'game_play_design', 'RUNNING')),
    event(13, 'participant', participantJson({
      id: 'p-0-root-game_play_design',
      name: '游戏玩法设计',
      routeKey: 'game_play_design',
      depth: 0
    }), '游戏玩法设计'),
    event(14, 'route', '路由后串行 2/3 · 游戏玩法设计（game_play_design）'),
    event(15, 'assistant', '## 验收标准（逐条可勾选）\n\n- 3×3 棋盘\n- 双方轮流'),
    event(16, 'step', stepJson(2, '游戏玩法设计', 'game_play_design', 'DONE')),
    event(17, 'plan', threeMemberPlan({
      steps: [],
      cursor: { stepIndex: 3, currentKey: 'game_implement', round: 1, state: 'EXECUTING' }
    }), '计划共 3 步 · 执行中'),
    event(18, 'step', stepJson(3, '游戏实现', 'game_implement', 'RUNNING')),
    event(19, 'participant', participantJson({
      id: 'p-0-root-game_implement',
      name: '游戏实现',
      routeKey: 'game_implement',
      depth: 0
    }), '游戏实现'),
    event(20, 'route', '路由后串行 3/3 · 游戏实现（game_implement）'),
    event(21, 'tool', 'workspaceWriteFile\n\n{"path":"tic-tac-toe.html"}'),
    event(22, 'assistant', '<!DOCTYPE html>\n<html lang="zh-CN"><body>井字棋</body></html>'),
    event(23, 'file', JSON.stringify({ fileName: 'tic-tac-toe.html', size: 8600, downloadUrl: '/f/1' }),
      'tic-tac-toe.html'),
    event(24, 'step', stepJson(3, '游戏实现', 'game_implement', 'DONE')),
    event(25, 'plan', threeMemberPlan({
      state: 'DONE',
      summary: '计划共 3 步 · 已完成',
      steps: [],
      cursor: { stepIndex: 3, currentKey: 'game_implement', round: 1, state: 'DONE' }
    }), '计划共 3 步 · 已完成'),
    event(26, 'assistant', '')
  ]
}

/** 首轮 trace：判路由 + 只派了询问者（耗时 5.8s）。 */
function askRoundSpans(): ObsSpan[] {
  return [
    span({
      id: 1,
      seq: 1,
      spanType: 'ROUTE',
      name: 'router-then-sequence',
      agentName: '游戏研发团队',
      routeDecision: JSON.stringify([{ route_key: 'game_ask_language', sub_query: '确认实现语言' }]),
      startTime: '2026-11-27 03:43:54',
      endTime: '2026-11-27 03:44:00',
      latencyMs: 5800
    }),
    span({
      id: 2,
      seq: 2,
      parentId: 1,
      name: '询问实现语言',
      agentId: 71,
      agentName: '询问实现语言',
      startTime: '2026-11-27 03:43:54',
      endTime: '2026-11-27 03:43:59',
      latencyMs: 5200
    })
  ]
}

/** 续跑 trace：根步骤 resume-sequence，设计 + 实现依次上场（标题是这句回复）。 */
function resumeRoundSpans(): ObsSpan[] {
  return [
    span({
      id: 11,
      seq: 11,
      spanType: 'ROUTE',
      name: 'resume-sequence',
      agentName: '游戏研发团队',
      startTime: '2026-11-27 03:44:33',
      endTime: '2026-11-27 03:45:10',
      latencyMs: 37000
    }),
    span({
      id: 12,
      seq: 12,
      parentId: 11,
      name: '游戏玩法设计',
      agentId: 72,
      agentName: '游戏玩法设计',
      startTime: '2026-11-27 03:44:33',
      endTime: '2026-11-27 03:44:48',
      latencyMs: 14800
    }),
    span({
      id: 13,
      seq: 13,
      parentId: 11,
      name: '游戏实现',
      agentId: 73,
      agentName: '游戏实现',
      startTime: '2026-11-27 03:44:48',
      endTime: '2026-11-27 03:45:10',
      latencyMs: 22200
    })
  ]
}

/**
 * 造一条本轮 trace。
 *
 * @param traceId 主键
 * @param title   标题（首轮＝原问，续跑＝这句回复）
 * @param spans   步骤树
 * @param start   开始时间
 * @param end     结束时间
 * @return 前端视图模型
 */
function turnTrace(traceId: string, title: string, spans: ObsSpan[], start: string, end: string): MaTurnTrace {
  return {
    traceId,
    sessionId: 740,
    title,
    status: 'OK',
    startTime: start,
    endTime: end,
    latencyMs: 5800,
    spans,
    model: buildOrchestrationLane(spans),
    loading: false,
    error: ''
  }
}

test('续跑 trace 并回同一轮：设计 / 实现上场，路由已完成不再翻回运行中', () => {
  const turns = turnsFromEvents(resumedThreeMemberEvents())
  assert.equal(turns.filter((turn) => turn.role === 'assistant').length, 1, '续跑不新开助手轮')
  const traces = [
    turnTrace('t-ask', '做一局井字棋；要有 3×3 棋盘、双方轮流、已下棋格不能再点、能分出胜负或平局、有再来一局',
      askRoundSpans(), '2026-11-27 03:43:54', '2026-11-27 03:44:00'),
    turnTrace('t-resume', 'HTML/CSS/JavaScript 单页', resumeRoundSpans(),
      '2026-11-27 03:44:33', '2026-11-27 03:45:10')
  ]
  const groups = buildMaRunGroups(turns, traces)
  assert.equal(groups.length, 1, '一条提问只应有一轮')

  const group = groups[0]
  assert.equal(group.traces?.length, 2, '续跑那条 trace 必须并回本轮')
  // 计划卡仍是同一张，光标走到第 3 步并收成完成
  assert.equal(group.plan?.planId, 'ma-9-0-root-740')
  assert.equal(group.plan?.cursor?.stepIndex, 3)
  assert.equal(group.plan?.state, 'DONE')

  // 路由卡：已完成 5.8s，命中仍是询问者；不能因为本轮还在流式就翻回运行中
  const router = group.cards.find((card) => card.kind === 'router')
  assert.ok(router)
  assert.equal(router.status, 'success', `已完成的路由不得翻回运行中：${router.status}`)
  assert.equal(router.summary, '命中：询问实现语言', router.summary)
  assert.ok(router.durationMs >= 5000 && router.durationMs < 7000, `路由耗时应是首段的 5.8s：${router.durationMs}`)

  // 三位成员按计划顺序各出一张卡
  const agents = group.cards.filter((card) => card.kind === 'agent')
  assert.deepEqual(agents.map((card) => card.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现'], '续跑那两位必须上场')
  agents.forEach((card) => assert.equal(card.status, 'success', `${card.title} 应已完成`))

  // 正文分得清是谁写的：设计稿在设计者卡上，代码在实现者卡上，不再拼成一段
  assert.match(agents[1].answer || '', /验收标准/, '设计稿必须挂设计者自己的卡')
  assert.match(agents[2].answer || '', /<!DOCTYPE html>/, '实现正文必须挂实现者自己的卡')
  assert.equal(group.answer, '', '多成员计划不再把正文拼成一段总答')
})

test('点选续跑时（本轮仍流式）已完成的路由保持完成，不显示「进行中 5.8s」', () => {
  const turns = turnsFromEvents(resumedThreeMemberEvents())
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  // 模拟点选那一刻：同一张助手轮被标成流式（sendReplyInTurn 原位续跑）
  assistant.status = 'streaming'
  assistant.phase = 'answering'
  // 续跑那一段的 trace 还没采到：只有首轮 trace
  const groups = buildMaRunGroups(turns, [
    turnTrace('t-ask', '做一局井字棋；要有 3×3 棋盘、双方轮流、已下棋格不能再点、能分出胜负或平局、有再来一局',
      askRoundSpans(), '2026-11-27 03:43:54', '2026-11-27 03:44:00')
  ])
  const router = groups[0].cards.find((card) => card.kind === 'router')
  assert.ok(router)
  assert.equal(router.status, 'success', '续跑期间不得把已完成的路由翻回运行中')
  assert.equal(router.summary, '命中：询问实现语言', router.summary)
})

/* ------------------------------------------------------------------ *
 * 停等收口：点选 / 答复后选项立刻收起，询问者收成「已答复」
 * ------------------------------------------------------------------ */

test('回放：等待选项被 replied CHOICE 覆盖成回执，不再摆出未选择时的提问区', () => {
  const turns = turnsFromEvents(resumedThreeMemberEvents())
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  const group = buildMaRunGroups(turns, [])[0]
  assert.ok(group)
  // 同一条未选择 -> 已答复的事件序列：只留一块，最终是回执而不是 chips
  assert.equal(
    assistant.blocks.filter((block) => block.kind === 'choice').length,
    1,
    '同一轮只保留一条选项块，回执原位覆盖，不堆第二块'
  )
  assert.ok(group.choice, '本轮应有选项回执')
  assert.equal(group.choice?.reply, 'HTML/CSS/JavaScript 单页', '回执要带上所选那一项')
  assert.notEqual(group.choice?.waiting, true, '已答复后不再是等待态')
  assert.equal(group.choice?.options.length, 0, '已答复后选项必须清空，不能再点')
  // 收口后设计 / 实现照常上场，正文仍挂各自的卡
  const agents = group.cards.filter((card) => card.kind === 'agent')
  assert.deepEqual(agents.map((card) => card.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现'], '后续成员必须按计划上场')
  assert.match(agents[1].answer || '', /验收标准/, '设计稿仍挂设计者卡')
  assert.match(agents[2].answer || '', /<!DOCTYPE html>/, '实现正文仍挂实现者卡')
})

test('直播点选 / 输入答复：两页都在开流前把等待选项收口成已答复（源码契约）', () => {
  /*
   * 后端 replied CHOICE 要等整轮结束才随回放回来；直播这几秒到几十秒里
   * 前端必须先在等待那一轮就地收口，否则选项卡会一直挂着等第二次点击。
   */
  const panel = readSrc('src/components/runtime/TrialPanel.vue')
  assert.match(panel, /isCurrentWaitingChoice\(turns\.value, choice\?\.choiceEventId\)/,
    'MA 调试页只收口当前等待的那一张')
  assert.match(panel, /markWaitingChoiceReplied\(replyTurn, content, choice\?\.choiceEventId\)/,
    'MA 调试页续跑前必须先按被点卡主键收口等待选项')

  const chat = readSrc('src/components/runtime/workbench/useWorkbenchChat.ts')
  assert.match(chat, /isCurrentWaitingChoice\(turns\.value, payload\.choiceEventId\)[\s\S]*?markWaitingChoiceReplied\(waitingTurn, text, payload\.choiceEventId\)/,
    '对话页点选续跑同样按被点卡主键收口')

  // 回执复用共享 ChoiceChips 的 reply 能力，不新造 MA 专用选项组件
  const flow = readSrc('src/components/runtime/ma/MaRunFlow.vue')
  assert.match(flow, /:reply="group\.choice\.reply"/)
  assert.match(flow, /:waiting="group\.choice\.waiting === true"/)
})

/* ------------------------------------------------------------------ *
 * 右栏收口：本轮计划方案只留计划卡，其余轮次仍保留执行明细
 * ------------------------------------------------------------------ */

test('右栏只留本轮执行计划：方案一进来就不露旧明细，单 Agent / 未开计划仍保留', () => {
  const chain = readSrc('src/components/runtime/ma/MaRunChain.vue')
  // 会话方案已开本轮计划就先收口：计划帧没到也不能回退到旧明细
  assert.match(chain, /roundPlanScheme\?: boolean/, '右栏要能独立于计划帧知道方案已开本轮计划')
  assert.match(
    chain,
    /props\.roundPlanScheme === true \|\| \(props\.schemeRun === true && !!roundPlan\.value\)/,
    '计划方案先收口，方案运行页 + 带名单计划作兜底'
  )
  // 页头（含「明细 | 链路」切换）不渲染，避免留下空标题 / 空 tab
  assert.match(chain, /<header v-if="!planOnly" class="ma-chain__head">/, '只留计划卡时不得渲染页头')
  // 明细 / 链路两段整段不渲染
  assert.match(chain, /<template v-if="!planOnly">/, '只留计划卡时不得渲染逐步日志')
  // 计划帧未到时只留空的计划位，不退回旧明细
  assert.match(chain, /v-else-if="planOnly"[\s\S]*?is-placeholder/, '计划帧未到先留空计划位')
  // 计划卡占满整列，且不压着一条空的分隔线
  assert.match(chain, /ma-chain__plan\.is-only/, '计划卡要占满右栏')
  // 失败 / 无权 / 加载等空态仍挂在原明细段里，不被误当计划卡
  assert.match(chain, /const roundPlan = computed/, '右栏计划卡仍只认 members')

  // 方案运行页把会话上的开关透进来；单 Agent 与未开计划方案为 false，仍走原明细
  const panel = readSrc('src/components/runtime/TrialPanel.vue')
  assert.match(panel, /<MaRunChain[\s\S]*?:scheme-run="maMode"/, '方案运行页要告诉右栏自己是虚拟根')
  assert.match(panel, /:round-plan-scheme="session\?\.roundPlanEnabled === true"/,
    '右栏按会话方案开关决定是否计划卡模式')
})

test('工作台对话页不常驻计划浮卡：右上角仍只走原明细动态进出', () => {
  const chat = readSrc('src/components/runtime/workbench/WorkbenchChat.vue')
  // 对话页右上角不再挂「本轮执行计划」浮卡；计划卡只留在方案运行页 / 调试页右栏
  assert.doesNotMatch(chat, /wb-plan-float/, '对话页不得再常驻计划卡浮层')
  assert.doesNotMatch(chat, /lastRoundPlanOf\(turns\.value\)/, '对话页不另算一份计划卡投影')
  // 准入仍只认 trace：刷新、回放不会因为本轮有名单就弹一张常驻计划卡
  assert.match(chat, /const canInspect = computed\(\(\) => routerTrace\.value != null\)/, '浮层准入仍只认 trace')
  // 运行中仍是紧凑状态卡，结束后仍是完整泳道，2s 留观由原逻辑负责
  assert.match(chat, /<InspectCompactCard[\s\S]*?v-if="inspectMode === 'compact'"/, '执行中仍走原紧凑状态卡')
  assert.match(chat, /<RouterExecutionCard[\s\S]*?v-else-if="routerTrace\?\.model\?\.hasRouterTrace"/,
    '结束后仍走原完整泳道')
  // 方案运行页 / MA 调试页右栏继续只留本轮执行计划卡，这一条不能回退
  const chain = readSrc('src/components/runtime/ma/MaRunChain.vue')
  assert.match(chain,
    /props\.roundPlanScheme === true \|\| \(props\.schemeRun === true && !!roundPlan\.value\)/,
    '右栏计划卡模式不回退')
})

test('中断收成 CANCELLED：右栏不写执行中，成员头像不再转', () => {
  // 计划先执行中，再被停止：同一 planId 原位合并，不能留一张仍在跑的计划卡
  const memberId = 'p-0-root-game_ask_language'
  const turns = turnsFromEvents([
    event(1, 'user', '做一个井字棋小游戏'),
    event(2, 'plan', planJson(), '计划共 2 步 · 执行中'),
    event(3, 'participant', participantJson({
      id: memberId, name: '询问实现语言', routeKey: 'game_ask_language', depth: 0
    }), '询问实现语言'),
    // 中断收口：成员终态 aborted；整轮 ERROR 也会补一句「已中断」，投影只能留一行
    event(4, 'participant', JSON.stringify({
      id: memberId, name: '询问实现语言', kind: 'agent', depth: 0, state: 'aborted', note: '已中断'
    }), '已中断'),
    event(5, 'error', '已中断', '已中断'),
    event(6, 'plan', planJson({
      state: 'CANCELLED',
      summary: '计划已结束',
      cursor: { stepIndex: 1, currentKey: 'game_ask_language', round: 1, state: 'CANCELLED' }
    }), '计划已结束')
  ])
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  const plan = turnSections(assistant.blocks).plan
  assert.equal(plan?.state, 'CANCELLED', '计划不能停在执行中')
  assert.equal(plan?.cursor?.state, 'CANCELLED', '光标要收成取消')
  assert.equal(planStateText('CANCELLED'), '已结束', '中断不是失败，也不是已完成')

  const round = buildMaRoundConversation({ turn: assistant, plan, expectScheme: true })
  const members = (round?.messages || []).filter((message) => message.kind === 'member')
  assert.ok(members.length, '中断后成员卡仍在，保留已中断说明')
  members.forEach((message) => assert.notEqual(message.card.pending, true, '任何成员都不能再转圈'))
  assert.deepEqual(members[0].card.errors, ['已中断'], '「已中断」只能出现一次')
})

test('lastRoundPlanOf 只认最后一轮助手消息，且必须有成员名单', () => {
  // 本轮名单计划：返回计划卡
  const planned = turnsFromEvents(firstRoundEvents())
  const plan = lastRoundPlanOf(planned)
  assert.equal(plan?.planId, 'ma-9-0-root-13')
  assert.equal(plan?.members?.length, 2)

  // 名单为空（单 Agent P&E）→ 不算「本轮计划方案」，右栏保持原明细
  const noMembers = turnsFromEvents([
    event(1, 'user', '拆一下步骤'),
    event(2, 'plan', planJson({ members: [] }), '计划共 2 步 · 执行中')
  ])
  assert.equal(lastRoundPlanOf(noMembers), undefined, '单 Agent 计划卡不得进右栏')

  // 最后一轮是工作流 / 无计划：不拿上一轮的计划顶替「本轮」
  const trailingFlow: ChatTurn[] = [
    ...planned,
    {
      key: 'u2',
      role: 'user',
      text: '换工作流',
      blocks: [],
      phase: 'done',
      status: 'done',
      startTime: 0
    },
    {
      key: 'a2',
      role: 'assistant',
      text: '',
      blocks: [{ kind: 'route', text: '运行工作流', participantKind: 'workflow' }],
      phase: 'answering',
      status: 'streaming',
      startTime: 0
    }
  ]
  assert.equal(lastRoundPlanOf(trailingFlow), undefined, '没有名单的轮次不得套用本刀')
})

/* ------------------------------------------------------------------ *
 * 收尾对齐：本地多一句没落库的提问时，规划条仍取回放
 * ------------------------------------------------------------------ */

test('收尾对齐：回放少一句用户提问时，第一轮规划条与补人后的新规划仍取回放', () => {
  /*
   * 场景：本地这一轮之外还夹着一句在落库前失败的提问（库里没有 USER 事件），
   * 收尾对齐时回放里的用户提问比本地少。旧逻辑整份跳过合并，页面停在直播投影上：
   * 直播那一拍的规划条 / 补人后的新规划与刷新回放不一致。这里钉住「仍取回放」。
   */
  const route = [
    { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' },
    { key: 'game_implement', title: '游戏实现', role: 'WORK' },
    { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' }
  ]
  // 回放：提议帧带着重排路线与补人键（后端随落库一起给出）
  const replay = turnsFromEvents([
    event(1, 'user', '做一个井字棋小游戏'),
    event(2, 'plan', planJson({ addedKeys: ['game_implement'], replannedRoute: route }))
  ])
  // 直播：同一轮旧口径（不带重排路线 / 补人键），模拟直播那一拍与回放的差异
  const live = turnsFromEvents([
    event(1, 'user', '做一个井字棋小游戏'),
    event(2, 'plan', planJson())
  ])
  const replayAssistant = replay.find((turn) => turn.role === 'assistant') as ChatTurn
  const liveAssistant = live.find((turn) => turn.role === 'assistant') as ChatTurn
  const liveUser = live.find((turn) => turn.role === 'user') as ChatTurn

  const liveRound = buildMaRoundConversation({
    turn: liveAssistant,
    plan: turnSections(liveAssistant.blocks).plan
  })
  assert.ok(liveRound)
  assert.equal(liveRound.messages.filter((message) => (message.replannedProgress?.length || 0) > 0).length, 0,
    '直播那一拍缺重排路线，补人后的新规划此时还看不见')

  // 本地时间线多出那句落库前失败的提问（以及它带出的失败轮）
  const local: ChatTurn[] = [
    liveUser,
    liveAssistant,
    {
      key: 'wb-u-lost',
      role: 'user',
      text: '这句在落库前失败',
      blocks: [],
      phase: 'done',
      status: 'done',
      startTime: 0
    }
  ]

  const merged = alignTurnsAfterRun(local, replay, true)
  const mergedAssistant = merged.find((turn) => turn.role === 'assistant') as ChatTurn
  const mergedRound = buildMaRoundConversation({
    turn: mergedAssistant,
    plan: turnSections(mergedAssistant.blocks).plan
  })
  const replayRound = buildMaRoundConversation({
    turn: replayAssistant,
    plan: turnSections(replayAssistant.blocks).plan
  })
  assert.ok(mergedRound)
  assert.ok(replayRound)

  // 规划条与补人后的新规划逐项与刷新回放一致
  assert.deepEqual(mergedRound.progress, replayRound.progress, '第一轮规划条取回放')
  assert.deepEqual(
    mergedRound.messages.map((message) => message.replannedProgress?.map((step) => step.title)),
    replayRound.messages.map((message) => message.replannedProgress?.map((step) => step.title)),
    '补人后挂在提议正文处的新规划取回放'
  )
  assert.deepEqual(mergedRound.progress.map((step) => step.title), ['询问实现语言', '游戏玩法设计'],
    '第一轮规划条仍只画开跑成员')
  assert.equal(merged.some((turn) => turn.text === '这句在落库前失败'), false,
    '没落库的那句不保留，也不作为留整份直播的理由')
})
