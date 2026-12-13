/**
 * 第一轮规划条冻结在开场计划：序号按开场顺序、确认补人后状态不再跟着走（node:test，无浏览器）。
 * 所属域：runtime（前端展示）。
 *
 * <p>覆盖验收点：
 * <ol>
 *   <li>确认补人后仍是开场成员，序号按开场顺序是 1、2，不是补人后成员表下标留下的 1、3；</li>
 *   <li>确认补人后状态停在那一刻，后面的复检 / 执行不再改这条；</li>
 *   <li>检查没通过才补人时，这道检查不显示成已完成；</li>
 *   <li>直播逐帧合并、跑完不刷新、刷新回放三条路径结果一致；</li>
 *   <li>补人提议正文处的新规划展示不变。</li>
 * </ol>
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-round-opening-freeze.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import type { AssistantBlock, ChatTurn, TrialEvent, TrialPlanView } from '../src/types/runtime.ts'
import {
  assistantTurn,
  parsePlan,
  parseStep,
  turnsFromEvents,
  upsertPlan,
  upsertStep
} from '../src/components/runtime/trialMessages.ts'
import { buildMaRoundConversation } from '../src/components/runtime/ma/maRoundConversation.ts'

/** 本轮计划 id：与后端 planId 同形。 */
const PLAN_ID = 'ma-9-1-game_team-7'

/** 开场两位：执行 + 闸门检查。 */
const OPENING = [
  { key: 'game_implement', title: '游戏实现', role: 'WORK' },
  { key: 'game_check', title: '质量守门人', role: 'GATE' }
]

/** 动态补上的一位（确认后插在开场两位中间，正是原来 1、3 的成因）。 */
const ADDED = { key: 'compat_check', title: '兼容性验证', role: 'WORK' }

/**
 * 本轮计划 JSON：与后端 PlanJson 同形。
 *
 * @param patch 覆盖项
 * @return 计划 JSON 文本
 */
function planJson(patch: Record<string, unknown> = {}): string {
  return JSON.stringify({
    planId: PLAN_ID,
    version: 1,
    state: 'EXECUTING',
    summary: '计划共 2 步 · 执行中',
    members: OPENING,
    steps: [
      { seq: 1, title: '游戏实现', detail: '写出第一版' },
      { seq: 2, title: '质量守门人', detail: '检查是否通过' }
    ],
    cursor: { stepIndex: 1, currentKey: 'game_implement', round: 1, state: 'EXECUTING' },
    ...patch
  })
}

/** 第 2 版计划：补上的人插在中间，旧口径下开场两位会读成 1、3。 */
const CONFIRMED_PLAN = {
  version: 2,
  members: [OPENING[0], ADDED, OPENING[1]],
  addedKeys: [ADDED.key],
  summary: '计划共 3 步 · 执行中',
  steps: [],
  cursor: { stepIndex: 3, currentKey: 'compat_check', round: 1, state: 'EXECUTING' },
  replannedRoute: [OPENING[0], ADDED, OPENING[1]]
}

/**
 * 一条 STEP 帧 JSON。
 *
 * @param seq     计划步序号
 * @param title   成员展示名
 * @param key     成员 key
 * @param state   STEP 状态
 * @return STEP JSON 文本
 */
function stepJson(seq: number, title: string, key: string, state: string): string {
  return JSON.stringify({
    seq,
    title,
    state,
    text: '',
    line: `第 ${seq}/2 步 · ${title} · ${state === 'DONE' ? '已完成' : '执行中'}`,
    planId: PLAN_ID,
    memberKey: key,
    round: 1,
    dispatchId: `${PLAN_ID}#${seq}@1`
  })
}

/**
 * 构造一条落库事件；只填用例关心的字段。
 *
 * @param seq       事件序号
 * @param eventType 事件类型
 * @param content   事件正文
 * @return 落库事件
 */
function event(seq: number, eventType: string, content: string): TrialEvent {
  return { id: seq, sessionId: 9, seq, eventType, contentText: content, summary: '' }
}

/**
 * 一整轮「实现 → 检查不通过 → 提议补人 → 确认补人 → 新人执行 → 检查复检通过」的事件。
 *
 * <p>确认补人那一刻：实现已完成、检查仍是执行中（检查交出「不通过」后停住，没有 STEP DONE）。
 * 之后的复检通过只发生在确认之后，第一轮规划条不应因此把检查改写成已完成。
 *
 * @return 按 seq 排列的落库事件
 */
function openingFreezeEvents(): TrialEvent[] {
  return [
    event(1, 'user', '做一局井字棋，检查要能通过'),
    event(2, 'plan', planJson()),
    event(3, 'step', stepJson(1, '游戏实现', 'game_implement', 'RUNNING')),
    event(4, 'step', stepJson(1, '游戏实现', 'game_implement', 'DONE')),
    // 光标推进到检查
    event(5, 'plan', planJson({
      steps: [],
      cursor: { stepIndex: 2, currentKey: 'game_check', round: 1, state: 'EXECUTING' }
    })),
    event(6, 'step', stepJson(2, '质量守门人', 'game_check', 'RUNNING')),
    // 提议：成员表仍是开场两位，只有路线与补人键先到（用户还没确认）
    event(7, 'plan', planJson({
      steps: [],
      addedKeys: [ADDED.key],
      replannedRoute: [OPENING[0], ADDED, OPENING[1]],
      cursor: { stepIndex: 2, currentKey: 'game_check', round: 1, state: 'EXECUTING' }
    })),
    // 确认补人：成员表长大，第一版规划条在这一帧冻结
    event(8, 'plan', planJson(CONFIRMED_PLAN)),
    event(9, 'step', stepJson(3, '兼容性验证', 'compat_check', 'RUNNING')),
    event(10, 'step', stepJson(3, '兼容性验证', 'compat_check', 'DONE')),
    // 复检通过：检查晚到的 DONE 不能把第一轮规划条上那道检查改写成已完成
    event(11, 'step', stepJson(4, '质量守门人', 'game_check', 'DONE')),
    event(12, 'plan', planJson({
      ...CONFIRMED_PLAN,
      state: 'DONE',
      summary: '计划共 4 步 · 已完成',
      cursor: { stepIndex: 3, currentKey: 'compat_check', round: 2, state: 'DONE' }
    }))
  ]
}

/**
 * 取本轮助手轮的投影规划条。
 *
 * @param events   回放事件
 * @param streaming 是否按「这一轮还在跑 / 等用户确认」投影（停等中的轮次）
 * @return 第一轮规划条
 */
function progressOfReplay(events: TrialEvent[], streaming = false) {
  const turn = turnsFromEvents(events).find((item) => item.role === 'assistant')
  assert.ok(turn, '回放应有助手轮')
  if (streaming) {
    // 停等中这一轮还没收口：整轮终态会把未完成的成员一律折成已完成
    turn.status = 'streaming'
    turn.phase = 'answering'
  }
  const plan = turn.blocks.find((block) => block.kind === 'plan')?.plan
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation, '方案轮应产出投影')
  return conversation.progress
}

/**
 * 把同一串事件按直播口径逐帧合并（计划 / 步骤两类帧，规划条只依赖这两类）。
 *
 * @param events 回放事件
 * @return 直播口径的第一轮规划条
 */
function progressOfLive(events: TrialEvent[]) {
  const turn = assistantTurn('wb-a-live', 'streaming')
  for (const item of events) {
    if (item.eventType === 'plan') {
      const plan = parsePlan(item.contentText)
      assert.ok(plan, '计划帧应能解析')
      // 直播 onPlan 只挑字段，不带 stepStates：状态由 STEP 帧逐条合并
      upsertPlan(turn, {
        planId: plan.planId,
        state: plan.state,
        summary: plan.summary,
        steps: plan.steps || [],
        version: plan.version,
        members: plan.members,
        gates: plan.gates,
        join: plan.join,
        dependencyDispatch: plan.dependencyDispatch,
        replannedRoute: plan.replannedRoute,
        addedKeys: plan.addedKeys,
        cursor: plan.cursor
      })
      continue
    }
    if (item.eventType === 'step') {
      const step = parseStep(item.contentText)
      assert.ok(step, '步骤帧应能解析')
      upsertStep(turn, step)
    }
  }
  const plan = turn.blocks.find((block) => block.kind === 'plan')?.plan
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation, '直播轮应产出投影')
  return conversation.progress
}

test('确认补人：序号按开场顺序 1、2，不取补人后成员表下标变成 1、3', () => {
  const progress = progressOfReplay(openingFreezeEvents())
  assert.deepEqual(progress.map((step) => step.title), ['游戏实现', '质量守门人'],
    '第一轮规划条仍是开场成员，补上的人不画进去')
  assert.deepEqual(progress.map((step) => step.seq), [1, 2], '序号按开场顺序重排，不是 1、3')
})

test('确认补人：状态停在确认那一刻，后面复检通过也改不动这条', () => {
  const progress = progressOfReplay(openingFreezeEvents())
  assert.deepEqual(progress.map((step) => step.state), ['done', 'current'],
    '实现已完成、检查停在确认补人时的执行中')
  assert.notEqual(progress[1].state, 'done', '检查没通过就补人，这道检查不能显示成已完成')
})

test('确认补人之前：这条仍按开场计划自己的进度显示', () => {
  const events = openingFreezeEvents()
  // 只回放到提议帧（第 7 条）：用户还没确认补人，这一轮还停在等确认，规划条跟着检查走到第 2 步
  const before = progressOfReplay(events.slice(0, 7), true)
  assert.deepEqual(before.map((step) => step.title), ['游戏实现', '质量守门人'])
  assert.deepEqual(before.map((step) => step.seq), [1, 2])
  assert.deepEqual(before.map((step) => step.state), ['done', 'current'],
    '未确认时仍按开场计划自己的进度显示')
})

test('直播、跑完不刷新、刷新回放：这条的人数 / 顺序 / 序号 / 状态一致', () => {
  const events = openingFreezeEvents()
  const replay = progressOfReplay(events)
  const live = progressOfLive(events)
  assert.deepEqual(live, replay, '直播逐帧合并与刷新回放必须得到同一份规划条')

  // 确认补人刚落下（第 8 条）时与跑完之后（含复检通过）回放同一份：状态确实冻住了
  const justConfirmed = progressOfReplay(events.slice(0, 8))
  assert.deepEqual(justConfirmed, replay, '确认那一刻与跑完之后这条必须一致')
})

test('补人提议正文处的新规划展示不变：仍只挂在提议短句上', () => {
  /*
   * 提议短句 + 确认卡按真实落库形状给：路线小行读 plan.replannedRoute，
   * 第一轮规划条读冻结快照，两者互不串位。
   */
  const noteId = `${PLAN_ID}-add-propose-2`
  const plan: TrialPlanView = {
    planId: PLAN_ID,
    state: 'EXECUTING',
    summary: '计划共 3 步 · 执行中',
    steps: [],
    version: 2,
    members: [OPENING[0], ADDED, OPENING[1]],
    replannedRoute: [OPENING[0], ADDED, OPENING[1]],
    addedKeys: [ADDED.key],
    openingBar: { members: OPENING, stepStates: { game_implement: 'DONE', game_check: 'RUNNING' } },
    cursor: { stepIndex: 3, currentKey: 'compat_check', round: 1, state: 'EXECUTING' }
  }
  const blocks: AssistantBlock[] = [
    { kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' },
    { kind: 'route', text: '本轮计划 1/2 · 游戏实现（game_implement）', participantName: '游戏实现' },
    { kind: 'assistant', text: '已交付第一版井字棋', participantName: '游戏实现' },
    { kind: 'route', text: '本轮计划 2/2 · 质量守门人（game_check）', participantName: '质量守门人' },
    { kind: 'assistant', text: '兼容性未验证，不通过', participantName: '质量守门人' },
    {
      kind: 'route',
      text: '现有名单补不上缺口，准备补上「兼容性验证」。确认后计划升到第 2 版。\n\n'
        + '1. 游戏实现（已完成）\n2. **兼容性验证（准备补上）**\n3. 质量守门人（检查）',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId
    },
    {
      kind: 'choice',
      text: '',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId,
      choice: {
        question: '是否补上「兼容性验证」并继续？',
        options: [
          { id: 'dynamic_add', label: '补上「兼容性验证」并继续' },
          { id: 'dynamic_skip', label: '不补' }
        ],
        reply: '补上「兼容性验证」并继续',
        waiting: false,
        eventId: 501
      }
    }
  ]
  const turn = assistantTurn('wb-a-1', 'done')
  turn.blocks = blocks
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  const head = conversation.messages.find((message) => message.head === true)
  assert.ok(head)
  assert.equal(head.replannedProgress, undefined, '开场方案头不挂第二条规划条')
  assert.deepEqual(conversation.progress.map((step) => step.title), ['游戏实现', '质量守门人'])
  const note = conversation.messages.find((message) => message.addProposal === true)
  assert.ok(note, '补人提议短句仍在')
  assert.deepEqual(note.replannedProgress?.map((step) => step.title),
    ['游戏实现', '兼容性验证', '质量守门人'], '重排路线只挂在提议正文处，按后端路线顺序')
  assert.deepEqual(note.replannedProgress?.map((step) => step.seq), [1, 2, 3], '路线小行按路线顺序编号')
})

test('场景通用：开场人数与补上的人无关，序号恒为开场顺序', () => {
  // 同一套规则换一份名单：开场三位、补一位插在中间，规划条仍按开场顺序 1、2、3
  const opening = [
    { key: 'a', title: '甲', role: 'WORK' },
    { key: 'b', title: '乙', role: 'WORK' },
    { key: 'c', title: '丙', role: 'GATE' }
  ]
  const turn = assistantTurn('wb-a-generic', 'done')
  upsertPlan(turn, { planId: 'ma-generic-1', state: 'EXECUTING', summary: '', steps: [], members: opening })
  upsertStep(turn, { seq: 1, title: '甲', state: 'DONE', text: '', planId: 'ma-generic-1', memberKey: 'a' })
  upsertStep(turn, { seq: 2, title: '乙', state: 'RUNNING', text: '', planId: 'ma-generic-1', memberKey: 'b' })
  // 补一位插在第一位与第二位之间
  upsertPlan(turn, {
    planId: 'ma-generic-1',
    state: 'EXECUTING',
    summary: '',
    steps: [],
    version: 2,
    members: [opening[0], { key: 'x', title: '新人', role: 'WORK' }, opening[1], opening[2]],
    addedKeys: ['x']
  })
  const plan = turn.blocks.find((block) => block.kind === 'plan')?.plan
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  assert.deepEqual(conversation.progress.map((step) => step.title), ['甲', '乙', '丙'], '补上的人不画进去')
  assert.deepEqual(conversation.progress.map((step) => step.seq), [1, 2, 3], '序号按开场顺序')
  assert.deepEqual(conversation.progress.map((step) => step.state), ['done', 'current', 'pending'])
})


