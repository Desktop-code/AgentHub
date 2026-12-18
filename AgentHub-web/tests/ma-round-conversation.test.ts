/**
 * 方案本轮计划的对话投影：轻量进度 / 署名消息 / 方案主短交接 / 回执归属。
 * 所属域：runtime（前端展示）。
 *
 * 覆盖：进度只有名单、成员各一条署名消息、回执跟询问者、交接机械生成、
 * 单 Agent P&E 不受影响、两页共用同一份投影。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-round-conversation.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import type { AssistantBlock, ChatTurn, TrialEvent, TrialPlanView } from '../src/types/runtime.ts'
import {
  buildMaRoundConversation,
  type MaRoundConversation
} from '../src/components/runtime/ma/maRoundConversation.ts'
import { buildMaEntrySegment } from '../src/components/runtime/ma/maEntrySegment.ts'
import { buildChatRows } from '../src/components/runtime/chatRowModel.ts'
import { answerClampOf, showsThoughtToggle, tableFoldedByDefault } from '../src/components/runtime/workbench/workbenchContentBox.ts'
import { memberAnswerView, settledExpandAction } from '../src/components/runtime/workbench/chat/memberAnswerView.ts'
import {
  appendParticipantBegin,
  appendParticipantEnd,
  appendRoute,
  appendText,
  assistantTurn as liveTurn,
  turnsFromEvents
} from '../src/components/runtime/trialMessages.ts'

/** 前端工程根目录：源码契约断言读同一份仓内文件 */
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
 * 三位成员的本轮计划（已全部完成）。
 *
 * @param overrides 覆盖项
 * @return 计划视图
 */
function threeMemberPlan(overrides: Partial<TrialPlanView> = {}): TrialPlanView {
  return {
    planId: 'ma-plan-740',
    state: 'DONE',
    version: 1,
    summary: '计划共 3 步 · 已完成',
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
    cursor: { stepIndex: 3, currentKey: 'game_implement', round: 1, state: 'DONE' },
    ...overrides
  }
}

/**
 * 两人计划（实现 + 检查）：动态加人窄测用，名单只有第一版。
 *
 * @param overrides 覆盖项
 * @return 计划视图
 */
function twoMemberPlan(overrides: Partial<TrialPlanView> = {}): TrialPlanView {
  return {
    planId: 'ma-plan-740',
    state: 'EXECUTING',
    version: 1,
    summary: '计划共 2 步 · 执行中',
    members: [
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_check', title: '质量守门人', role: 'GATE' }
    ],
    steps: [
      { seq: 1, title: '游戏实现', detail: '按所选语言写代码' },
      { seq: 2, title: '质量守门人', detail: '验收交付' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_check', round: 1, state: 'EXECUTING' },
    ...overrides
  }
}

/**
 * 一整轮「问 → 询问 → 点选回执 → 设计 → 实现」的助手块。
 *
 * @return 按事件顺序排列的块
 */
function roundBlocks(): AssistantBlock[] {
  return [
    // 方案外壳身份：短交接署这个名字，不虚构新角色
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/3 · 询问实现语言（game_ask_language）', participantName: '询问实现语言' }),
    block({ kind: 'reasoning', text: '先确认用户想用哪种语言，避免实现方向跑偏。', participantName: '询问实现语言' }),
    block({ kind: 'assistant', text: '希望用哪种语言实现？', participantName: '询问实现语言' }),
    block({
      kind: 'choice',
      text: '',
      participantName: '询问实现语言',
      choice: {
        question: '希望用哪种语言实现？',
        options: [],
        reply: 'HTML/CSS/JavaScript 单页',
        waiting: false
      }
    }),
    block({ kind: 'route', text: '路由后串行 2/3 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'reasoning', text: '把井字棋的玩法与验收标准写清楚。', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '## 验收标准\n\n- 3×3 棋盘\n- 双方轮流', participantName: '游戏玩法设计' }),
    block({ kind: 'route', text: '路由后串行 3/3 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'reasoning', text: '按单页 HTML 输出可运行的井字棋。', participantName: '游戏实现' }),
    block({
      kind: 'tool',
      text: 'workspaceWriteFile',
      detail: '{"path":"tic-tac-toe.html"}',
      toolName: 'workspaceWriteFile',
      toolState: 'done',
      participantName: '游戏实现'
    }),
    block({ kind: 'assistant', text: '<!DOCTYPE html>\n<html lang="zh-CN"><body>井字棋</body></html>', participantName: '游戏实现' }),
    block({
      kind: 'file',
      text: 'tic-tac-toe.html',
      participantName: '游戏实现',
      file: { fileName: 'tic-tac-toe.html', size: 8600, downloadUrl: '/f/1' }
    })
  ]
}

/**
 * 造一轮已完成的助手消息。
 *
 * @param blocks 块列表
 * @return 助手轮
 */
function assistantTurn(blocks: AssistantBlock[]): ChatTurn {
  return {
    key: 'a-740',
    role: 'assistant',
    text: '',
    blocks,
    phase: 'done',
    status: 'done',
    startTime: 0
  }
}

/**
 * 构建用例里的完整投影。
 *
 * @param plan 计划；缺省用三位成员计划
 * @return 对话投影
 */
function conversationOf(plan: TrialPlanView = threeMemberPlan()): MaRoundConversation {
  const result = buildMaRoundConversation({ turn: assistantTurn(roundBlocks()), plan })
  assert.ok(result, '方案计划轮次应产出对话投影')
  return result
}

test('问题下只有一行名单进度：三步齐全、完成打勾，没有执行计划大卡', () => {
  const conversation = conversationOf()
  assert.deepEqual(conversation.progress.map((step) => step.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现'], '进度行直接吃计划的成员顺序')
  assert.deepEqual(conversation.progress.map((step) => step.state), ['done', 'done', 'done'],
    '计划完成后三步都应打勾')
  assert.deepEqual(conversation.progress.map((step) => step.seq), [1, 2, 3])
  assert.equal(conversation.planId, 'ma-plan-740')
  // 对话里只有成员发言与方案主交接，不出现路由 / 命中 / 派发卡片
  assert.deepEqual(
    [...new Set(conversation.messages.map((message) => message.kind))].sort(),
    ['handoff', 'member']
  )
})

test('进度随同一 planId 原位推进：当前步高亮、后续置灰，不新增第二条计划', () => {
  const plan = threeMemberPlan({
    state: 'EXECUTING',
    cursor: { stepIndex: 2, currentKey: 'game_play_design', round: 1, state: 'EXECUTING' }
  })
  // 光标停在第 2 步：实现者还没上场，块也只到设计者为止；整轮仍在流
  const conversation = buildMaRoundConversation({
    turn: { ...assistantTurn(roundBlocks().slice(0, 8)), status: 'streaming' as const, phase: 'answering' },
    plan
  })
  assert.ok(conversation)
  assert.equal(conversation.planId, 'ma-plan-740', '同一 planId 不换身份')
  assert.deepEqual(conversation.progress.map((step) => step.state), ['done', 'current', 'pending'],
    '第 1 步完成、第 2 步当前、第 3 步未开始')
  assert.deepEqual(conversation.messages.map((message) => message.title),
    ['游戏研发团队', '询问实现语言', '游戏研发团队', '游戏玩法设计'],
    '开场交接 → 询问者 → 中间交接 → 设计者；还没上场的实现者不出消息')
})

test('协调人没有方案身份时也不用角色词当标题，主交接块上的本名可以顶上', () => {
  const plan = threeMemberPlan()
  const withoutScheme = roundBlocks().filter((item) => item.participantKind !== 'scheme')
  const missing = buildMaRoundConversation({ turn: assistantTurn(withoutScheme), plan })
  assert.ok(missing)
  assert.notEqual(missing.mainName, '方案主')
  assert.equal(missing.messages.filter((message) => message.title === '方案主').length, 0)
  const roleWord = buildMaRoundConversation({
    turn: assistantTurn([
      block({
        kind: 'route',
        text: '路由到 方案主',
        participantKind: 'scheme',
        participantName: '方案主'
      }),
      ...withoutScheme
    ]),
    plan
  })
  assert.ok(roleWord)
  assert.notEqual(roleWord.mainName, '方案主', '角色词不能当展示名')

  const named = buildMaRoundConversation({
    turn: assistantTurn([
      block({
        kind: 'route',
        text: '无严重偏离，交给游戏玩法设计',
        participantKind: 'scheme-main',
        participantName: '游戏研发团队'
      }),
      ...withoutScheme
    ]),
    plan
  })
  assert.ok(named)
  assert.equal(named.mainName, '游戏研发团队', '主交接块上的 Agent 名就是协调人本名')
  assert.ok(named.messages.filter((message) => message.kind === 'handoff').every(
    (message) => message.card.roleLabel === '方案' && !(message.card.answer || '').includes('方案主')
  ))
})

test('虚拟根试跑：方案自己就是入口时，协调人标题取入口身份上的本名', () => {
  /*
   * 直接运行某个业务方案（MA 调试页试跑）时，时间线只有一条 kind=gateway 的 gw-ma-9，
   * 名字就是方案自己的名字；「路由到 方案」那条方案身份块永远不会出现。
   * 若投影只认 scheme 块，协调人卡片就只剩「方案」标签、标题空白。
   */
  const plan = threeMemberPlan({ planId: 'ma-9-0-root-2' })
  const events = [
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做个井字棋' },
    { id: 2, sessionId: 9, seq: 2, eventType: 'plan', contentText: JSON.stringify(plan) },
    {
      id: 3,
      sessionId: 9,
      seq: 3,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'gw-ma-9', name: '游戏研发团队', kind: 'gateway', depth: 0, begin: true })
    },
    {
      id: 4,
      sessionId: 9,
      seq: 4,
      eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-ask', name: '询问实现语言', kind: 'agent', routeKey: 'game_ask_language', depth: 0, begin: true
      })
    },
    { id: 5, sessionId: 9, seq: 5, eventType: 'route', contentText: '路由后串行 1/3 · 询问实现语言（game_ask_language）' },
    { id: 6, sessionId: 9, seq: 6, eventType: 'assistant', contentText: '希望用哪种语言实现？' }
  ]
  const turns = turnsFromEvents(events)
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  assert.equal(assistant.entryParticipantName, '游戏研发团队', '回放把入口名落到轮上')
  const planView = assistant.blocks.find((item) => item.kind === 'plan')?.plan
  assert.equal(planView?.planId, 'ma-9-0-root-2')

  const conversation = buildMaRoundConversation({ turn: assistant!, plan: planView! })
  assert.ok(conversation)
  assert.equal(conversation.mainName, '游戏研发团队', '入口身份与计划同属一个方案，入口名就是协调人本名')
  const opening = conversation.messages[0]
  assert.equal(opening.kind, 'handoff')
  assert.equal(opening.title, '游戏研发团队', '开场协调人卡片标题不是空的')
  assert.equal(opening.card.title, '游戏研发团队', '卡片标题同一份名字')
  assert.equal(opening.card.roleLabel, '方案', '本名旁边才是「方案」标签')
  assert.equal(opening.card.answer, '先交给询问实现语言', '交接短句保持机械写法')
  assert.equal(opening.card.answer.includes('方案主'), false, '短句里不写角色词')

  // 刷新回放：同一份事件重新解析再投影一次，名字不变
  const replayTurn = turnsFromEvents(events).find((turn) => turn.role === 'assistant')
  assert.ok(replayTurn)
  const replay = buildMaRoundConversation({ turn: replayTurn, plan: planView! })
  assert.ok(replay)
  assert.equal(replay.mainName, '游戏研发团队', '回放后标题仍是本名')
})

test('主页对话的入口名是智能网关：不拿它顶标题，方案身份块仍优先', () => {
  const plan = threeMemberPlan({ planId: 'ma-9-1-game_team-2' })
  const turn = assistantTurn(roundBlocks())
  turn.entryParticipantId = 'gw-ma-3'
  turn.entryParticipantName = '智能网关'

  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  assert.equal(conversation.mainName, '游戏研发团队', '入口与计划不属同一方案，仍读方案身份块')
  // 方案投影只管进方案之后：第一句就是方案头，入口由同一行上面的独立入口段表达
  assert.equal(conversation.messages[0].kind, 'handoff', '第一句就是方案头，入口不再塞进方案投影')
  assert.equal(conversation.messages[0].title, '游戏研发团队')
  assert.equal('entryFrom' in conversation.messages[0].card, false,
    '方案头卡片不再挂「由智能网关交来」角标')
  assert.equal(conversation.messages.some((message) => message.kind === ('entry' as never)), false,
    '不画旧的入口 Router 卡')

  // 回放缺方案身份块时也不能拿外层入口名冒充方案名（宁可留空，也不写错人）
  const withoutScheme = assistantTurn(roundBlocks().filter((item) => item.participantKind !== 'scheme'))
  withoutScheme.entryParticipantId = 'gw-ma-3'
  withoutScheme.entryParticipantName = '智能网关'
  const bare = buildMaRoundConversation({ turn: withoutScheme, plan })
  assert.ok(bare)
  assert.notEqual(bare.mainName, '智能网关')
  assert.equal(bare.messages.filter((message) => message.title === '智能网关').length, 0,
    '外层入口名不能写进方案头 / 成员署名')
})

test('直播与回放都记入口名：协调人标题刷新后不掉回空白（源码契约）', () => {
  // 回放：turnsFromEvents 从 gateway 帧同时写 id 与 name
  assert.match(readSrc('src/components/runtime/trialMessages.ts'),
    /assistant\.entryParticipantName = who\.name/)
  // 直播：对话页与 MA 调试页各自的 SSE 处理器都要在 gateway 帧补名字
  assert.match(readSrc('src/components/runtime/workbench/useWorkbenchChat.ts'),
    /live\.entryParticipantName = entryName/)
  const panel = readSrc('src/components/runtime/TrialPanel.vue')
  assert.match(panel, /live\.entryParticipantId = entryId/, '入口 id 与名字同一帧写入，投影据此确认入口就是本轮方案')
  assert.match(panel, /live\.entryParticipantName = entryName/)
  // 收尾合并：回放没写时沿用流式那一份，标题不在收口瞬间掉回空白
  assert.match(readSrc('src/components/runtime/trialMerge.ts'),
    /entryParticipantName: fresh\.entryParticipantName \|\| previous\.entryParticipantName/)
  // 投影：只在入口身份与计划同属一个方案时兜底，且排在已有取名路径之后
  const projection = readSrc('src/components/runtime/ma/maRoundConversation.ts')
  assert.match(projection, /entryIsOwnScheme\(turn, plan, schemeName\)/)
  // 只看 mainName 这一处赋值里的先后：入口兜底必须排在方案身份块 / 主交接块之后，
  // 别的地方（判断要不要画入口层）用到同一判据不算违规
  const schemeNameAt = projection.indexOf('const schemeName =')
  assert.ok(schemeNameAt > 0, '找得到方案本名取名入口')
  assert.ok(projection.indexOf('schemeMainNameOf(turn.blocks', schemeNameAt) > schemeNameAt)
  assert.ok(projection.indexOf('entryIsOwnScheme(turn, plan, schemeName)', schemeNameAt)
    > projection.indexOf('schemeMainNameOf(turn.blocks', schemeNameAt),
  '第三兜底排在方案身份块 / 主交接块之后')
  // 入口职责已从方案投影摘掉：不再接收 entryName，也不再产出 entryFrom
  assert.equal(projection.includes('entryName'), false, '方案投影不再接收 entryName')
  assert.equal(projection.includes('entryFrom'), false, '方案投影不再产出 entryFrom')
})

test('开场先由方案主点名第一位成员，再是本人署名消息', () => {
  const conversation = conversationOf()
  // 用户问题下面先是进度行，再是方案主的开场短交接（本人不写长正文）
  assert.equal(conversation.messages[0].kind, 'handoff')
  assert.equal(conversation.messages[0].title, '游戏研发团队', '开场署方案里的本名，不写角色词')
  assert.equal(conversation.messages[0].card.roleLabel, '方案', '「方案」只做标签')
  assert.equal(conversation.messages[0].card.answer, '先交给询问实现语言',
    '开场文案按第一位成员名字机械生成')
  assert.equal((conversation.messages[0].card.answer || '').includes('方案主'), false,
    '标题已经是本名时，交接句里不再写方案主')
  assert.ok(conversation.messages[0].card.answer.length < 30, '开场是短句，不是长篇派工')
  assert.equal(conversation.messages[1].kind, 'member')
  assert.equal(conversation.messages[1].title, '询问实现语言', '第一位成员随后自己上场')
  assert.equal(conversation.messages[0].streaming, false, '交接不随流式跟滚')
})

test('方案主规划思考挂在开场短交接下，成员思考仍各归各卡', () => {
  /*
   * 手测现场：方案主只出「先交给询问实现语言」，规划模型的思考在库里 / 消息流里都有，
   * 但中栏没并回方案头卡。这里按事件顺序复现：方案身份行 → 方案主思考 → 成员段。
   */
  const schemeLine = roundBlocks().find(
    (item) => item.kind === 'route' && item.participantKind === 'scheme'
  )!
  const planning = '先确认实现语言，再安排玩法设计与实现，避免直接写代码跑偏。'
  const blocks: AssistantBlock[] = [
    schemeLine,
    // 直播带方案署名；回放里同一条 reasoning 没有参与者身份，两种都要能归回方案头
    block({
      kind: 'reasoning',
      text: planning,
      participantName: '游戏研发团队',
      participantKind: 'scheme'
    }),
    ...roundBlocks().filter((item) => item !== schemeLine)
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan: threeMemberPlan() })
  assert.ok(conversation)
  const opening = conversation.messages[0]
  assert.equal(opening.kind, 'handoff', '开场仍是方案头')
  assert.equal(opening.card.answer, '先交给询问实现语言', '短交接句没有被规划思考替换')
  assert.ok(opening.card.steps.some(
    (step) => step.type === 'reasoning' && step.text.includes('先确认实现语言')
  ), '规划思考挂在方案头卡上，点开可看全文')
  const ask = conversation.messages.find((message) => message.title === '询问实现语言')
  assert.ok(ask, '第一位成员仍出自己的署名消息')
  assert.ok(!ask!.card.steps.some((step) => step.text.includes('先确认实现语言')),
    '方案主规划思考不并进成员卡')
})

test('回放里没有身份的方案主思考归回方案头，入口思考不误收', () => {
  // 回放没有 participantKind：方案身份行之后、第一位成员之前的无主思考属于方案主
  const schemeLine = roundBlocks().find(
    (item) => item.kind === 'route' && item.participantKind === 'scheme'
  )!
  const planning = '回放规划：先问语言，再设计玩法。'
  const replayBlocks: AssistantBlock[] = [
    schemeLine,
    block({ kind: 'reasoning', text: planning }),
    ...roundBlocks().filter((item) => item !== schemeLine)
  ]
  const replay = buildMaRoundConversation({ turn: assistantTurn(replayBlocks), plan: threeMemberPlan() })
  assert.ok(replay)
  assert.ok(replay.messages[0].card.steps.some((step) => step.text === planning),
    '无身份回放思考仍归方案头')

  // 经智能网关时，入口自己的思考在方案身份行之前，必须留在入口段，不能并进方案头
  const entryTalk = '入口识别：用户要做五子棋，交给游戏研发团队。'
  const entryTurn = assistantTurn([
    block({
      kind: 'reasoning',
      text: entryTalk,
      participantName: '智能网关',
      participantKind: 'gateway'
    }),
    ...roundBlocks()
  ])
  entryTurn.entryParticipantId = 'gw-ma-3'
  entryTurn.entryParticipantName = '智能网关'
  const entry = buildMaRoundConversation({ turn: entryTurn, plan: threeMemberPlan() })
  assert.ok(entry)
  assert.ok(!entry.messages[0].card.steps.some((step) => step.text === entryTalk),
    '入口思考不并进方案主卡')
})

test('直接对方案开跑时，入口身份就是方案自己，开头的规划思考仍归方案头', () => {
  // 虚拟根 / 方案直跑：没有独立的方案身份行，入口帧名字就是方案名
  const planning = '直接开跑：先问实现语言。'
  const turn = assistantTurn([
    block({ kind: 'reasoning', text: planning }),
    ...roundBlocks()
  ])
  turn.entryParticipantId = 'gw-ma-740'
  turn.entryParticipantName = '游戏研发团队'
  const plan = threeMemberPlan({ planId: 'ma-740-1-root' })
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  assert.equal(conversation.messages[0].card.answer, '先交给询问实现语言')
  assert.ok(conversation.messages[0].card.steps.some((step) => step.text === planning),
    '方案直跑时开头的无主规划思考也归方案头')
})

test('每条消息各自记录直播态：在跑的成员流式、已收口的成员切完成', () => {
  // 第一位刚上场：整轮还在流，只有它自己算流式
  const livePlan = threeMemberPlan({
    state: 'EXECUTING',
    cursor: { stepIndex: 1, currentKey: 'game_ask_language', round: 1, state: 'EXECUTING' }
  })
  const liveTurn = {
    ...assistantTurn(roundBlocks().slice(0, 4)),
    status: 'streaming' as const,
    phase: 'answering'
  }
  const live = buildMaRoundConversation({ turn: liveTurn, plan: livePlan })
  assert.ok(live)
  assert.equal(live.messages.find((message) => message.title === '询问实现语言')?.streaming, true,
    '仍在跑的成员交给参与者卡流式状态（思考四行/正文四行）')
  assert.equal(live.messages[0].streaming, false, '开场交接恒为完成态')

  // 光标推进到第 2 步：询问者已收口，设计者接棒
  const nextPlan = threeMemberPlan({
    state: 'EXECUTING',
    cursor: { stepIndex: 2, currentKey: 'game_play_design', round: 1, state: 'EXECUTING' }
  })
  const nextTurn = {
    ...assistantTurn(roundBlocks().slice(0, 8)),
    status: 'streaming' as const,
    phase: 'answering'
  }
  const next = buildMaRoundConversation({ turn: nextTurn, plan: nextPlan })
  assert.ok(next)
  assert.equal(next.messages.find((message) => message.title === '询问实现语言')?.streaming, false,
    '已收口的成员切完成态：思考折叠、正文保持四行（展开全文才看全文）')
  assert.equal(next.messages.find((message) => message.title === '游戏玩法设计')?.streaming, true,
    '当前这一步仍在流式')
})

test('三位成员各是一条署名消息，设计稿与代码不互相叠', () => {
  const conversation = conversationOf()
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现'], '按计划顺序各上一条消息')
  assert.match(members[1].card.answer, /验收标准/, '设计稿写在自己的正文里')
  assert.match(members[2].card.answer, /<!DOCTYPE html>/, '代码写在实现者自己的正文里')
  assert.ok(!members[1].card.answer.includes('<!DOCTYPE html>'), '设计者消息不得混进实现代码')
  assert.ok(!members[2].card.answer.includes('验收标准'), '实现者消息不得混进设计稿')
  assert.equal(members[2].card.files.length, 1, '文件是实现者这条消息的附件')
  assert.equal(members[2].card.files[0].fileName, 'tic-tac-toe.html')
  assert.equal(members[0].card.files.length, 0, '文件不会挂到询问者消息上')
})

test('同一成员被工具/思考切开的正文拼回原文，不凭空插换行', () => {
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'assistant', text: '由', participantName: '游戏实现' }),
    block({
      kind: 'tool',
      text: 'workspaceReadFile',
      detail: '{"path":"brief.md"}',
      toolName: 'workspaceReadFile',
      toolState: 'done',
      participantName: '游戏实现'
    }),
    block({ kind: 'assistant', text: '谁主办', participantName: '游戏实现' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan: threeMemberPlan() })
  assert.ok(conversation)
  const member = conversation.messages.find((message) => message.title === '游戏实现')
  assert.ok(member)
  // 块之间只是被工具事件切开：正文按原文拼接，不再补 \n\n 把短句拆成多段
  assert.equal(member.card.answer, '由谁主办')
})

test('选项回执绑在询问者那条消息上，不落到实现代码最底部', () => {
  const conversation = conversationOf()
  const ask = conversation.messages.find((message) => message.title === '询问实现语言')
  assert.ok(ask)
  assert.equal(ask.choice?.reply, 'HTML/CSS/JavaScript 单页', '回执跟着询问者')
  assert.equal(ask.choice?.options.length, 0, '已答复后选项清空，不能二次点选')
  assert.equal(ask.card.choice?.reply, 'HTML/CSS/JavaScript 单页', '卡内 ChoiceChips 读同一份回执')
  // 实现者（最后一条）没有回执，回执不会漂到代码下面
  const last = conversation.messages[conversation.messages.length - 1]
  assert.equal(last.title, '游戏实现')
  assert.equal(last.choice, undefined)
  assert.equal(last.card.choice, undefined)
})

test('相邻成员之间有方案主署名的短交接，文案按计划机械生成', () => {
  const conversation = conversationOf()
  assert.equal(conversation.mainName, '游戏研发团队', '方案主名取方案身份，不虚构新角色')
  const handoffs = conversation.messages.filter((message) => message.kind === 'handoff')
  assert.equal(handoffs.length, 3, '开场一条 + 三位成员之间两条')
  assert.equal(handoffs[0].card.answer, '先交给询问实现语言', '开场按第一位成员机械生成')
  assert.equal(handoffs[1].title, '游戏研发团队')
  assert.equal(handoffs[1].card.answer, '询问实现语言已确认（HTML/CSS/JavaScript 单页），交给游戏玩法设计',
    '点选后续跑要带上用户选的那一项')
  assert.equal(handoffs[2].card.answer, '游戏玩法设计已完成，交给游戏实现',
    '没有选项的上一位按已完成生成')
  // 交接只是短句，不是方案主的长篇「我派谁、我再汇总」
  handoffs.forEach((message) => assert.ok(message.card.answer.length < 60))
  // 三条交接都署同一个方案主名，并夹在成员消息之间
  handoffs.forEach((message) => assert.equal(message.title, '游戏研发团队'))
  assert.deepEqual(conversation.messages.map((message) => message.kind),
    ['handoff', 'member', 'handoff', 'member', 'handoff', 'member'])
})

test('名单变长到检查：进度行、成员消息与短交接都自然带上闸门', () => {
  /*
   * 后端把检查角色接进第一版名单后，前端不另造投影：同一条进度行、
   * 同一套署名消息、同一套机械短交接，只需证明四人群能自然接住。
   */
  const plan: TrialPlanView = {
    planId: 'ma-plan-741',
    state: 'DONE',
    version: 1,
    summary: '计划共 4 步 · 已完成',
    members: [
      { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_experience_check', title: '游戏体验检查', role: 'GATE' },
      { key: 'play_review', title: '游戏点评', role: 'WORK' }
    ],
    steps: [
      { seq: 1, title: '询问实现语言', detail: '确认实现语言' },
      { seq: 2, title: '游戏实现', detail: '按所选语言写代码' },
      { seq: 3, title: '游戏体验检查', detail: '角色：检查 · 顺序 3/4' },
      { seq: 4, title: '游戏点评', detail: '点评成品体验' }
    ],
    cursor: { stepIndex: 4, currentKey: 'play_review', round: 1, state: 'DONE' }
  }
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/4 · 询问实现语言（game_ask_language）', participantName: '询问实现语言' }),
    block({ kind: 'assistant', text: '希望用哪种语言实现？', participantName: '询问实现语言' }),
    block({
      kind: 'choice',
      text: '',
      participantName: '询问实现语言',
      choice: {
        question: '希望用哪种语言实现？',
        options: [],
        reply: 'HTML/CSS/JavaScript 单页',
        waiting: false
      }
    }),
    block({ kind: 'route', text: '路由后串行 2/4 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '可玩版本已写入 tic-tac-toe.html', participantName: '游戏实现' }),
    block({
      kind: 'route',
      text: '路由后串行 3/4 · 游戏体验检查（game_experience_check）',
      participantName: '游戏体验检查'
    }),
    block({ kind: 'assistant', text: '验收通过：各项要求均满足', participantName: '游戏体验检查' }),
    block({ kind: 'route', text: '路由后串行 4/4 · 游戏点评（play_review）', participantName: '游戏点评' }),
    block({ kind: 'assistant', text: '体验不错', participantName: '游戏点评' })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  assert.deepEqual(conversation.progress.map((step) => step.title),
    ['询问实现语言', '游戏实现', '游戏体验检查', '游戏点评'], '进度行直接吃计划成员顺序')
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title),
    ['询问实现语言', '游戏实现', '游戏体验检查', '游戏点评'], '检查要有自己的署名消息，不能只在进度行里')
  assert.match(members[2].card.answer, /验收通过/, '验收意见写在检查者自己的正文里')
  const handoffs = conversation.messages.filter((message) => message.kind === 'handoff')
  assert.deepEqual(handoffs.map((message) => message.card.answer), [
    '先交给询问实现语言',
    '询问实现语言已确认（HTML/CSS/JavaScript 单页），交给游戏实现',
    '游戏实现已完成，交给游戏体验检查',
    '游戏体验检查已完成，交给游戏点评'
  ], '方案主短交接按现有机械文案自然带上检查')
})

test('检查打回后同一成员二次上场：交回 / 补课 / 复检各是一条消息，进度行仍是一人一行', () => {
  /*
   * 后端闸门回修只多推两种机械路由行：「未通过检查，交回 X」与「修复完成，交给 Y 复检」。
   * 前端不新增投影：同一份块按访次切成两条署名消息，中间夹方案主短交接；
   * 进度行仍按计划成员顺序，一人一条，原位更新。
   */
  const plan: TrialPlanView = {
    planId: 'ma-plan-742',
    state: 'DONE',
    version: 1,
    summary: '计划共 4 步 · 已完成',
    members: [
      { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_experience_check', title: '游戏体验检查', role: 'GATE' },
      { key: 'play_review', title: '游戏点评', role: 'WORK' }
    ],
    steps: [
      { seq: 1, title: '询问实现语言', detail: '确认实现语言' },
      { seq: 2, title: '游戏实现', detail: '按所选语言写代码' },
      { seq: 3, title: '游戏体验检查', detail: '角色：检查 · 顺序 3/4' },
      { seq: 4, title: '游戏点评', detail: '点评成品体验' }
    ],
    cursor: { stepIndex: 4, currentKey: 'play_review', round: 1, state: 'DONE' }
  }
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/4 · 询问实现语言（game_ask_language）', participantName: '询问实现语言' }),
    block({ kind: 'assistant', text: '希望用哪种语言实现？', participantName: '询问实现语言' }),
    block({
      kind: 'choice',
      text: '',
      participantName: '询问实现语言',
      choice: {
        question: '希望用哪种语言实现？',
        options: [],
        reply: 'HTML/CSS/JavaScript 单页',
        waiting: false
      }
    }),
    block({ kind: 'route', text: '路由后串行 2/4 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '可玩版本已写入 tic-tac-toe.html', participantName: '游戏实现' }),
    block({
      kind: 'route',
      text: '路由后串行 3/4 · 游戏体验检查（game_experience_check）',
      participantName: '游戏体验检查'
    }),
    block({ kind: 'assistant', text: '不通过：缺少平局判定', participantName: '游戏体验检查' }),
    // 检查不通过：方案主把实现者交回；实现者只补缺口，不重写整份
    block({ kind: 'route', text: '未通过检查，交回游戏实现', participantName: '游戏实现' }),
    block({ kind: 'reasoning', text: '只补平局判定，已通过的棋盘与轮流逻辑不动。', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已补上平局判定', participantName: '游戏实现' }),
    // 修复完成：检查再次上场复检，不是直接往下走
    block({ kind: 'route', text: '修复完成，交给游戏体验检查复检', participantName: '游戏体验检查' }),
    block({ kind: 'assistant', text: '复检通过：平局判定已补齐', participantName: '游戏体验检查' }),
    block({ kind: 'route', text: '路由后串行 4/4 · 游戏点评（play_review）', participantName: '游戏点评' }),
    block({ kind: 'assistant', text: '体验不错', participantName: '游戏点评' })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  assert.deepEqual(conversation.progress.map((step) => step.title),
    ['询问实现语言', '游戏实现', '游戏体验检查', '游戏点评'], '回修不新增步骤，仍是一位成员一行')
  assert.deepEqual(conversation.progress.map((step) => step.state), ['done', 'done', 'done', 'done'])

  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title),
    ['询问实现语言', '游戏实现', '游戏体验检查', '游戏实现', '游戏体验检查', '游戏点评'],
    '实现者与检查者各第二次上场，顺序是「实现 → 检查 → 补课 → 复检 → 点评」')
  assert.match(members[2].card.answer, /不通过/, '第一次检查意见留在自己的消息里')
  assert.match(members[3].card.answer, /已补上平局判定/, '补课只写缺口，不重写整份实现')
  assert.match(members[4].card.answer, /复检通过/, '复检意见是第二次上场的新消息')

  const secondImpl = members[3]
  const secondCheck = members[4]
  assert.equal(secondImpl.key, 'ma-member:ma-plan-742:2:v2', '同一 planId 下按访次区分消息')
  assert.equal(secondCheck.key, 'ma-member:ma-plan-742:3:v2')
  assert.notEqual(secondImpl.key, members[1].key, '补课消息不覆盖首次实现消息')
  assert.notEqual(secondCheck.key, members[2].key, '复检消息不覆盖首次检查消息')
  assert.equal(secondImpl.card.key, 'ma-plan:ma-plan-742:2:v2', '卡片 key 同样按访次稳定')
  assert.equal(secondImpl.card.title, '游戏实现')
  assert.ok(secondImpl.card.steps.some((step) => step.type === 'reasoning'), '补课仍按原样式带思考')

  // 交回 / 复检的短交接与现有方案主交接同一套，只是文案不同
  const handoffs = conversation.messages.filter((message) => message.kind === 'handoff')
  assert.deepEqual(conversation.messages.map((message) => message.kind),
    ['handoff', 'member', 'handoff', 'member', 'handoff', 'member',
      'handoff', 'member', 'handoff', 'member', 'handoff', 'member'])
  assert.equal(handoffs[3].card.answer, '未通过检查，交回游戏实现', '交回文案原样复用后端机械句')
  assert.equal(handoffs[3].title, '游戏研发团队')
  assert.equal(handoffs[4].card.answer, '修复完成，交给游戏体验检查复检')
  assert.equal(handoffs[5].card.answer, '游戏体验检查已完成，交给游戏点评', '复检通过后按名单继续')

  // 刷新回放：同一份块两次投影，访次切分、消息 key 与进度完全一致
  const replay = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(replay)
  assert.deepEqual(replay.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key))
  assert.deepEqual(replay.progress, conversation.progress)
})

test('缺结论停等后重新检查通过：旧停等卡保留，新结论另起一张，不堆模型调用失败', () => {
  /*
   * 用户手测的真实形状：检查第一次失败（模型调用失败），停在缺结论询问；
   * 用户点「让检查重新检查」后，检查重读文件并写出「通过：…」。
   * 后端现在会给重检补一条「重新检查 · 游戏体验检查」机械路由行；前端必须按新访次
   * 另起一张结论卡，旧卡的失败说明与「您的选择」保留为已结束的询问记录。
   */
  const plan: TrialPlanView = {
    planId: 'ma-plan-785',
    state: 'DONE',
    version: 1,
    summary: '计划共 4 步 · 已完成',
    members: [
      { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_experience_check', title: '游戏体验检查', role: 'GATE' },
      { key: 'play_review', title: '游戏点评', role: 'WORK' }
    ],
    steps: [
      { seq: 1, title: '询问实现语言', detail: '确认实现语言' },
      { seq: 2, title: '游戏实现', detail: '按所选语言写代码' },
      { seq: 3, title: '游戏体验检查', detail: '角色：检查 · 顺序 3/4' },
      { seq: 4, title: '游戏点评', detail: '角色：点评 · 顺序 4/4' }
    ],
    cursor: { stepIndex: 4, currentKey: 'play_review', round: 1, state: 'DONE' }
  }
  const conclusion = '通过：落子声音已接入，交互正常。'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由后串行 1/4 · 询问实现语言（game_ask_language）', participantName: '询问实现语言' }),
    block({ kind: 'assistant', text: '希望用哪种语言实现？', participantName: '询问实现语言' }),
    block({
      kind: 'choice',
      text: '',
      participantName: '询问实现语言',
      choice: { question: '希望用哪种语言实现？', options: [], reply: 'HTML/CSS/JavaScript 单页', waiting: false }
    }),
    block({ kind: 'route', text: '路由后串行 2/4 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已写出可运行的井字棋页面。', participantName: '游戏实现' }),
    block({ kind: 'route', text: '路由后串行 3/4 · 游戏体验检查（game_experience_check）', participantName: '游戏体验检查' }),
    // 第一次检查真的失败了：这张卡保留失败说明与停等询问
    block({ kind: 'error', text: '子 Agent 失败：模型调用失败', participantName: '游戏体验检查' }),
    block({
      kind: 'choice',
      text: '',
      participantName: '游戏体验检查',
      choice: {
        question: '检查没有给出可执行的验收结论，是否让它重新检查？',
        options: [
          { id: 'retry', label: '让检查重新检查' },
          { id: 'hold', label: '先停在这里' }
        ],
        reply: '让检查重新检查',
        waiting: false
      }
    }),
    // 重新检查：同一位检查开始新访次
    block({
      kind: 'route',
      text: '重新检查 · 游戏体验检查',
      participantName: '游戏体验检查',
      participantId: 'p-check'
    }),
    block({ kind: 'reasoning', text: '重新读取 gomoku.html，逐段核对落子音效。', participantName: '游戏体验检查' }),
    block({ kind: 'assistant', text: conclusion, conclusion, participantName: '游戏体验检查' }),
    block({ kind: 'route', text: '路由后串行 4/4 · 游戏点评（play_review）', participantName: '游戏点评' }),
    block({ kind: 'assistant', text: '体验不错。', participantName: '游戏点评' })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title),
    ['询问实现语言', '游戏实现', '游戏体验检查', '游戏体验检查', '游戏点评'],
    '检查按新访次另起一条，不覆盖旧停等卡')

  const checks = members.filter((message) => message.title === '游戏体验检查')
  assert.equal(checks.length, 2)
  const [paused, settledCheck] = checks
  assert.notEqual(paused.key, settledCheck.key, '新旧两张检查卡 key 不同')
  assert.ok(paused.card.errors.some((text) => text.includes('模型调用失败')),
    '旧卡保留第一次真实失败说明')
  assert.equal(paused.card.choice?.reply, '让检查重新检查', '旧卡保留用户选择')
  assert.equal(paused.card.conclusion, undefined, '旧卡不沾新结论')

  assert.deepEqual(settledCheck.card.errors, [], '新结论卡不堆旧失败说明')
  assert.equal(settledCheck.card.choice, undefined, '新结论卡不再展示旧停等问句')
  assert.equal(settledCheck.card.conclusion, conclusion)
  assert.equal(settledCheck.card.answer, conclusion)

  // 默认只露独立结论行；完整正文在「展开全文」里
  const collapsed = memberAnswerView({
    answer: settledCheck.card.answer,
    conclusion: settledCheck.card.conclusion,
    pending: false,
    expanded: false
  })
  assert.equal(collapsed.text, conclusion, '默认区只显示结论行')
  const expanded = memberAnswerView({
    answer: settledCheck.card.answer,
    conclusion: settledCheck.card.conclusion,
    pending: false,
    expanded: true
  })
  assert.equal(expanded.sentence, conclusion)
  assert.equal(expanded.text, conclusion)

  // 新结论之后按名单继续到点评
  assert.equal(members[4].title, '游戏点评')
  assert.match(members[4].card.answer, /体验不错/)

  // 刷新 / 回放：同一份块两次投影，访次与 key 完全一致
  const replay = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(replay)
  assert.deepEqual(replay.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key))
})

test('消息四块与单 Agent 同源：思考进 steps、工具气泡在卡上、正文与附件分开', () => {
  const conversation = conversationOf()
  const design = conversation.messages.find((message) => message.title === '游戏玩法设计')
  assert.ok(design)
  assert.ok(design.card.steps.some((step) => step.type === 'reasoning'), '思考过程挂在卡上')
  const impl = conversation.messages.find((message) => message.title === '游戏实现')
  assert.ok(impl)
  assert.ok(impl.card.steps.some((step) => step.type === 'tool_call' || step.type === 'tool_result'),
    '工具调用是卡上的胶囊，不塞进正文')
  assert.equal(impl.card.files.length, 1, '附件产物在该条消息最后')
  assert.equal(impl.card.kind, 'actor')
  assert.equal(impl.card.isFinal, false,
    '成员正文按单 Agent 非综答口径：约四行 + 展开全文，不标终局')
})

test('成员正文含表也不标终局：仍按四行折叠，展开全文才看全表', () => {
  const plan = threeMemberPlan()
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/3 · 询问实现语言（game_ask_language）', participantName: '询问实现语言' }),
    block({ kind: 'assistant', text: '希望用哪种语言实现？', participantName: '询问实现语言' }),
    // 玩法设计这类长正文常带验收表：不能因为含表就绕开四行、整段铺开
    block({
      kind: 'assistant',
      text: [
        '##一、游戏定义**名称**：井字棋',
        '',
        '|编号 |验收项 |通过条件 |',
        '|---|---|---|',
        '| A1 |先手 |新局首个落子必须是 X |'
      ].join('\n'),
      participantName: '游戏玩法设计'
    })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const design = conversation.messages.find((message) => message.title === '游戏玩法设计')
  assert.ok(design)
  assert.equal(design.card.isFinal, false, '含表成员也不标终局')
  assert.equal(answerClampOf(design.card.answer), 'table', '正文确实含表')
  assert.equal(tableFoldedByDefault(design.card, false), true, '含表也先收四行，靠展开全文看全表')
})

test('刷新回放稳定：同一份块两次投影的 key / 顺序 / 回执位置一致', () => {
  const first = conversationOf()
  const second = conversationOf()
  assert.deepEqual(second.messages.map((message) => message.key), first.messages.map((message) => message.key))
  assert.deepEqual(second.progress, first.progress)
  assert.equal(second.messages.find((message) => message.title === '询问实现语言')?.choice?.reply,
    'HTML/CSS/JavaScript 单页')
})

test('单 Agent P&E 没有成员名单：不产出方案对话投影，仍走原来的计划卡', () => {
  const plan: TrialPlanView = {
    planId: 'pe-1',
    state: 'DONE',
    steps: [{ seq: 1, title: '查询订单', detail: '' }]
  }
  const result = buildMaRoundConversation({ turn: assistantTurn(roundBlocks()), plan })
  assert.equal(result, undefined, '只有步骤、没有成员名单的计划不归本投影管')

  /*
   * 计划还没到、但方案身份帧已到：这一段还没有第一位成员，也就没有开场交接句。
   * 不能先画一张只有头像和「方案」标签的空方案主卡；进度与成员等计划帧再原位补。
   */
  const early = buildMaRoundConversation({ turn: assistantTurn(roundBlocks()) })
  assert.ok(early, '方案身份帧一到仍建立方案段，等计划补齐内容')
  assert.equal(early.progress.length, 0)
  assert.equal(early.messages.length, 0, '没有交接文案就不出空白方案主卡')
  assert.match(early.planId, /^ma-live:/, '计划未到时用轮 key 兜底，计划帧到达不重建')

  // 既没有计划、也没有任何方案身份：单 Agent / 工作流，交回原有渲染
  assert.equal(buildMaRoundConversation({ turn: assistantTurn([block({ kind: 'assistant', text: '好的' })]) }),
    undefined, '两样都没有就不管')
})

test('停等回执之后还没有计划帧：不出空白方案主卡，短交接句投影保持不变', () => {
  /*
   * 手测现场：询问成员给出「您的选择」之后，续作轮先带方案身份到达、计划帧还没跟上。
   * 旧实现会给这种轮次补一条 answer 为空的方案主交接，渲染出来正是「只有头像 +
   * 「方案」标签、正文空白」的卡。现在必须整条不出；计划一到再由短交接句带出方案头。
   */
  const resumed = {
    ...assistantTurn([
      block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
      block({ kind: 'reasoning', text: '用户已选 HTML/CSS/JavaScript 单页，继续分工。', participantName: '游戏研发团队' })
    ]),
    key: 'a-741',
    continuation: true,
    entryParticipantId: 'gw-ma-740',
    entryParticipantName: '智能网关'
  }
  const conversation = buildMaRoundConversation({ turn: resumed })
  assert.ok(conversation, '有方案身份仍进方案段，等计划到达')
  assert.equal(conversation.messages.length, 0, '没有交接文案就不出空白方案主卡')

  // 计划到达后开场仍只写既有短句，不被这次修复改写
  const withPlan = buildMaRoundConversation({ turn: assistantTurn(roundBlocks()), plan: threeMemberPlan() })
  const opening = withPlan?.messages[0]
  assert.equal(opening?.kind, 'handoff')
  assert.equal(opening?.card.answer, '先交给询问实现语言', '有交接文案时短交接句照旧')
})

test('主及时纠错：判定思考挂在方案主短交接下，不建访次、不改进度行', () => {
  /*
   * 后端把方案主的「短句 + 判定思考」用一个独立参与者类型（scheme-main）推出。
   * 前端不新增投影：短句仍是方案主交接，思考只挂在这条短句下面；
   * 既不能把「交回 X」误认成闸门打回而另起访次，也不能让机械交接与主交接同处出现两条。
   */
  const plan = threeMemberPlan()
  const mainRoute = (text: string, id: string) => block({
    kind: 'route', text, participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: id
  })
  const mainThink = (text: string, id: string) => block({
    kind: 'reasoning', text, participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: id
  })
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/3 · 询问实现语言（game_ask_language）', participantName: '询问实现语言' }),
    block({ kind: 'assistant', text: '希望用哪种语言实现？', participantName: '询问实现语言' }),
    block({
      kind: 'choice',
      text: '',
      participantName: '询问实现语言',
      choice: { question: '希望用哪种语言实现？', options: [], reply: 'HTML/CSS/JavaScript 单页', waiting: false }
    }),
    block({ kind: 'route', text: '路由后串行 2/3 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '## 验收标准\n\n- 3×3 棋盘', participantName: '游戏玩法设计' }),
    // 设计者交卷后主判断没有偏离：一句短交接交给下一位，思考挂在短句下面
    mainRoute('无严重偏离，交给游戏实现', 'p-0-root-main-game_play_design-1'),
    mainThink('设计稿针对井字棋，验收项齐全。', 'p-0-root-main-game_play_design-1'),
    block({ kind: 'route', text: '路由后串行 3/3 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '做了一套俄罗斯方块', participantName: '游戏实现' }),
    // 实现交卷后主判断严重偏离：交回刚刚交卷的同一位成员，不换人
    mainRoute('存在严重偏离，交回游戏实现', 'p-0-root-main-game_implement-1'),
    mainThink('交付物是另一款游戏，与井字棋无关。', 'p-0-root-main-game_implement-1'),
    block({ kind: 'route', text: '存在严重偏离，交回游戏实现', participantName: '游戏实现' }),
    block({ kind: 'reasoning', text: '只补井字棋本体，保留已经写好的页面骨架。', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已改成井字棋：3×3 棋盘、轮流落子、胜负与平局', participantName: '游戏实现' })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  assert.deepEqual(conversation.progress.map((step) => step.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现'], '主纠错不新增步骤，仍是一位成员一行')
  assert.deepEqual(conversation.progress.map((step) => step.state), ['done', 'done', 'done'])

  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title),
    ['询问实现语言', '游戏玩法设计', '游戏实现', '游戏实现'],
    '交回的是刚交卷的同一成员，按访次另起一条消息')
  assert.equal(members[2].key, 'ma-member:ma-plan-740:3', '首次实现仍是原访次')
  assert.equal(members[3].key, 'ma-member:ma-plan-740:3:v2', '交回按访次区分，不覆盖首次实现')

  const handoffs = conversation.messages.filter((message) => message.kind === 'handoff')
  assert.deepEqual(handoffs.map((message) => message.card.answer), [
    '先交给询问实现语言',
    '询问实现语言已确认（HTML/CSS/JavaScript 单页），交给游戏玩法设计',
    '无严重偏离，交给游戏实现',
    '存在严重偏离，交回游戏实现'
  ], '主交接直接用后端短句；同一处不再补机械交接')
  const aligned = handoffs[2]
  assert.equal(aligned.title, '游戏研发团队', '短交接仍署方案主名')
  assert.ok(aligned.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('验收项齐全')), '判定思考挂在这条短句下面')
  assert.ok(aligned.card.answer.length < 30, '正文仍是短句，不是审稿长文')
  const deviated = handoffs[3]
  assert.ok(deviated.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('另一款游戏')), '交回那次判断的思考同样挂在短句下')
  assert.ok(!handoffs.some((message) => message.card.answer.includes('游戏实现已完成')),
    '主交接已署过话的地方不再出现第二条机械交接')

  // 刷新回放：同一份块两次投影，短交接与思考都在原位，顺序与 key 一致
  const replay = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(replay)
  assert.deepEqual(replay.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key))
  assert.deepEqual(replay.progress, conversation.progress)
})

test('综述的思考与正文同源：有 modelThinking 就挂折叠，没有就不留空折叠', () => {
  /*
   * 收口 JSON 是同一张卡：平台汇总先出，综述随后更新同一份 JSON。
   * 思考必须与综述同生同灭；旧回放把两个 JSON 首尾相接时，也要能从后一个对象补回思考。
   */
  const plan = threeMemberPlan()
  const platform = JSON.stringify({
    roundClosing: true,
    planId: plan.planId,
    text: '游戏玩法设计：已输出方案\n游戏实现：已完成页面',
    lanes: [],
    artifacts: []
  })
  const withThinking = JSON.stringify({
    roundClosing: true,
    planId: plan.planId,
    text: '游戏玩法设计：已输出方案\n游戏实现：已完成页面',
    lanes: [],
    artifacts: [],
    modelSummary: '本轮已完成井字棋页面，检查通过。',
    modelThinking: '先核对成员结论，再写综述。'
  })

  const single = buildMaRoundConversation({
    turn: assistantTurn(roundBlocks().concat([block({
      kind: 'assistant',
      text: withThinking,
      participantId: `ma-close-${plan.planId}`,
      participantName: '游戏研发团队'
    })])),
    plan
  })
  const closing = single?.messages.find((message) => message.card.kind === 'conclusion')
  assert.ok(closing)
  assert.equal(closing.modelSummary, '本轮已完成井字棋页面，检查通过。')
  assert.ok(closing.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('先核对成员结论')), '综述思考要进同一张收口卡的折叠')

  // 直播快照可能把平台 JSON 与综述 JSON 粘成一块：后一个对象的思考要补回来
  const merged = buildMaRoundConversation({
    turn: assistantTurn(roundBlocks().concat([block({
      kind: 'assistant',
      text: platform + withThinking,
      participantId: `ma-close-${plan.planId}`,
      participantName: '游戏研发团队'
    })])),
    plan
  })
  const mergedClosing = merged?.messages.find((message) => message.card.kind === 'conclusion')
  assert.ok(mergedClosing)
  assert.equal(mergedClosing.modelSummary, '本轮已完成井字棋页面，检查通过。')
  assert.ok(mergedClosing.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('先核对成员结论')), '粘成一块的旧快照也不能丢综述思考')

  // 模型这次没有返回思考：只留正文，不造 step、不画空折叠
  const withoutThinking = buildMaRoundConversation({
    turn: assistantTurn(roundBlocks().concat([block({
      kind: 'assistant',
      text: JSON.stringify({
        roundClosing: true,
        planId: plan.planId,
        text: '',
        lanes: [],
        artifacts: [],
        modelSummary: '本轮已完成。'
      }),
      participantId: `ma-close-${plan.planId}`,
      participantName: '游戏研发团队'
    })])),
    plan
  })
  const plain = withoutThinking?.messages.find((message) => message.card.kind === 'conclusion')
  assert.equal(plain?.card.steps.length, 0)
})

test('主及时纠错：严重偏离的判定依据直接显示在短句下面，思考仍进折叠', () => {
  /*
   * 后端把「存在严重偏离，交回 X」与判定原因放在同一段 route 正文里（空行分隔）。
   * 短句仍用于落点与机械交接判定；原因只作为短句下面的一段文字展示，
   * 判定思考仍由同一身份的 reasoning 块挂进「思考与工具执行过程」。
   */
  const plan = threeMemberPlan()
  const id = 'p-0-root-main-game_play_design-1'
  const reason = '交付物写成了俄罗斯方块，与用户要的井字棋不是同一件事。'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 2/3 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '## 验收标准\n\n- 3×3 棋盘', participantName: '游戏玩法设计' }),
    // 严重偏离：短句 + 空行 + 判定依据同一条 route；思考随后到达
    block({
      kind: 'route',
      text: `存在严重偏离，交回游戏玩法设计\n\n${reason}`,
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: id
    }),
    block({
      kind: 'reasoning',
      text: '交付物主题完全跑偏，需要按原任务重写。',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: id
    })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const handoff = conversation.messages.find((message) => message.kind === 'handoff'
    && (message.card.answer || '').startsWith('存在严重偏离'))
  assert.ok(handoff)
  assert.equal(handoff.card.answer, `存在严重偏离，交回游戏玩法设计\n\n${reason}`,
    '依据直接显示在短句下面，短句本身不被改写')
  assert.ok(handoff.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('主题完全跑偏')), '判定思考仍挂在同一张卡的折叠里')

  // 没有依据时只留短句，不补空段落
  const withoutReason = buildMaRoundConversation({
    turn: assistantTurn(blocks.slice(0, 3).concat([block({
      kind: 'route',
      text: '存在严重偏离，交回游戏玩法设计',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: id
    })])),
    plan
  })
  const plain = withoutReason?.messages.find((message) => message.kind === 'handoff'
    && (message.card.answer || '').startsWith('存在严重偏离'))
  assert.equal(plain?.card.answer, '存在严重偏离，交回游戏玩法设计')
})

test('主及时纠错：交回短句后同一位成员再次上场，没有成员自己的上场行也另起一张卡', () => {
  /*
   * 手测现象：方案主说「存在严重偏离，交回 X」之后，X 的思考与正文仍并回上一张卡，
   * 一张卡里拼了两次正文，短句下面没有第二次上场。
   *
   * 直播里同一 id 不会再发 begin（出站层按 id 去重），重新上场那条同文路由帧还可能被当成
   * 重复帧吞掉；访次只能按「短句之后确实又收到这位自己的内容」来切，不能等成员上场行。
   */
  const plan = threeMemberPlan()
  const live = liveTurn()
  appendParticipantBegin(live, {
    id: 'p-design', name: '游戏玩法设计', kind: 'agent', routeKey: 'game_play_design', depth: 1, begin: true
  })
  appendRoute(live, '本轮计划 1/3 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计')
  appendText(live, 'assistant', '第一版：写了别的模块', 'p-design', '游戏玩法设计')
  // 方案主判定严重偏离：交回刚交卷的同一位，短句与判定思考都署 scheme-main
  appendRoute(live, '存在严重偏离，交回游戏玩法设计', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'reasoning', '第一版与分工重复，需要交回重做。', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  // 交回之后这位成员只带归属：没有新的 begin，也没有成员自己的同文上场行
  appendText(live, 'reasoning', '只补玩法规则，不重写实现。', 'p-design', '游戏玩法设计')
  appendText(live, 'assistant', '第二版：只补玩法规则', 'p-design', '游戏玩法设计')

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member')
  const designs = members.filter((message) => message.title === '游戏玩法设计')
  assert.deepEqual(designs.map((message) => message.title), ['游戏玩法设计', '游戏玩法设计'],
    '交回后再次上场另起一条消息，不并回上一版')
  assert.equal(designs[0].key, 'ma-member:ma-plan-740:2', '交回前那一版保留原访次')
  assert.equal(designs[1].key, 'ma-member:ma-plan-740:2:v2', '再次上场按访次区分')
  assert.match(designs[0].card.answer, /第一版/, '上一张卡只保留交回之前的那一次')
  assert.ok(!designs[0].card.answer.includes('第二版'), '交回后的正文不能并回上一张卡')
  assert.match(designs[1].card.answer, /第二版/, '交回后的正文进新卡')
  assert.ok(designs[1].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('只补玩法规则')), '交回后的思考也进新卡')

  const noteAt = conversation.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === '存在严重偏离，交回游戏玩法设计')
  const firstAt = conversation.messages.findIndex((message) => message.key === designs[0].key)
  const secondAt = conversation.messages.findIndex((message) => message.key === designs[1].key)
  assert.ok(firstAt >= 0 && noteAt >= 0 && secondAt >= 0)
  assert.ok(firstAt < noteAt && noteAt < secondAt, '顺序是「上一版 → 交回短句 → 新卡」')
  assert.equal(conversation.messages.filter((message) => message.kind === 'handoff'
    && message.card.answer === '存在严重偏离，交回游戏玩法设计').length, 1, '同一句判定只出一条')
  assert.equal(conversation.messages[noteAt].title, '游戏研发团队', '短句仍署方案主，不挪进成员卡')

  // 刷新 / 回放读同一份块：同一批消息 key 与顺序
  const again = buildMaRoundConversation({ turn: live, plan })
  assert.ok(again)
  assert.deepEqual(again.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key))
})

test('主及时纠错：连续两次交回各切一版，短句仍夹在对应两版之间', () => {
  /*
   * 第二次交回时，短句的锚点是刚交卷的第二版。不能按「短句晚到、被锚到返工访次」
   * 退回更早一版，否则短句与新卡会一起挪到第一版后面，读成「还没交回就先返工」。
   */
  const plan = threeMemberPlan()
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/3 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: '游戏玩法设计' }),
    block({
      kind: 'route', text: '存在严重偏离，交回游戏玩法设计',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    block({
      kind: 'reasoning', text: '第一版与分工重复。',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    // 交回后这位成员的内容只带自己的归属 id，没有新的 begin / 上场行
    block({ kind: 'reasoning', text: '只补玩法规则。', participantName: '游戏玩法设计', participantId: 'p-design' }),
    block({ kind: 'assistant', text: '第二版：只补玩法规则', participantName: '游戏玩法设计', participantId: 'p-design' }),
    block({
      kind: 'route', text: '仍有严重偏离，请游戏玩法设计再补一轮',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-2'
    }),
    block({
      kind: 'reasoning', text: '第二版仍缺验收标准。',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-2'
    }),
    block({ kind: 'reasoning', text: '补上验收标准。', participantName: '游戏玩法设计', participantId: 'p-design' }),
    block({ kind: 'assistant', text: '第三版：补上验收标准', participantName: '游戏玩法设计', participantId: 'p-design' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  assert.deepEqual(members.map((message) => message.key),
    ['ma-member:ma-plan-740:2', 'ma-member:ma-plan-740:2:v2', 'ma-member:ma-plan-740:2:v3'],
    '两次交回各切一版，不并回上一版')
  const firstAt = conversation.messages.findIndex((message) => message.key === members[0].key)
  const note1At = conversation.messages.findIndex((message) => message.card.answer === '存在严重偏离，交回游戏玩法设计')
  const secondAt = conversation.messages.findIndex((message) => message.key === members[1].key)
  const note2At = conversation.messages.findIndex((message) => message.card.answer === '仍有严重偏离，请游戏玩法设计再补一轮')
  const thirdAt = conversation.messages.findIndex((message) => message.key === members[2].key)
  assert.ok(firstAt < note1At && note1At < secondAt, '第一句夹在第一版与第二版之间')
  assert.ok(secondAt < note2At && note2At < thirdAt, '第二句夹在第二版与第三版之间')
  assert.match(members[1].card.answer, /第二版/)
  assert.ok(!members[1].card.answer.includes('第三版'), '第二版卡上不留第三版正文')
  assert.match(members[2].card.answer, /第三版/)
})

test('主及时纠错：「无严重偏离，交给 X」不会把同一位成员再切一版', () => {
  /*
   * 「无严重偏离，交给 X」是把话交给下一位（含正在上场的那位），不是同一位再次上场；
   * 登记新访次只认「交回 / 再补一轮」这一侧，对齐短句后面 X 的内容仍进他当前那一版。
   */
  const plan = threeMemberPlan()
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/3 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '玩法方案：3×3 棋盘', participantName: '游戏玩法设计' }),
    block({
      kind: 'route', text: '无严重偏离，交给游戏玩法设计',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    block({ kind: 'reasoning', text: '方案各项齐全。', participantName: '游戏玩法设计', participantId: 'p-design' }),
    block({ kind: 'assistant', text: '补充一句验收说明', participantName: '游戏玩法设计', participantId: 'p-design' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  assert.deepEqual(members.map((message) => message.key), ['ma-member:ma-plan-740:2'],
    '对齐交接不登记新访次，这位成员仍是一条消息')
  assert.ok(members[0].card.answer.includes('补充一句验收说明'), '短句后的内容仍进当前这一版')
})

test('主及时纠错：交回后另一条线先出块，短句不再重复成第二条交接', () => {
  /*
   * 多路里被交回的那位重新上场前，另一条线的成员可能先出块；
   * 短句已经署过话，这一版不能再补一条同文机械交接，否则同一句判定出现两次。
   */
  const plan = threeMemberPlan()
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/3 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '第一版：写了别的模块', participantName: '游戏玩法设计' }),
    block({
      kind: 'route', text: '存在严重偏离，交回游戏玩法设计',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    block({
      kind: 'reasoning', text: '第一版与分工重复。',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    // 另一条线的成员先出块：渲染到被交回这位时，上一条消息不是他交回前那一版
    block({ kind: 'route', text: '本轮计划 2/3 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '实现骨架先起。', participantName: '游戏实现' }),
    block({ kind: 'reasoning', text: '只补玩法规则。', participantName: '游戏玩法设计', participantId: 'p-design' }),
    block({ kind: 'assistant', text: '第二版：只补玩法规则', participantName: '游戏玩法设计', participantId: 'p-design' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const designHandoffs = conversation.messages.filter((message) => message.kind === 'handoff'
    && message.card.answer === '存在严重偏离，交回游戏玩法设计')
  assert.equal(designHandoffs.length, 1, '同一句判定只出一条，不因多路交错再补一条')
  const designMembers = conversation.messages.filter((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  assert.deepEqual(designMembers.map((message) => message.key),
    ['ma-member:ma-plan-740:2', 'ma-member:ma-plan-740:2:v2'], '交回后仍另起一版')
  assert.match(designMembers[0].card.answer, /第一版/)
  assert.ok(!designMembers[0].card.answer.includes('第二版'))
  assert.match(designMembers[1].card.answer, /第二版/)
})

test('依赖派工 + 主及时纠错：短句紧跟交卷成员、思考挂在句下，且不再补机械交接', () => {
  /*
   * 依赖派工下成员块按 dependsOn 展开，主纠错短句由 scheme-main 单独推出。
   * 短句必须夹在「交卷成员」与「被他带上场的成员」之间；
   * 短句出现后上一条消息变成 handoff，不能再当成交卷成员而补一条机械交接。
   */
  const plan = threeMemberPlan({
    dependencyDispatch: true,
    members: [
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK', dependsOn: [] },
      { key: 'game_implement', title: '游戏实现', role: 'WORK', dependsOn: ['game_play_design'] }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: '游戏实现', detail: '按所选语言写代码' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_implement', round: 1, state: 'DONE' }
  })
  const mainRoute = (text: string, id: string) => block({
    kind: 'route', text, participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: id
  })
  const mainThink = (text: string, id: string) => block({
    kind: 'reasoning', text, participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: id
  })
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '## 验收标准\n\n- 3×3 棋盘', participantName: '游戏玩法设计' }),
    block({
      kind: 'file',
      text: 'design.md',
      participantName: '游戏玩法设计',
      file: { fileName: 'design.md', size: 1200, downloadUrl: '/f/2' }
    }),
    mainRoute('无严重偏离，交给游戏实现', 'p-0-root-main-game_play_design-1'),
    mainThink('设计稿针对井字棋，验收项齐全。', 'p-0-root-main-game_play_design-1'),
    block({ kind: 'route', text: '游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已实现井字棋', participantName: '游戏实现' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const designAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  const noteAt = conversation.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === '无严重偏离，交给游戏实现')
  const implementAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏实现')
  assert.ok(designAt >= 0 && noteAt >= 0 && implementAt >= 0)
  assert.ok(designAt < noteAt, '短句在交卷成员之后')
  assert.ok(noteAt < implementAt, '短句在被他带上场的成员之前')
  const note = conversation.messages[noteAt]
  assert.equal(note.title, '游戏研发团队', '短句仍署方案主')
  assert.ok(note.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('验收项齐全')), '判定思考挂在这条短句下面')
  assert.ok(!conversation.messages.some((message) => message.kind === 'handoff'
    && (message.card.answer || '').includes('游戏玩法设计已完成')),
  '主纠错已署过交接的地方不再补机械短句')
  // 刷新 / 回放：同一份块再投影一次，短句与思考仍在原位，key 与顺序不变
  const replay = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(replay)
  assert.deepEqual(replay.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key))
  assert.deepEqual(replay.progress, conversation.progress)
})

test('直播派工行沿用方案主身份时：短句后不再多出「本轮计划 N/M」第二条方案主消息', () => {
  /*
   * 手测现象：开关打开后交卷与下一位之间连着两句方案主——先「无严重偏离，交给游戏实现」，
   * 紧接一句「本轮计划 2/2 · 游戏实现（game_implement）」。
   * 根因：直播里方案主身份还没结束，下一位的派工 route 帧带着 scheme-main 到达，
   * appendRoute 把它当成方案主的第二条路由，投影又把它当成交接短句。
   * 现在派工行不再被方案主认领，投影按正文认出上场的成员，只留判定短句。
   */
  const plan = threeMemberPlan({
    dependencyDispatch: true,
    members: [
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK', dependsOn: [] },
      { key: 'game_implement', title: '游戏实现', role: 'WORK', dependsOn: ['game_play_design'] }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: '游戏实现', detail: '按所选语言写代码' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_implement', round: 1, state: 'DONE' }
  })
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  // 第一位成员上场时，方案主身份还停留在上一条（直播帧序真实形态）
  appendRoute(live, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'assistant', '## 验收标准\n\n- 3×3 棋盘', 'p-design', '游戏玩法设计')
  // 交卷后主判定：短句 + 思考，身份仍是方案主
  appendRoute(live, '无严重偏离，交给游戏实现', 'p-main-2', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'reasoning', '设计稿针对井字棋，验收项齐全。', 'p-main-2', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  // 下一位的派工行也被误贴了方案主身份
  appendRoute(live, '本轮计划 2/2 · 游戏实现（game_implement）', 'p-main-2', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'assistant', '已实现井字棋', 'p-impl', '游戏实现')

  const dispatch = live.blocks.find(
    (item) => item.kind === 'route' && (item.text || '').includes('本轮计划 2/2'))
  assert.equal(dispatch?.participantKind, undefined, '派工行不能带方案主身份，否则会多出一条方案主消息')

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const answers = conversation.messages.map((message) => `${message.kind}:${message.card.answer || ''}`)
  assert.ok(!answers.some((text) => text.includes('本轮计划 2/2')),
    '中栏不得再投影「本轮计划 N/M」：' + answers.join(' | '))
  assert.ok(!JSON.stringify(conversation).includes('本轮计划 2/2'),
    '投影任何字段（标题 / 步骤 / 正文）都不能漏出派工进度句')
  const handoffs = conversation.messages.filter((message) => message.kind === 'handoff')
  assert.deepEqual(handoffs.filter((message) => message.card.answer === '无严重偏离，交给游戏实现').length, 1,
    '判定短句只出现一条，不能和进度句连成两条方案主消息')
  const designAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  const noteAt = conversation.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === '无严重偏离，交给游戏实现')
  const implementAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏实现')
  assert.ok(designAt >= 0 && noteAt >= 0 && implementAt >= 0)
  assert.ok(designAt < noteAt && noteAt < implementAt, '短句仍夹在交卷成员与下一位之间')
  assert.ok(conversation.messages[noteAt].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('验收项齐全')), '判定思考仍挂在这条短句下面')
})

test('主及时纠错没有判定思考时只留短句，不出折叠也不塞平台说明句', () => {
  /*
   * 判定真跑过但模型没返回思考（或走了失败降级按无偏离继续）：
   * 短句下面不能出现思考折叠，也不能拿「模型本次未返回判定思考…」这类平台句占位。
   * 用户停下的机械收口同样由 scheme-main 推出，一样不带过程块。
   */
  const plan = threeMemberPlan()
  const mainRoute = (text: string, id: string) => block({
    kind: 'route', text, participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: id
  })
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '## 验收标准\n\n- 3×3 棋盘', participantName: '游戏玩法设计' }),
    mainRoute('无严重偏离，交给游戏实现', 'p-0-root-main-game_play_design-1'),
    block({ kind: 'route', text: '游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已实现井字棋', participantName: '游戏实现' }),
    mainRoute('已按要求停下本轮', 'p-0-root-main-stop-1')
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const judged = conversation.messages.find((message) => message.card.answer === '无严重偏离，交给游戏实现')
  assert.ok(judged)
  assert.deepEqual(judged.card.steps, [], '没有模型思考就不要出思考折叠')
  const raw = JSON.stringify(conversation)
  assert.ok(!raw.includes('模型本次未返回判定思考'), '平台占位句不能出现在短句下面')
  const closure = conversation.messages.find((message) => message.card.answer === '已按要求停下本轮')
  assert.ok(closure)
  assert.ok(!closure.card.steps.some((step) => step.type === 'reasoning'),
    '机械收口不是判定，不要补判定说明')
})

/**
 * 依赖派工的两步计划：游戏玩法设计 → 游戏实现。
 *
 * @param implementTitle 游戏实现的展示名（用于角色名与名单名对不上的用例）
 * @return 计划视图
 */
function designThenImplementPlan(implementTitle = '游戏实现'): TrialPlanView {
  return threeMemberPlan({
    dependencyDispatch: true,
    members: [
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' },
      { key: 'game_implement', title: implementTitle, role: 'WORK', dependsOn: ['game_play_design'] }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: implementTitle, detail: '按所选语言写代码' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_implement', round: 1, state: 'DONE' }
  })
}

/**
 * 续跑重放出来的两步计划：成员保留，但 {@code dependsOn} 已丢（停等恢复那一版计划帧的形态）。
 *
 * @return 计划视图
 */
function resumedTwoMemberPlan(): TrialPlanView {
  const plan = designThenImplementPlan()
  return {
    ...plan,
    members: (plan.members || []).map((member) => ({
      key: member.key,
      title: member.title,
      role: member.role
    }))
  }
}

test('主及时纠错：计划帧丢了 dependsOn 时，晚到的「交给 X」仍排在 X 之前', () => {
  /*
   * 手测现象：续跑的那一轮，中栏先看到下一位交卷，再看到「无严重偏离，交给下一位」。
   * 根因：短句块晚到（落在接收方访次之后），锚点回收只按 dependsOn 找接收方前置；
   * 续跑重放的计划帧不带 dependsOn，于是放弃纠正，短句留在接收方自己后面。
   * 锁：没有依赖也要退回接收方前一位，短句不得出现在 X 正文之后，机械交接也不补。
   */
  const plan = resumedTwoMemberPlan()
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '## 验收标准\n\n- 15×15 棋盘', 'p-design', '游戏玩法设计')
  // 下一位的派工行先到：短句晚一拍才发（直播 / 回放重排都可能这样）
  appendRoute(live, '本轮计划 2/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '已实现五子棋单页', 'p-impl', '游戏实现')
  appendRoute(live, '无严重偏离，交给游戏实现', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'reasoning', '规则稿验收项齐全，可以交实现。', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const designAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  const noteAt = conversation.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === '无严重偏离，交给游戏实现')
  const implementAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏实现')
  assert.ok(designAt >= 0 && noteAt >= 0 && implementAt >= 0)
  assert.ok(noteAt < implementAt, '短句不能落到被点名成员的正文之后：' + JSON.stringify(
    conversation.messages.map((message) => message.card.answer || message.title)))
  assert.ok(designAt < noteAt, '短句仍在交卷成员之后')
  assert.ok(conversation.messages[noteAt].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('验收项齐全')), '判定思考挂在这条短句下面')
  assert.ok(!conversation.messages.some((message) => message.kind === 'handoff'
    && (message.card.answer || '').includes('已完成，交给')), '同一处不能再补机械交接')
})

test('检查实际通过时，二次上场的机械短句不写「未通过」', () => {
  /*
   * 打回 / 复检的机械短句有时带着上一次检查的旧文案。若这一次检查正文是「通过」，
   * 短句仍写「未通过检查，交回 X」就会同屏矛盾。短句以这一次检查的实际结论为准；
   * 直播与回放读同一份块，改一处两边一致。
   */
  const plan = twoMemberPlan()
  const turn = liveTurn()
  appendRoute(turn, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(turn, '本轮计划 1/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(turn, 'assistant', '已写出可运行页面', 'p-impl', '游戏实现')
  appendParticipantEnd(turn, { id: 'p-impl', name: '游戏实现', state: 'done', conclusion: '已写出可运行页面' })
  appendRoute(turn, '本轮计划 2/2 · 质量守门人（game_check）', 'p-check', '质量守门人', true, {
    participantKind: 'agent'
  })
  appendText(turn, 'assistant', '通过：规则齐全', 'p-check', '质量守门人')
  appendParticipantEnd(turn, {
    id: 'p-check',
    name: '质量守门人',
    state: 'done',
    conclusion: '通过：规则齐全'
  })
  // 旧机械句仍写着未通过；这一次检查的实际结论是通过
  appendRoute(turn, '未通过检查，交回游戏实现', 'p-impl-2', '游戏实现')
  appendText(turn, 'assistant', '补了一处边界提示', 'p-impl-2', '游戏实现')

  const conversation = buildMaRoundConversation({ turn, plan: { ...plan, state: 'DONE' } })
  assert.ok(conversation)
  const check = conversation.messages.find((message) => message.kind === 'member'
    && message.title === '质量守门人')
  assert.ok(check)
  assert.match(check.card.answer, /通过/, '检查正文是通过')
  const handoff = conversation.messages.find((message) => message.kind === 'handoff'
    && (message.card.answer || '').includes('游戏实现')
    && ((message.card.answer || '').includes('通过') || (message.card.answer || '').includes('未通过')))
  assert.ok(handoff)
  assert.equal(handoff.card.answer, '检查通过，交给游戏实现',
    '短句按这一次检查的实际结论写，不能继续写未通过')
})

test('检查实际不通过时，二次上场的机械短句仍写「未通过检查」', () => {
  const plan = twoMemberPlan()
  const turn = liveTurn()
  appendRoute(turn, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(turn, '本轮计划 1/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(turn, 'assistant', '第一版实现', 'p-impl', '游戏实现')
  appendParticipantEnd(turn, { id: 'p-impl', name: '游戏实现', state: 'done', conclusion: '第一版实现' })
  appendRoute(turn, '本轮计划 2/2 · 质量守门人（game_check）', 'p-check', '质量守门人', true, {
    participantKind: 'agent'
  })
  appendText(turn, 'assistant', '不通过：缺平局判定', 'p-check', '质量守门人')
  appendParticipantEnd(turn, {
    id: 'p-check',
    name: '质量守门人',
    state: 'done',
    conclusion: '不通过：缺平局判定'
  })
  appendRoute(turn, '未通过检查，交回游戏实现', 'p-impl-2', '游戏实现')
  appendText(turn, 'assistant', '补上平局判定', 'p-impl-2', '游戏实现')

  const conversation = buildMaRoundConversation({ turn, plan: { ...plan, state: 'DONE' } })
  assert.ok(conversation)
  const check = conversation.messages.find((message) => message.kind === 'member'
    && message.title === '质量守门人')
  assert.ok(check)
  assert.match(check.card.answer, /不通过/, '检查正文是不通过')
  const handoff = conversation.messages.find((message) => message.kind === 'handoff'
    && (message.card.answer || '').includes('未通过检查'))
  assert.ok(handoff, '不通过时短句仍写未通过检查')
  assert.equal(handoff.card.answer, '未通过检查，交回游戏实现')
})

test('主及时纠错：交回短句与返工上场行同文时，短句仍夹在上一版与返工之间', () => {
  /*
   * 后端把「存在严重偏离，交回 X」同时当返工成员自己的路由行：直播里这两帧文案完全一样。
   * 旧口径按「同文去重」吞掉后者，返工正文就并进上一版卡片，中栏看起来是
   * 「返工正文在前、交回短句在后」；回放有两条访次，两边顺序不一致。
   * 锁：说话人不同就保留返工上场行，返工另起一版，短句夹在两版之间且带自己的判定思考。
   */
  const plan = resumedTwoMemberPlan()
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '第一版：写了别的模块', 'p-design', '游戏玩法设计')
  // 判定短句（方案主）先到
  appendRoute(live, '存在严重偏离，交回游戏玩法设计', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'reasoning', '第一版与分工重复，需要交回重做。', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  // 返工上场行与短句同文，但说话人是成员自己：不能被去重吞掉
  appendRoute(live, '存在严重偏离，交回游戏玩法设计', 'p-design', '游戏玩法设计', undefined, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '第二版：只补玩法规则', 'p-design', '游戏玩法设计')
  appendRoute(live, '本轮计划 2/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '已实现五子棋单页', 'p-impl', '游戏实现')

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title), ['游戏玩法设计', '游戏玩法设计', '游戏实现'],
    '交回仍是同一成员的两个访次，返工正文不能并进上一版')
  const noteAt = conversation.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === '存在严重偏离，交回游戏玩法设计')
  assert.ok(noteAt >= 0)
  const firstAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.key === members[0].key)
  const secondAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.key === members[1].key)
  assert.ok(firstAt < noteAt && noteAt < secondAt, '短句必须夹在上一版与返工那一版之间')
  assert.equal(conversation.messages.filter((message) => message.kind === 'handoff'
    && message.card.answer === '存在严重偏离，交回游戏玩法设计').length, 1, '同一句判定只出一条')
  assert.ok(conversation.messages[noteAt].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('分工重复')), '判定短句要认领自己的判定思考，不能只剩机械交回句')
})

test('主及时纠错：短句带判定依据时，打回兜底不重复写同一句', () => {
  /*
   * 手测现象：方案主短句「存在严重偏离，交回 X」下面已经带了判定依据，X 这次没再开口，
   * 收尾的「打回句兜底」又按纯短句补了一条——同一句出现两次，第二张卡还没有思考。
   * 锁：比较兜底文案时只取主短句，带依据的那条也算出现过；真正的第二次交回仍另出一条。
   */
  const plan = designThenImplementPlan()
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '第一版：写了别的模块', 'p-design', '游戏玩法设计')
  const reason = '玩法范围与分工重复，需要交回重做。'
  appendRoute(live, `存在严重偏离，交回游戏玩法设计\n\n${reason}`, 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(live, 'reasoning', reason, 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const notes = conversation.messages.filter((message) => message.kind === 'handoff'
    && (message.card.answer || '').startsWith('存在严重偏离，交回游戏玩法设计'))
  assert.equal(notes.length, 1, '同一句主短句只出现一次，打回兜底不能补第二条')
  assert.equal((notes[0].card.answer || '').includes(reason), true, '保留短句下面的判定依据')
  assert.ok(notes[0].card.steps.some((step) => step.type === 'reasoning' && step.text.includes('玩法范围')),
    '这条短句自己的判定思考仍在')
})

test('主及时纠错：交回短句早于成员正文到达时，仍排在该成员交卷之后', () => {
  /*
   * 兜底分支：短句块比它挂靠的成员访次还早到，{@code note.anchor} 为空，
   * 投影只能按「被点名的成员」回落位置。
   * 「交回 X」点名的就是刚交卷的这位，必须落在 X 的交卷之后；
   * 落到 X 第一次上场之前会把顺序读成「还没交卷就先被判偏离」。
   */
  const plan = designThenImplementPlan()
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({
      kind: 'route', text: '存在严重偏离，交回游戏玩法设计',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    block({
      kind: 'reasoning', text: '第一版与分工重复，需要交回重做。',
      participantName: '游戏研发团队', participantKind: 'scheme-main', participantId: 'p-note-1'
    }),
    block({ kind: 'route', text: '游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '## 验收标准\n\n- 3×3 棋盘', participantName: '游戏玩法设计' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const designAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  const noteAt = conversation.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === '存在严重偏离，交回游戏玩法设计')
  assert.ok(designAt >= 0 && noteAt >= 0, '交卷成员与判定短句都要在')
  assert.ok(designAt < noteAt, '交回短句落在该成员交卷之后，不能跑到他第一次上场之前')
  assert.ok(conversation.messages[noteAt].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('分工重复')), '兜底落位也要保住判定思考')
})

test('主及时纠错：回放事件带判定思考时投影必须挂回短句（无思考则无折叠）', () => {
  /*
   * 后端续跑落库补上「身份行 → 短句 → 判定思考」之后，回放必须和直播一致。
   * 锁两件事：has-thinking 的短句下必须有折叠；没有 reasoning 事件时不出空折叠，
   * 且两者位置都仍在下一位开始之前。
   */
  const plan = resumedTwoMemberPlan()
  const routeLine = '无严重偏离，交给游戏实现'
  const thinkLine = '规则稿验收项齐全，可以交实现。'
  const replay = (thinking: string | null) => {
    const events = [
      { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做个五子棋' },
      {
        id: 2, sessionId: 9, seq: 2, eventType: 'participant',
        contentText: JSON.stringify({ id: 'p-scheme', name: '游戏研发团队', kind: 'scheme', begin: true, depth: 0 })
      },
      { id: 3, sessionId: 9, seq: 3, eventType: 'route', contentText: '路由到 游戏研发团队' },
      {
        id: 4, sessionId: 9, seq: 4, eventType: 'participant',
        contentText: JSON.stringify({ id: 'p-design', name: '游戏玩法设计', kind: 'agent', begin: true, depth: 1 })
      },
      {
        id: 5, sessionId: 9, seq: 5, eventType: 'route',
        contentText: '本轮计划 1/2 · 游戏玩法设计（game_play_design）'
      },
      { id: 6, sessionId: 9, seq: 6, eventType: 'assistant', contentText: '## 验收标准\n\n- 15×15 棋盘' },
      {
        id: 7, sessionId: 9, seq: 7, eventType: 'participant',
        contentText: JSON.stringify({ id: 'p-main-1', name: '游戏研发团队', kind: 'scheme-main', begin: true })
      },
      { id: 8, sessionId: 9, seq: 8, eventType: 'route', contentText: routeLine },
      ...(thinking ? [{ id: 9, sessionId: 9, seq: 9, eventType: 'reasoning', contentText: thinking }] : []),
      {
        id: 10, sessionId: 9, seq: 10, eventType: 'participant',
        contentText: JSON.stringify({ id: 'p-impl', name: '游戏实现', kind: 'agent', begin: true, depth: 1 })
      },
      {
        id: 11, sessionId: 9, seq: 11, eventType: 'route',
        contentText: '本轮计划 2/2 · 游戏实现（game_implement）'
      },
      { id: 12, sessionId: 9, seq: 12, eventType: 'assistant', contentText: '已实现五子棋单页' }
    ]
    const turns = turnsFromEvents(events)
    const assistant = turns.find((turn) => turn.role === 'assistant')
    assert.ok(assistant)
    const conversation = buildMaRoundConversation({ turn: assistant, plan })
    assert.ok(conversation)
    return conversation
  }

  const withThinking = replay(thinkLine)
  const noteAt = withThinking.messages.findIndex((message) => message.kind === 'handoff'
    && message.card.answer === routeLine)
  const implementAt = withThinking.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏实现')
  assert.ok(noteAt >= 0 && noteAt < implementAt, '回放里短句仍在下一位之前')
  assert.ok(withThinking.messages[noteAt].card.steps.some((step) =>
    step.type === 'reasoning' && step.text === thinkLine), '回放必须挂上判定思考')

  const withoutThinking = replay(null)
  const plainNote = withoutThinking.messages.find((message) => message.kind === 'handoff'
    && message.card.answer === routeLine)
  assert.ok(plainNote)
  assert.deepEqual(plainNote.card.steps, [], '没有思考就不出空折叠')
  assert.ok(!JSON.stringify(withoutThinking).includes('模型本次未返回判定思考'), '不塞平台占位句')
})

test('主及时纠错：直播判定短句丢了身份，也只出判定短句，不走成关开关的机械交接', () => {
  /*
   * 手测现象：开关一直开着、重启后新开一轮，中栏只剩「游戏玩法设计已完成，交给游戏实现」。
   * 判定其实真的发了（落库有 scheme-main 短句），但直播里这条 route 的身份帧偶尔没贴到块上
   * （begin 帧与短句帧同批到达 / 下一位派工行抢了身份），块上就没有 participantKind。
   * 锁：缺身份时按正文认得出判定短句，机械交接不再露出来。
   */
  const plan = designThenImplementPlan()
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '## 验收标准\n\n- 3×3 棋盘', 'p-design', '游戏玩法设计')
  // 判定短句：身份帧没贴到块上（无 id / 无 kind）
  appendRoute(live, '无严重偏离，交给游戏实现', '', '')
  appendRoute(live, '本轮计划 2/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '已实现井字棋', 'p-impl', '游戏实现')

  const lost = live.blocks.find((item) => item.kind === 'route' && item.text === '无严重偏离，交给游戏实现')
  assert.ok(lost)
  assert.equal(lost?.participantKind, undefined, '用例前提：这条短句块上没有方案主身份')

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const raw = JSON.stringify(conversation)
  assert.ok(!raw.includes('已完成，交给'), '开关开着时不能再出机械交接：' + raw)
  assert.ok(!raw.includes('本轮计划'), '中栏交接处不投影派工进度句：' + raw)
  assert.equal(conversation.messages
    .filter((message) => message.card.answer === '无严重偏离，交给游戏实现').length, 1,
  '判定短句只出一条')

  const designAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  const noteAt = conversation.messages.findIndex((message) => message.card.answer === '无严重偏离，交给游戏实现')
  const implementAt = conversation.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏实现')
  assert.ok(designAt >= 0 && noteAt >= 0 && implementAt >= 0)
  assert.ok(designAt < noteAt && noteAt < implementAt, '短句仍夹在交卷成员与下一位之间')
  assert.deepEqual(conversation.messages[noteAt].card.steps, [], '缺身份时短句不认领成员的思考，也不出空折叠')
})

test('主及时纠错：短句接收方与计划展示名对不上时，也不补机械交接', () => {
  /*
   * 后端短句按角色名写，名单展示名可能带后缀（「游戏实现（网页）」）。
   * 接收方逐字对不上时，旧口径会当成「没有判定」再补一条机械交接；
   * 锁：只要这一处确实落过「无严重偏离，交给…」的判定，就只留判定短句。
   */
  const plan = designThenImplementPlan('游戏实现（网页）')
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '## 验收标准\n\n- 3×3 棋盘', 'p-design', '游戏玩法设计')
  appendRoute(live, '无严重偏离，交给游戏实现', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendRoute(live, '本轮计划 2/2 · 游戏实现（网页）（game_implement）', 'p-impl', '游戏实现（网页）', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '已实现井字棋', 'p-impl', '游戏实现（网页）')

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const raw = JSON.stringify(conversation)
  assert.ok(!raw.includes('已完成，交给'), '接收方名字对不上也不能退回机械交接：' + raw)
  assert.equal(conversation.messages
    .filter((message) => message.card.answer === '无严重偏离，交给游戏实现').length, 1,
  '判定短句仍是唯一那句交接')

  /*
   * 刷新 / 回放：同一份时间线落库后再投影（route 不带身份，身份由前一条 participant 帧带出）。
   * 顺序与中栏口径必须与直播一致，不能刷新后又多出一条机械交接。
   */
  const stored = turnsFromEvents([
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做一局井字棋' },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-scheme', name: '游戏研发团队', kind: 'scheme', begin: true, depth: 0 })
    },
    { id: 3, sessionId: 9, seq: 3, eventType: 'route', contentText: '路由到 游戏研发团队' },
    {
      id: 4,
      sessionId: 9,
      seq: 4,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-design', name: '游戏玩法设计', kind: 'agent', begin: true })
    },
    {
      id: 5,
      sessionId: 9,
      seq: 5,
      eventType: 'route',
      contentText: '本轮计划 1/2 · 游戏玩法设计（game_play_design）'
    },
    { id: 6, sessionId: 9, seq: 6, eventType: 'assistant', contentText: '## 验收标准\n\n- 3×3 棋盘' },
    {
      id: 7,
      sessionId: 9,
      seq: 7,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-main-1', name: '游戏研发团队', kind: 'scheme-main', begin: true })
    },
    { id: 8, sessionId: 9, seq: 8, eventType: 'route', contentText: '无严重偏离，交给游戏实现' },
    {
      id: 9,
      sessionId: 9,
      seq: 9,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-impl', name: '游戏实现（网页）', kind: 'agent', begin: true })
    },
    {
      id: 10,
      sessionId: 9,
      seq: 10,
      eventType: 'route',
      contentText: '本轮计划 2/2 · 游戏实现（网页）（game_implement）'
    },
    { id: 11, sessionId: 9, seq: 11, eventType: 'assistant', contentText: '已实现井字棋' }
  ])
  const storedTurn = stored.find((turn) => turn.role === 'assistant')
  assert.ok(storedTurn)
  const replay = buildMaRoundConversation({ turn: storedTurn, plan })
  assert.ok(replay)
  assert.deepEqual(replay.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key),
    '刷新后消息归属与顺序不变')
  assert.ok(!JSON.stringify(replay).includes('已完成，交给'), '刷新后也不能补出机械交接')
})

test('刷新回放：同一句机械交接先后交回两次，后一次不能被当成重复帧吞掉', () => {
  /*
   * 手测现象（会话 903）：收尾合并里检查第 3 次上场、选项卡在最后一个检查后面；
   * 刷新回放少了最后一条「修复完成，交给游戏体验检查复检」，检查只上场 2 次，
   * 选项卡挂回加人之前那张检查卡。根因是 appendRoute 的同文去重把后一条事件当成重复帧。
   * 锁：同文但来自两条不同落库事件的机械交接各留一块；上一条是方案主判定短句时，
   * 后一次交回仍要开新访次，选项卡最终落在最后那一次检查上。
   */
  const plan: TrialPlanView = {
    planId: 'ma-plan-903',
    state: 'DONE',
    version: 1,
    summary: '计划共 2 步 · 已完成',
    members: [
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' },
      { key: 'game_experience_check', title: '游戏体验检查', role: 'GATE' }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '输出玩法方案' },
      { seq: 2, title: '游戏体验检查', detail: '验收交付' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_experience_check', round: 1, state: 'DONE' }
  }
  const handoff = '修复完成，交给游戏体验检查复检'
  const checkBegin = (seq: number) => ({
    id: seq,
    sessionId: 9,
    seq,
    eventType: 'participant',
    contentText: JSON.stringify({
      id: 'p-check', name: '游戏体验检查', kind: 'agent', routeKey: 'game_experience_check', depth: 1, begin: true
    })
  })
  const events: TrialEvent[] = [
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做一局井字棋，只写规则' },
    { id: 2, sessionId: 9, seq: 2, eventType: 'plan', contentText: JSON.stringify(plan), summary: plan.summary },
    checkBegin(3),
    { id: 4, sessionId: 9, seq: 4, eventType: 'assistant', contentText: '第一次复核：不通过，缺先后手条款' },
    // 第一次交回：检查第 2 次上场
    { id: 5, sessionId: 9, seq: 5, eventType: 'route', contentText: handoff },
    { id: 6, sessionId: 9, seq: 6, eventType: 'assistant', contentText: '第二次复核：不通过，仍缺验收标准②' },
    // 方案主判定短句：回放按上一条身份把 scheme-main 贴到下面这句交接上
    {
      id: 7,
      sessionId: 9,
      seq: 7,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-main-1', name: '游戏研发团队', kind: 'scheme-main', depth: 0, begin: true })
    },
    // 判定短句（seq 95 形状）：与上一条不同文，带 scheme-main 身份落块
    { id: 8, sessionId: 9, seq: 8, eventType: 'route', contentText: '无严重偏离，交给游戏体验检查' },
    // 交回句（seq 98 形状）：紧跟一条不同文的判定短句，这句也带 scheme-main 身份落块
    { id: 9, sessionId: 9, seq: 9, eventType: 'route', contentText: handoff },
    checkBegin(10),
    { id: 11, sessionId: 9, seq: 11, eventType: 'assistant', contentText: '第三次复核：不通过，前两个缺口已关闭' },
    // 第二次交回（seq 125 形状）：同文但来自另一条事件，必须再开一次检查访次
    { id: 12, sessionId: 9, seq: 12, eventType: 'route', contentText: handoff },
    checkBegin(13),
    { id: 14, sessionId: 9, seq: 14, eventType: 'assistant', contentText: '第四次复核：仍不通过' },
    {
      id: 15,
      sessionId: 9,
      seq: 15,
      eventType: 'choice',
      contentText: JSON.stringify({
        question: '已交回 2 次（上限 2 次）仍未通过，是否让检查再判一次？',
        options: [{ id: 'retry', label: '让检查再判一次' }, { id: 'stop', label: '就这样吧' }],
        reply: '就这样吧',
        waiting: false
      })
    }
  ]

  const storedTurn = turnsFromEvents(events).find((turn) => turn.role === 'assistant')
  assert.ok(storedTurn)
  assert.equal(storedTurn.blocks.filter((block) => block.kind === 'route' && block.text === handoff).length, 3,
    '两条不同事件的同文交回都要留在时间线上')

  const conversation = buildMaRoundConversation({ turn: storedTurn, plan })
  assert.ok(conversation)
  const checks = conversation.messages.filter((message) => message.kind === 'member'
    && message.title === '游戏体验检查')
  /*
   * 检查先后上场四次：首次、第一次复检、方案主判定短句之后的那次复检、以及最后那次再复检。
   *
   * <p>第三条（判定短句之后紧跟的同文交接）以前被并进第二次复检那张旧卡：
   * 回放给「机械交接行」继承了方案主身份，投影就把它当成方案主的又一句短句，
   * 后面的正文自然回到上一张检查卡。补人之后的过程正是因为这一条并进了回执上面那张旧卡。
   * 现在机械交接行不再继承方案主身份，四位各开一张卡，顺序与直播一致。
   */
  assert.deepEqual(checks.map((message) => message.key),
    ['ma-member:ma-plan-903:2', 'ma-member:ma-plan-903:2:v2',
      'ma-member:ma-plan-903:2:v3', 'ma-member:ma-plan-903:2:v4'],
    '检查每次上场各开一条访次，后三次交回都不能并回旧卡')
  assert.equal(checks[1].choice?.question, undefined, '第二次上场的检查卡不挂最后那张到顶选项卡')
  assert.equal(checks[3].choice?.question, '已交回 2 次（上限 2 次）仍未通过，是否让检查再判一次？',
    '选项卡跟着最后一次上场的检查')
  assert.equal(conversation.messages[conversation.messages.length - 1].key, checks[3].key,
    '最后一条消息就是最后一次上场的检查，选项卡跟着它')

  // 刷新回放再投影一次：同一批事件得到同一批消息 key，不因为重复投影多切访次
  const again = turnsFromEvents(events).find((turn) => turn.role === 'assistant')
  assert.ok(again)
  const replay = buildMaRoundConversation({ turn: again, plan })
  assert.ok(replay)
  assert.deepEqual(replay.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key))
})

test('直播与重复帧：没有事件主键时，同文机械交接仍按重复帧去重', () => {
  /*
   * 直播回调不传落库事件主键（sourceEventId 为空）：同一句交回被重连 / 重复推送两次，
   * 必须仍只留一块。直播只在「上一次交接点名的成员已经交过卷」时放宽（见下一条用例），
   * 没有交卷记录的同文帧一律按重复帧吞掉。
   * 同一条事件（主键相同）重复处理两次，也仍按重复帧吞掉。
   */
  const handoffText = '修复完成，交给游戏体验检查复检'
  // 直播重复推送同一句（同一说话人）：没有事件主键，仍只留一块
  const live = liveTurn()
  appendRoute(live, handoffText, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  appendRoute(live, handoffText, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  assert.equal(live.blocks.filter((block) => block.kind === 'route' && block.text === handoffText).length, 1,
    '直播同一个人重复推送同文交回：仍只留一块')

  // 中间只夹了同一位的推理 / 工具（同一次上场的流式过程）：仍是重复帧，不能放大成第二次上场
  const noisy = liveTurn()
  appendRoute(noisy, handoffText, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  appendText(noisy, 'reasoning', '正在复核落子判定…', 'p-check', '游戏体验检查')
  appendRoute(noisy, handoffText, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  assert.equal(noisy.blocks.filter((block) => block.kind === 'route' && block.text === handoffText).length, 1,
    '同一次上场中间只有推理时，同文路由仍是重复帧')

  /*
   * 直播既有例外保持不变：上一条是方案主判定短句、这一条带了成员身份（会话 903 的形状）。
   * 这刀不允许把它改成只留一块，否则直播反而会少一次检查上场。
   */
  const kept = liveTurn()
  appendRoute(kept, handoffText, 'p-main-1', '游戏研发团队', undefined, { participantKind: 'scheme-main' })
  appendRoute(kept, handoffText, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  assert.equal(kept.blocks.filter((block) => block.kind === 'route' && block.text === handoffText).length, 2,
    '直播里方案主短句之后的成员交回仍各留一块');

  // 回放里同一条事件被处理两次（主键相同）：仍按重复帧吞掉
  const replay = liveTurn()
  appendRoute(replay, handoffText, 'p-main-1', '游戏研发团队', undefined, { participantKind: 'scheme-main' }, 7)
  appendRoute(replay, handoffText, '', '', undefined, undefined, 7)
  assert.equal(replay.blocks.filter((block) => block.kind === 'route' && block.text === handoffText).length, 1,
    '同一个落库主键重复处理不能多出一块')

  // 非机械交接的同文路由：即使主键不同也仍去重
  const plain = liveTurn()
  appendRoute(plain, '无严重偏离，交给游戏体验检查', 'p-main-1', '游戏研发团队', undefined, { participantKind: 'scheme-main' }, 8)
  appendRoute(plain, '无严重偏离，交给游戏体验检查', '', '', undefined, undefined, 9)
  assert.equal(plain.blocks.filter((block) => block.kind === 'route'
    && block.text === '无严重偏离，交给游戏体验检查').length, 1, '只放宽机械交接，其它同文路由继续去重')
})

/**
 * 两位成员的本轮计划：实现 + 检查，检查承担闸门。
 *
 * @return 计划视图
 */
function checkReworkPlan(): TrialPlanView {
  return {
    planId: 'ma-plan-1250',
    state: 'DONE',
    version: 1,
    summary: '计划共 2 步 · 已完成',
    members: [
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_experience_check', title: '游戏体验检查', role: 'GATE' }
    ],
    steps: [
      { seq: 1, title: '游戏实现', detail: '按所选语言写代码' },
      { seq: 2, title: '游戏体验检查', detail: '验收交付' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_experience_check', round: 1, state: 'DONE' }
  }
}

/**
 * 记一条检查在直播里的成文结论。
 *
 * @param turn 助手轮
 * @param text 检查这一版的成文结论
 */
function liveCheckAnswer(turn: ChatTurn, text: string) {
  appendText(turn, 'assistant', text, 'p-check', '游戏体验检查')
}

test('直播：两次同文机械复检之间交过卷时，第二条必须留下并另开检查卡', () => {
  /*
   * 现象：第二次复检写的是同一句「修复完成，交给游戏体验检查复检」。落库是两条事件，
   * 回放按主键各留一块；直播 / 内存快照没有主键，旧口径按正文去重把第二条吞掉，
   * 检查只上场一次，也不出现第二张检查卡。
   * 锁：上一条同文交接点名的成员已经交过卷，这一条就是又一次上场，必须留下；
   * 中间只有推理 / 工具时仍按重复帧吞掉（上一条用例已锁）。
   */
  const handoff = '修复完成，交给游戏体验检查复检'
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, { participantKind: 'scheme' })
  appendRoute(live, '本轮计划 2/2 · 游戏体验检查（game_experience_check）', 'p-check', '游戏体验检查', true, {
    participantKind: 'agent'
  })
  liveCheckAnswer(live, '第一次复核：不通过，缺先后手条款')
  // 第一次复检：上一条路由不是同一句，直接留下
  appendRoute(live, handoff, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  liveCheckAnswer(live, '第二次复核：不通过，仍缺验收标准')
  // 第二次同文复检：中间这位已经交过卷，必须留下，投影才会另开一张检查卡
  appendRoute(live, handoff, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  liveCheckAnswer(live, '第三次复核：通过')

  assert.equal(live.blocks.filter((block) => block.kind === 'route' && block.text === handoff).length, 2,
    '两次复检的同文路由都要留在直播时间线上')

  const conversation = buildMaRoundConversation({ turn: live, plan: checkReworkPlan() })
  assert.ok(conversation)
  const checks = conversation.messages.filter((message) => message.kind === 'member'
    && message.title === '游戏体验检查')
  assert.deepEqual(checks.map((message) => message.card.answer), [
    '第一次复核：不通过，缺先后手条款',
    '第二次复核：不通过，仍缺验收标准',
    '第三次复核：通过'
  ], '第二次同文复检另开一张检查卡，新结论不并回上一张')
  assert.equal(conversation.messages[conversation.messages.length - 1].key, checks[checks.length - 1].key,
    '最后一条消息是最后一次上场的检查')
})

test('刷新后续上的直播：已有路由带落库主键、新帧不带主键时，交过卷的同文复检仍要留下', () => {
  /*
   * 刷新后页面先用回放重建这一轮：已有路由块带数字主键，之后再到的直播帧不带主键。
   * 旧口径两道例外都不成立（laterHandoff 要求两边都有主键且不同，liveReworkAgain 要求两边都没有），
   * 第二次同文复检被当成重复帧吞掉；再刷新一次走纯回放，两条又都在，两边不一致。
   * 锁：两边主键不成对时仍按「被点名成员是否已交卷」判断——交过卷就留下，
   * 投影据此另开一次检查访次，与再刷新后的回放一致。
   */
  const plan = checkReworkPlan()
  const handoff = '修复完成，交给游戏体验检查复检'
  const events: TrialEvent[] = [
    { id: 1, sessionId: 9, seq: 1, eventType: 'plan', contentText: JSON.stringify(plan), summary: plan.summary },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-check', name: '游戏体验检查', kind: 'agent', routeKey: 'game_experience_check', depth: 1, begin: true
      })
    },
    { id: 3, sessionId: 9, seq: 3, eventType: 'assistant', contentText: '第一次复核：不通过，缺先后手条款' },
    // 第一次复检：已落库，回放块带数字主键
    { id: 4, sessionId: 9, seq: 4, eventType: 'route', contentText: handoff },
    { id: 5, sessionId: 9, seq: 5, eventType: 'assistant', contentText: '第二次复核：不通过，仍缺验收标准' }
  ]
  const turn = turnsFromEvents(events).find((item) => item.role === 'assistant')
  assert.ok(turn)
  assert.equal(turn.blocks.filter((block) => block.kind === 'route' && block.text === handoff).length, 1,
    '回放重建时只有一条已落库的同文复检')

  // 刷新后直播续上：同文复检没有落库主键，但被点名成员在已有路由之后已经交过卷
  appendRoute(turn, handoff, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  assert.equal(turn.blocks.filter((block) => block.kind === 'route' && block.text === handoff).length, 2,
    '混合情况下交过卷的同文复检必须留下')
  liveCheckAnswer(turn, '第三次复核：通过')

  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  const checks = conversation.messages.filter((message) => message.kind === 'member'
    && message.title === '游戏体验检查')
  assert.deepEqual(checks.map((message) => message.card.answer), [
    '第一次复核：不通过，缺先后手条款',
    '第二次复核：不通过，仍缺验收标准',
    '第三次复核：通过'
  ], '留下的第二条按新访次投影，检查卡不会并回旧卡')
  assert.equal(conversation.messages[conversation.messages.length - 1].key, checks[checks.length - 1].key,
    '最后一条消息是最后一次上场的检查')
})

test('刷新后续上的直播：混合情况但被点名成员还没交卷时，同文重复帧仍吞掉', () => {
  /*
   * 与上一条同形，只是回放停在交接句上：上一条路由之后没有这位成员的正文。
   * 说明这一条直播帧仍是同一句被重复推送（刷新后重连补发），不能放大成又一次检查上场。
   */
  const plan = checkReworkPlan()
  const handoff = '修复完成，交给游戏体验检查复检'
  const events: TrialEvent[] = [
    { id: 1, sessionId: 9, seq: 1, eventType: 'plan', contentText: JSON.stringify(plan), summary: plan.summary },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-check', name: '游戏体验检查', kind: 'agent', routeKey: 'game_experience_check', depth: 1, begin: true
      })
    },
    { id: 3, sessionId: 9, seq: 3, eventType: 'assistant', contentText: '第一次复核：不通过，缺先后手条款' },
    { id: 4, sessionId: 9, seq: 4, eventType: 'route', contentText: handoff }
  ]
  const turn = turnsFromEvents(events).find((item) => item.role === 'assistant')
  assert.ok(turn)

  appendRoute(turn, handoff, 'p-check', '游戏体验检查', undefined, { participantKind: 'agent' })
  assert.equal(turn.blocks.filter((block) => block.kind === 'route' && block.text === handoff).length, 1,
    '被点名成员还没交卷，混合情况下的同文帧仍是重复推送')
})

test('内存快照：同文复检的两条路由都要留下，刷新后与直播一致', () => {
  /*
   * 跑到一半刷新读的是内存快照：事件没有落库主键（id 为空），必须和直播走同一套判断，
   * 不能因为进了 turnsFromEvents 又把第二条同文复检按重复帧吞掉。
   */
  const handoff = '修复完成，交给游戏体验检查复检'
  const plan = checkReworkPlan()
  const snapshot = [
    { id: null, sessionId: 9, seq: 1, eventType: 'plan', contentText: JSON.stringify(plan), summary: plan.summary },
    {
      id: null,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-check', name: '游戏体验检查', kind: 'agent', routeKey: 'game_experience_check', depth: 1, begin: true
      })
    },
    { id: null, sessionId: 9, seq: 3, eventType: 'assistant', contentText: '第一次复核：不通过，缺先后手条款' },
    { id: null, sessionId: 9, seq: 4, eventType: 'route', contentText: handoff },
    { id: null, sessionId: 9, seq: 5, eventType: 'assistant', contentText: '第二次复核：不通过，仍缺验收标准' },
    { id: null, sessionId: 9, seq: 6, eventType: 'route', contentText: handoff },
    { id: null, sessionId: 9, seq: 7, eventType: 'assistant', contentText: '第三次复核：通过' }
  ] as unknown as TrialEvent[]

  const turn = turnsFromEvents(snapshot).find((item) => item.role === 'assistant')
  assert.ok(turn)
  assert.equal(turn.blocks.filter((block) => block.kind === 'route' && block.text === handoff).length, 2,
    '内存快照里的两条同文复检都要留下')

  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  const checks = conversation.messages.filter((message) => message.kind === 'member'
    && message.title === '游戏体验检查')
  assert.deepEqual(checks.map((message) => message.card.answer), [
    '第一次复核：不通过，缺先后手条款',
    '第二次复核：不通过，仍缺验收标准',
    '第三次复核：通过'
  ], '刷新读快照时第二次复检同样另开检查卡')
})

test('主及时纠错关闭：中栏只留机械交接，不出判定短句，也不出派工进度句', () => {
  /*
   * 开关关闭时后端根本不判定（没有 scheme-main 短句），中栏只能有机械交接棒。
   * 锁：不出判定短句、不出「本轮计划 N/M」，交接句仍是「A 已完成，交给 X」。
   */
  const plan = designThenImplementPlan()
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '## 验收标准\n\n- 3×3 棋盘', 'p-design', '游戏玩法设计')
  appendRoute(live, '本轮计划 2/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(live, 'assistant', '已实现井字棋', 'p-impl', '游戏实现')

  const conversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(conversation)
  const handoffs = conversation.messages
    .filter((message) => message.kind === 'handoff')
    .map((message) => message.card.answer)
  assert.ok(handoffs.includes('游戏玩法设计已完成，交给游戏实现'),
    '关闭时保留机械交接棒：' + handoffs.join(' | '))
  const raw = JSON.stringify(conversation)
  assert.ok(!raw.includes('无严重偏离'), '关闭时不能出现判定短句：' + raw)
  assert.ok(!raw.includes('本轮计划'), '关闭时也不投影派工进度句：' + raw)
})

test('主及时纠错开关隔离：续跑计划帧丢了 dependsOn 时，关着补机械棒、开着只留判定短句', () => {
  /*
   * 真实续跑 / 停等恢复重放的计划帧：members 仍在，但 dependsOn 被写成空数组。
   * 旧口径只在 deps 非空时出机械棒，deps 为空就整段吞掉；开关关着没有判定短句兜底，
   * 交卷与下一成员之间于是整根消失。这里用同一份「丢依赖」计划分别锁开关两侧：
   * - 关：必须补「A 已完成，交给 X」，且不出判定短句 / 派工进度句；
   * - 开：同一处只能有判定短句，不能再退回机械棒。
   */
  const plan = resumedTwoMemberPlan()

  const offLive = liveTurn()
  appendRoute(offLive, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(offLive, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(offLive, 'assistant', '## 验收标准\n\n- 15×15 棋盘', 'p-design', '游戏玩法设计')
  appendRoute(offLive, '本轮计划 2/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(offLive, 'assistant', '已实现五子棋单页', 'p-impl', '游戏实现')
  const off = buildMaRoundConversation({ turn: offLive, plan })
  assert.ok(off)
  const offHandoffs = off.messages
    .filter((message) => message.kind === 'handoff')
    .map((message) => message.card.answer)
  assert.ok(offHandoffs.includes('游戏玩法设计已完成，交给游戏实现'),
    '计划帧丢 dependsOn 也不能吞掉机械交接棒：' + offHandoffs.join(' | '))
  const offRaw = JSON.stringify(off)
  assert.ok(!offRaw.includes('无严重偏离'), '关着不能出现判定短句：' + offRaw)
  assert.ok(!offRaw.includes('本轮计划'), '关着也不能投影派工进度句：' + offRaw)

  const onLive = liveTurn()
  appendRoute(onLive, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(onLive, '本轮计划 1/2 · 游戏玩法设计（game_play_design）', 'p-design', '游戏玩法设计', true, {
    participantKind: 'agent'
  })
  appendText(onLive, 'assistant', '## 验收标准\n\n- 15×15 棋盘', 'p-design', '游戏玩法设计')
  appendRoute(onLive, '无严重偏离，交给游戏实现', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendText(onLive, 'reasoning', '规则稿验收项齐全，可以交实现。', 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  appendRoute(onLive, '本轮计划 2/2 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent'
  })
  appendText(onLive, 'assistant', '已实现五子棋单页', 'p-impl', '游戏实现')
  const on = buildMaRoundConversation({ turn: onLive, plan })
  assert.ok(on)
  const designAt = on.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏玩法设计')
  const noteAt = on.messages.findIndex((message) => message.card.answer === '无严重偏离，交给游戏实现')
  const implementAt = on.messages.findIndex((message) => message.kind === 'member'
    && message.title === '游戏实现')
  assert.ok(designAt >= 0 && noteAt >= 0 && implementAt >= 0)
  assert.ok(designAt < noteAt && noteAt < implementAt,
    '开着时判定短句仍夹在交卷与下一成员之间')
  assert.ok(!on.messages.some((message) => message.kind === 'handoff'
    && (message.card.answer || '').includes('已完成，交给')),
    '开着时不能再退回机械交接：' + JSON.stringify(on.messages.map((message) => message.card.answer)))
  assert.ok(on.messages[noteAt].card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('验收项齐全')), '判定思考仍挂在这条短句下面')
})

test('主及时纠错：直播与落库回放走同一身份，刷新后判定思考仍挂在同一条短句下', () => {
  /*
   * 直播走 appendRoute / appendText，回放走 turnsFromEvents；两条路都要把
   * scheme-main 的 kind 与 id 贴到「短句 + 思考」这一对上。
   * 只补身份，不新建块、不改投影：缺身份时思考会掉到成员归属里，刷新后再也挂不回来。
   */
  const plan = threeMemberPlan()
  const routeLine = '存在严重偏离，交回游戏实现'
  const thinkLine = '交付物是另一款游戏，与井字棋无关。'

  // 直播：身份帧 + 短句 + 判定思考，全部由同一套 append* 写入
  const live = liveTurn()
  appendRoute(live, '路由到 游戏研发团队', 'p-scheme', '游戏研发团队', true, {
    participantKind: 'scheme',
    participantDepth: 0
  })
  appendRoute(live, '路由后串行 3/3 · 游戏实现（game_implement）', 'p-impl', '游戏实现', true, {
    participantKind: 'agent',
    participantDepth: 1
  })
  appendText(live, 'assistant', '做了一套俄罗斯方块', 'p-impl', '游戏实现')
  appendRoute(live, routeLine, 'p-main-1', '游戏研发团队', undefined, { participantKind: 'scheme-main' })
  appendText(live, 'reasoning', thinkLine, 'p-main-1', '游戏研发团队', undefined, {
    participantKind: 'scheme-main'
  })
  const liveConversation = buildMaRoundConversation({ turn: live, plan })
  assert.ok(liveConversation)

  // 回放：同一条时间线落库后再投影（participant 帧只带 id / name / kind）
  const stored = turnsFromEvents([
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做一局井字棋' },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-scheme', name: '游戏研发团队', kind: 'scheme', begin: true, depth: 0 })
    },
    { id: 3, sessionId: 9, seq: 3, eventType: 'route', contentText: '路由到 游戏研发团队' },
    {
      id: 4,
      sessionId: 9,
      seq: 4,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-impl', name: '游戏实现', kind: 'agent', begin: true, depth: 1 })
    },
    { id: 5, sessionId: 9, seq: 5, eventType: 'route', contentText: '路由后串行 3/3 · 游戏实现（game_implement）' },
    { id: 6, sessionId: 9, seq: 6, eventType: 'assistant', contentText: '做了一套俄罗斯方块' },
    {
      id: 7,
      sessionId: 9,
      seq: 7,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-main-1', name: '游戏研发团队', kind: 'scheme-main', begin: true })
    },
    { id: 8, sessionId: 9, seq: 8, eventType: 'route', contentText: routeLine },
    { id: 9, sessionId: 9, seq: 9, eventType: 'reasoning', contentText: thinkLine }
  ])
  const storedTurn = stored.find((turn) => turn.role === 'assistant')
  assert.ok(storedTurn)
  const replayConversation = buildMaRoundConversation({ turn: storedTurn, plan })
  assert.ok(replayConversation)

  // 两次投影的署名与 key 必须一致：刷新不该改变消息归属
  assert.deepEqual(replayConversation.messages.map((message) => message.key),
    liveConversation.messages.map((message) => message.key))
  assert.deepEqual(replayConversation.progress, liveConversation.progress)

  // 短句都还是那一条，思考挂在它下面，没有被挤成第二条路由
  for (const conversation of [liveConversation, replayConversation]) {
    const handoffs = conversation.messages.filter((message) => message.kind === 'handoff')
    const deviated = handoffs[handoffs.length - 1]
    assert.equal(deviated?.card.answer, routeLine, '主纠错短句仍是最后一条交接')
    assert.equal(deviated?.title, '游戏研发团队', '短句仍署方案主名')
    assert.ok(deviated?.card.steps.some((step) => step.type === 'reasoning' && step.text === thinkLine),
      '判定思考挂在这条短句下面，点开能看到全文')
    assert.ok(!handoffs.some((message) => message.card.answer === '路由到 游戏研发团队'),
      '方案主不补占位路由，宿主的「路由到 方案名」不会重复出现')
  }
})

test('上一位失败（流式超时）时交接句写明未完成与原因，不再写已完成', () => {
  /*
   * 手测现场：设计者终答撞流式超时，卡片写「模型流式响应超时」，
   * 方案主却紧接着写「游戏玩法设计已完成，交给游戏实现」。同一屏一边失败一边已完成。
   */
  const plan = threeMemberPlan({
    state: 'FAILED',
    cursor: { stepIndex: 3, currentKey: 'game_implement', round: 1, state: 'RUNNING' }
  })
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 2/3 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '## 验收标准', participantName: '游戏玩法设计' }),
    // 终答撞流式超时：已流出的正文保留，另加一行真实原因
    block({ kind: 'error', text: '模型流式响应超时', participantName: '游戏玩法设计' }),
    block({ kind: 'route', text: '路由后串行 3/3 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已写入页面', participantName: '游戏实现' })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const handoffs = conversation.messages.filter((message) => message.kind === 'handoff')
  const between = handoffs.find((message) => (message.card.answer || '').includes('游戏实现'))
  assert.ok(between, '成员之间仍有短交接')
  assert.match(between.card.answer, /未完成/, '失败的上一位不能写「已完成」')
  assert.match(between.card.answer, /模型流式响应超时/, '交接句必须带真实失败原因')
  assert.equal(between.card.answer.includes('已完成'), false, '同一屏不能一边失败一边已完成')
})

test('流式超时记在真正被打断的成员上：上一位保持已完成，产物与失败终态不丢', () => {
  /*
   * 手测现场：设计者已交付规则稿；实现者写完文件后收终答空闲超时。
   * 后端补写应把实现者的 begin / 工具 / 文件 / 失败终态一起留下，
   * 投影就不能把全局 ERROR 挂回设计者，也不能让实现者变成只有头像的空卡。
   */
  const plan = threeMemberPlan({
    state: 'FAILED',
    members: [
      { key: 'game_play_design', title: '游戏玩法设计', role: 'WORK' },
      { key: 'game_implement', title: '游戏实现', role: 'WORK' }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '输出规则稿' },
      { seq: 2, title: '游戏实现', detail: '按规则稿写代码' }
    ],
    cursor: { stepIndex: 2, currentKey: 'game_implement', round: 1, state: 'FAILED' }
  })
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/2 · 游戏玩法设计（game_play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '交付了 HTML 单页五子棋规则稿：…', participantName: '游戏玩法设计' }),
    block({ kind: 'route', text: '路由后串行 2/2 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({
      kind: 'tool',
      text: 'workspaceWriteFile',
      detail: '{"path":"gobang.html"}',
      toolName: 'workspaceWriteFile',
      toolState: 'done',
      participantName: '游戏实现'
    }),
    block({
      kind: 'file',
      text: 'gobang.html',
      participantName: '游戏实现',
      file: { fileName: 'gobang.html', size: 2048, downloadUrl: '/f/2' }
    }),
    // 参与者终态：实现者失败，卡片必须收成 failed 并保留原因
    block({ kind: 'route', text: '', participantName: '游戏实现', closed: 'failed' }),
    // 全局 ERROR 无参与者身份：应挂到最近真正上场的实现者，而不是上一位设计者
    block({ kind: 'error', text: '模型流式响应超时' })
  ]

  const conversation = buildMaRoundConversation({ turn: { ...assistantTurn(blocks), status: 'error' }, plan })
  assert.ok(conversation)

  const handoff = conversation.messages.find((message) =>
    message.kind === 'handoff' && (message.card.answer || '').includes('游戏实现'))
  assert.ok(handoff, '成员之间仍有短交接')
  assert.equal(handoff.card.answer, '游戏玩法设计已完成，交给游戏实现',
    '上一位已完整交付，不能因为下一位超时被改写成未完成')

  const design = conversation.messages.find((message) => message.title === '游戏玩法设计')
  assert.ok(design)
  assert.deepEqual(design.card.errors, [], '超时不能记到已经完成的设计者头上')
  assert.equal(design.card.pending, false)

  const impl = conversation.messages.find((message) => message.title === '游戏实现')
  assert.ok(impl, '被打断的实现者仍要有一张卡')
  assert.equal(impl.card.files.length, 1, '已写入的产物必须保留在被打断成员的卡上')
  assert.ok(impl.card.errors.includes('模型流式响应超时'), '失败原因写在真正超时的成员卡上')
  assert.equal(impl.card.closed, 'failed', '超时是有原因的失败，不是无提示的空白上场卡')
  assert.equal(impl.card.pending, false, '本轮已经结束，头像必须停下')
  assert.equal(impl.streaming, false, '发送可点时成员卡不能还在流式')
})

test('整轮已收口时，光标还停在执行中的成员也不能再转圈', () => {
  /*
   * 手测现场：重检访次失败 / 整轮超时后，计划光标没来得及推进，仍停在 RUNNING；
   * 头像一直转，输入框却已经能发下一条。运行态必须与本轮终态同源。
   */
  const plan = threeMemberPlan({
    state: 'FAILED',
    cursor: { stepIndex: 3, currentKey: 'game_implement', round: 1, state: 'RUNNING' }
  })
  const turn = { ...assistantTurn(roundBlocks()), status: 'error' as const }
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  const impl = conversation.messages.find((message) => message.title === '游戏实现')
  assert.ok(impl)
  assert.equal(impl.streaming, false, '本轮已收口，成员卡不能还在流式')
  assert.equal(impl.card.pending, false, '头像必须停下')
  assert.equal(impl.card.closed, 'failed', '失败收口要落到卡片终态')
})

test('对话页与 MA 中栏共用同一份投影（源码契约）', () => {
  const flow = readSrc('src/components/runtime/ma/MaRunFlow.vue')
  // 与对话页同一份投影；方案运行页额外说明「这一轮一定是方案轮」，让虚拟根不等计划帧先出头
  assert.match(flow,
    /buildMaRoundConversation\(\{[\s\S]*?turn: group\.assistant,[\s\S]*?plan: group\.plan,[\s\S]*?expectScheme: props\.schemeRun === true[\s\S]*?\}\)/)
  assert.match(flow, /<MaRoundTurn[\s\S]*?:conversation="schemeRoundOf\(group\)!"/)
  // 方案轮只走方案段；非方案分支（单 Agent / 工作流）不再多挂一张计划卡
  assert.match(flow, /class="ma-turn__round/, '方案对话分支仍在')
  assert.equal(flow.includes('ma-turn__plan'), false, '中栏不再渲染计划卡区块')

  const chat = readSrc('src/components/runtime/ChatPanel.vue')
  // 行模型收口成一条纯函数：对话页只按各段结果画，不在这里各写一遍判定
  assert.match(chat, /buildChatRows\(props\.turns\)/)
  assert.match(chat, /v-if="row\.entrySegment"[\s\S]*?<MaRoundTurn/)
  assert.match(chat, /v-if="row\.schemeRound"[\s\S]*?<MaRoundTurn/)
  const rowModel = readSrc('src/components/runtime/chatRowModel.ts')
  assert.match(rowModel, /buildMaRoundConversation\(\{ turn, plan: flow\?\.plan \}\)/)
  assert.match(rowModel, /buildMaEntrySegment\(\{ turn, plan: flow\?\.plan \}\)/)
  assert.equal(rowModel.includes('entryName'), false, '行模型不再把入口展示名传进方案投影')
  // 方案轮判定不再等光标：方案身份帧一到就进方案段，计划到了再补方案头与名单
  assert.match(readSrc('src/components/runtime/ma/maRoundConversation.ts'),
    /plan && \(plan\.cursor \|\| \(plan\.members \|\| \[\]\)\.length > 0\)/,
    '有成员名单就认方案轮，不等光标')
  // 用户轮必须无条件成行：任何条件都不能把用户这句话藏掉
  assert.match(rowModel, /if \(turn\.role !== 'assistant'\) \{\s*rows\.push\(\{ turn \}\)\s*continue\s*\}/,
    '用户轮先成行，投影异常只降级助手轮')
  // 段的顺序：入口段在方案段之上，方案段要先于单 Agent 计划流分支
  assert.ok(chat.indexOf('v-if="row.entrySegment"') < chat.indexOf('v-if="row.schemeRound"'),
    '入口段先于方案段出现')
  assert.ok(chat.indexOf('v-if="row.schemeRound"') < chat.indexOf('v-else-if="row.flow'),
    '方案对话分支要先于单 Agent 计划流分支')

  const round = readSrc('src/components/runtime/ma/MaRoundTurn.vue')
  assert.match(round, /<WorkbenchActorCard/, '四块复用单 Agent 同一个组件')
  assert.ok(!round.includes('<PlanCard'), '方案对话里不再渲染执行计划大卡')
  assert.ok(!round.includes('RouterTimeline'), '方案对话里不再渲染路由卡')
  // 思考 / 正文沿用单 Agent 同一套折叠与四行限高；MA 不再打开「收口后完整展开」
  assert.ok(!round.includes('long-body-collapse'),
    'MA 成员正文不再走「收口后完整展开」，回到四行 + 展开全文')
  assert.match(round, /:turn="turnOf\(message\)"/, '状态按消息切，不另造投影')
  assert.match(round, /:deep\(\.md\.answer \.md-table\)/, 'MA 正文表格按卡片宽度换行，不撑出横向滚动条')

  const card = readSrc('src/components/runtime/workbench/chat/WorkbenchActorCard.vue')
  assert.ok(!card.includes('longBodyCollapse'), '共享卡片不保留 MA 专用的自动展开开关')
  assert.match(card, /<FoldSection[\s\S]*?actorThinkingText\(card\)/, '思考仍走共享折叠区')
  assert.match(card, /:action="bodyExpandActionOf\(\)"/, '展开 / 收起仍用共享结果框按钮')
  // 四行口径集中一处：不再有「MA 终稿默认完整展开」的分支，单 Agent / 工作流与 MA 同一条路径
  assert.match(card, /const limited = bodyTextLimited\(props\.turn, props\.card\)/,
    '正文限高只看共享的中间过程口径')
  assert.match(card, /max-width: min\(640px, calc\(100% - 48px\)\)/,
    '窄栏把左侧缩进算进可用宽度，避免右侧被裁 / 横向滚动')

  const chatShell = readSrc('src/components/runtime/ChatPanel.vue')
  assert.ok(!chatShell.includes('long-body-collapse'), '单 Agent 与工作流不传终稿自动展开开关')
  // 一句话只在共享卡片上按有没有结论字段分支：没有字段时仍走原来的正文
  assert.match(card, /memberAnswerView/, '收口后的一句话走共享卡片里的类型分支')
  assert.match(card, /is-settled-line/, '结论单独留在上面，展开不整段换成正文')
  assert.match(card, /is-prose-wrap/, '展开全文的换行只加在结论下面的正文')

  const conversationSrc = readSrc('src/components/runtime/ma/maRoundConversation.ts')
  assert.ok(!conversationSrc.includes("|| '方案主'"), '协调人标题不再回落到角色词')
  // 过渡条件是给方案投影让路的补丁：拆成按段组合后必须删掉，改为方案段自身准入
  assert.ok(!chatShell.includes('schemeGap'), '对话页不再用 schemeGap 擦掉旧卡填空拍')
  assert.ok(!flow.includes('hideLegacyRunCards'), '调试页不再用 hideLegacyRunCards 藏旧卡')
  assert.ok(!readSrc('src/components/runtime/ma/maRunView.ts').includes('hideLegacyRunCards'),
    '过渡条件不再留在视图模型里')
  // 方案段准入仍只认名单 / 方案身份 / 带 planId 的步骤，单 Agent 与工作流不被吞
  assert.match(conversationSrc, /kind === 'scheme' \|\| kind === 'scheme-main'/)
  assert.match(conversationSrc, /block\.step && block\.step\.planId/)
})

test('收口后默认一句话，询问和流式仍是正文', () => {
  const plan = threeMemberPlan()
  const blocks = roundBlocks()
  const design = blocks.find((item) => item.kind === 'assistant' && item.participantName === '游戏玩法设计')
  assert.ok(design)
  design.conclusion = '已写好 3×3 与轮流落子的玩法'
  const implement = blocks.find((item) => item.kind === 'assistant' && item.participantName === '游戏实现')
  assert.ok(implement)
  implement.conclusion = '已写出可运行的井字棋页面'

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member')
  const ask = members.find((message) => message.title === '询问实现语言')
  const designCard = members.find((message) => message.title === '游戏玩法设计')
  const implCard = members.find((message) => message.title === '游戏实现')
  assert.ok(ask && designCard && implCard)
  assert.equal(ask.card.conclusion, undefined, '询问不挂结论字段')
  assert.equal(designCard.card.conclusion, '已写好 3×3 与轮流落子的玩法')
  assert.equal(implCard.card.conclusion, '已写出可运行的井字棋页面')
  assert.match(implCard.card.answer || '', /DOCTYPE html/, '全文仍留在正文里')

  const settled = memberAnswerView({
    answer: implCard.card.answer,
    conclusion: implCard.card.conclusion,
    pending: false,
    expanded: false
  })
  assert.equal(settled.mode, 'sentence')
  assert.equal(settled.text, '已写出可运行的井字棋页面')
  const opened = memberAnswerView({
    answer: implCard.card.answer,
    conclusion: implCard.card.conclusion,
    pending: false,
    expanded: true
  })
  assert.equal(opened.mode, 'full')
  assert.equal(opened.sentence, '已写出可运行的井字棋页面', '展开后结论那句还在')
  assert.equal(opened.text, opened.sentence, '展开不把结论整段换成正文')
  assert.match(opened.body, /DOCTYPE html/)
  const streaming = memberAnswerView({
    answer: '正在写页面',
    conclusion: '已写出可运行的井字棋页面',
    pending: true,
    expanded: false
  })
  assert.equal(streaming.mode, 'body', '流式过程仍出正文')
  assert.equal(streaming.sentence, '', '流式过程不出结论，避免上下两段')
  assert.equal(streaming.text, '正在写页面')
  const asking = memberAnswerView({
    answer: '希望用哪种语言实现？',
    conclusion: '不该出现的一句',
    pending: false,
    choice: { options: [{ id: 'html', label: 'HTML' }], reply: '' },
    expanded: false
  })
  assert.equal(asking.mode, 'body', '未答的询问不收成一句话')
  const chosen = memberAnswerView({
    answer: '希望用哪种语言实现？',
    pending: false,
    choice: { options: [{ id: 'html', label: 'HTML' }], reply: 'HTML/CSS/JavaScript 单页' },
    expanded: false
  })
  assert.equal(chosen.mode, 'body', '询问点完后没有结论字段，仍不是一句话')
  const single = memberAnswerView({
    answer: '单 Agent 的完整正文，不要收成一句。',
    pending: false,
    expanded: false
  })
  assert.equal(single.mode, 'body', '没有结论字段时单 Agent 仍输出完整正文')
  const clipped = memberAnswerView({
    answer: '正文第一句是总结。\n\n后面是完整稿。',
    conclusion: '',
    pending: false,
    expanded: false
  })
  assert.equal(clipped.mode, 'body')
  assert.match(clipped.text, /后面是完整稿/, '缺字段时不从正文截一句')
})

test('回放摘要里的结论不会被丢掉，默认只露这一句', () => {
  const body = '## 实现要点\n\n先画棋盘，再轮流落子。\n\n1. 落子\n2. 判胜负\n\n后面是完整源码'
  const turns = turnsFromEvents([
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做一局井字棋' },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-impl', name: '游戏实现', kind: 'agent', begin: true, depth: 1 })
    },
    {
      id: 3,
      sessionId: 9,
      seq: 3,
      eventType: 'assistant',
      summary: JSON.stringify({ memberConclusion: '已写出可运行的井字棋页面' }),
      contentText: body
    }
  ])
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  const conversation = buildMaRoundConversation({ turn: assistant, plan: threeMemberPlan() })
  assert.ok(conversation)
  const impl = conversation.messages.find((message) => message.kind === 'member' && message.title === '游戏实现')
  assert.ok(impl)
  assert.equal(impl.card.conclusion, '已写出可运行的井字棋页面')
  assert.match(impl.card.answer || '', /实现要点/)
  const settled = memberAnswerView({
    answer: impl.card.answer,
    conclusion: impl.card.conclusion,
    pending: false,
    expanded: false
  })
  assert.equal(settled.mode, 'sentence')
  assert.equal(settled.text, '已写出可运行的井字棋页面')
  assert.equal(settled.text.includes('1. 落子'), false, '默认区不再露出正文列表')
  assert.equal(settledExpandAction({
    answer: impl.card.answer,
    conclusion: impl.card.conclusion,
    pending: false,
    expanded: false
  }), 'expand')
  const opened = memberAnswerView({
    answer: impl.card.answer,
    conclusion: impl.card.conclusion,
    pending: false,
    expanded: true
  })
  assert.equal(opened.mode, 'full')
  assert.equal(opened.sentence, '已写出可运行的井字棋页面', '回放展开后平台句还在')
  assert.match(opened.body, /完整源码/)
  assert.equal(settledExpandAction({
    answer: impl.card.answer,
    conclusion: impl.card.conclusion,
    pending: false,
    expanded: true
  }), 'collapse')
})

test('有结论但正文为空时不出展开全文', () => {
  assert.equal(settledExpandAction({
    answer: '   ',
    conclusion: '上面就是可直接开工的规则稿',
    pending: false,
    expanded: false
  }), 'none')
  const view = memberAnswerView({
    answer: '',
    conclusion: '上面就是可直接开工的规则稿',
    pending: false,
    expanded: true
  })
  assert.equal(view.mode, 'sentence', '正文是空的，展开也不会改去切正文')
  assert.equal(view.body, '', '空正文不在结论下面再开一段')
  assert.equal(view.text, '上面就是可直接开工的规则稿')
})

test('检查默认行是平台拼的通过／不通过，不认走查结论', () => {
  const detail = '走查结论：不通过\n\n`src/game/board.ts` ~~不能运行~~ 没有发现平局分支'
  const turns = turnsFromEvents([
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '做一局井字棋' },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-check',
        name: '游戏体验检查',
        kind: 'agent',
        begin: true,
        depth: 1
      })
    },
    {
      id: 3,
      sessionId: 9,
      seq: 3,
      eventType: 'assistant',
      summary: JSON.stringify({ memberConclusion: '不通过：缺少平局判定' }),
      contentText: detail
    }
  ])
  const assistant = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistant)
  const plan = threeMemberPlan({
    members: [
      { key: 'game_ask_language', title: '询问实现语言', role: 'WORK' },
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_experience_check', title: '游戏体验检查', role: 'GATE' }
    ],
    cursor: { stepIndex: 3, currentKey: 'game_experience_check', round: 1, state: 'DONE' }
  })
  const conversation = buildMaRoundConversation({ turn: assistant!, plan })
  assert.ok(conversation)
  const check = conversation.messages.find((message) => message.title === '游戏体验检查')
  assert.ok(check)
  const settled = memberAnswerView({
    answer: check.card.answer,
    conclusion: check.card.conclusion,
    pending: false,
    expanded: false
  })
  assert.equal(settled.text, '不通过：缺少平局判定')
  assert.equal(settled.text.includes('走查结论'), false)
  assert.equal(settled.text.includes('不能运行'), false, '默认区不再露出正文碎片')
  const opened = memberAnswerView({
    answer: check.card.answer,
    conclusion: check.card.conclusion,
    pending: false,
    expanded: true
  })
  assert.equal(opened.sentence, '不通过：缺少平局判定', '展开后平台句还在，不用正文里的走查结论顶掉')
  assert.match(opened.body, /走查结论：不通过/)
  const passed = memberAnswerView({
    answer: '走查结论：通过\n\n棋盘、轮流和胜负都对得上。',
    conclusion: '通过：棋盘与胜负判定齐全',
    pending: false,
    expanded: true
  })
  assert.equal(passed.sentence, '通过：棋盘与胜负判定齐全')
  assert.match(passed.body, /走查结论：通过/)
  assert.equal(passed.text, passed.sentence)
})

test('补课的第二次终态不盖掉第一次的结论', () => {
  const turn = liveTurn('live-impl', 'streaming')
  appendParticipantBegin(turn, { id: 'impl', name: '游戏实现', kind: 'agent', begin: true })
  appendText(turn, 'assistant', '## 实现要点\n\n1. 落子', 'impl', '游戏实现')
  appendParticipantEnd(turn, {
    id: 'impl',
    name: '游戏实现',
    state: 'done',
    conclusion: '已写出可运行的井字棋页面'
  })
  appendRoute(turn, '未通过检查，交回游戏实现', 'impl', '游戏实现')
  appendText(turn, 'assistant', '补上平局判定。\n\n1. 平局时提示再来', 'impl', '游戏实现')
  appendParticipantEnd(turn, {
    id: 'impl',
    name: '游戏实现',
    state: 'done',
    conclusion: '已补上平局判定'
  })

  const assistants = turn.blocks.filter((block) => block.kind === 'assistant')
  assert.equal(assistants[0]?.conclusion, '已写出可运行的井字棋页面')
  assert.equal(assistants[1]?.conclusion, '已补上平局判定')
  const firstRoute = turn.blocks.find((block) => block.kind === 'route' && (block.text || '').includes('路由到'))
  assert.equal(firstRoute?.conclusion, '已写出可运行的井字棋页面', '第一次的 route 结论不能被补课盖掉')

  const conversation = buildMaRoundConversation({ turn, plan: threeMemberPlan() })
  assert.ok(conversation)
  const visits = conversation.messages.filter((message) => message.title === '游戏实现')
  assert.equal(visits.length, 2)
  assert.equal(visits[0].card.conclusion, '已写出可运行的井字棋页面')
  assert.equal(visits[1].card.conclusion, '已补上平局判定')
  const makeup = memberAnswerView({
    answer: visits[1].card.answer,
    conclusion: visits[1].card.conclusion,
    pending: false,
    expanded: false
  })
  assert.equal(makeup.mode, 'sentence')
  assert.equal(makeup.text, '已补上平局判定')
  assert.equal(makeup.text.includes('1. 平局'), false)
})

test('后一次终态先于正文到达时，结论不写到更早一次的正文上', () => {
  /*
   * 同一位多次上场共用参与者 id。终态帧经常先于这次正文进块，
   * 按 id 或名字去找最后一段同名正文，会把后一次的结论盖到前一次的卡上。
   * 锁：边界之后还没有正文时，更早那次的正文保持原样；正文到达后只带走这次的结论。
   */
  const turn = liveTurn('live-impl', 'streaming')
  appendParticipantBegin(turn, { id: 'impl', name: '游戏实现', kind: 'agent', begin: true })
  appendText(turn, 'assistant', '第一次只说明了还没拿到材料', 'impl', '游戏实现')
  appendRoute(turn, '本轮计划 2/2 · 游戏实现（game_implement）', 'impl', '游戏实现')
  appendParticipantEnd(turn, {
    id: 'impl',
    name: '游戏实现',
    state: 'done',
    conclusion: '后一次：材料仍未到'
  })

  const before = turn.blocks.filter((block) => block.kind === 'assistant')
  assert.equal(before.length, 1)
  assert.equal(before[0]?.conclusion, undefined, '正文还没到时，不能把后一次结论写到前一次正文上')

  appendText(turn, 'assistant', '第二次核对了补上的内容', 'impl', '游戏实现')
  const assistants = turn.blocks.filter((block) => block.kind === 'assistant')
  assert.equal(assistants[0]?.conclusion, undefined)
  assert.equal(assistants[1]?.conclusion, '后一次：材料仍未到')

  const conversation = buildMaRoundConversation({ turn, plan: threeMemberPlan() })
  assert.ok(conversation)
  const visits = conversation.messages.filter((message) => message.title === '游戏实现')
  assert.equal(visits.length, 2)
  assert.equal(visits[0].card.conclusion, undefined)
  assert.equal(visits[1].card.conclusion, '后一次：材料仍未到')
})

test('回放里终态事件先于这次正文时，结论仍落在这次上场', () => {
  const turns = turnsFromEvents([
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '继续做' },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-impl', name: '游戏实现', kind: 'agent', begin: true, depth: 1 })
    },
    { id: 3, sessionId: 9, seq: 3, eventType: 'assistant', contentText: '第一次只说明了还没拿到材料' },
    { id: 4, sessionId: 9, seq: 4, eventType: 'route', contentText: '本轮计划 2/2 · 游戏实现（game_implement）' },
    {
      id: 5,
      sessionId: 9,
      seq: 5,
      eventType: 'participant',
      contentText: JSON.stringify({
        id: 'p-impl',
        name: '游戏实现',
        begin: false,
        state: 'done',
        conclusion: '后一次：材料仍未到'
      })
    },
    { id: 6, sessionId: 9, seq: 6, eventType: 'assistant', contentText: '第二次核对了补上的内容' }
  ])
  const assistant = turns.find((item) => item.role === 'assistant')
  assert.ok(assistant)
  const bodies = assistant.blocks.filter((block) => block.kind === 'assistant')
  assert.equal(bodies[0]?.conclusion, undefined)
  assert.equal(bodies[1]?.conclusion, '后一次：材料仍未到')
  const conversation = buildMaRoundConversation({ turn: assistant, plan: threeMemberPlan() })
  assert.ok(conversation)
  const visits = conversation.messages.filter((message) => message.title === '游戏实现')
  assert.equal(visits.length, 2)
  assert.equal(visits[0].card.conclusion, undefined)
  assert.equal(visits[1].card.conclusion, '后一次：材料仍未到')
})

test('需用户确认时不被通过／不通过盖住', () => {
  const asking = memberAnswerView({
    answer: '再来一局是重开还是撤销？',
    conclusion: '不通过：不该出现',
    pending: false,
    choice: { options: [{ id: 'restart', label: '重开一局' }], reply: '' },
    expanded: false
  })
  assert.equal(asking.mode, 'body')
  assert.match(asking.text, /再来一局/)
  assert.equal(asking.text.includes('不通过：'), false)
})

test('从智能网关发出：入口卡独立成段，正文就是「交给{方案名}」，不产出思考折叠', () => {
  /*
   * 手点在对话页：用户直接发一句、没有指定方案，智能网关先判一次，再把话交给方案。
   * 入口段只负责那一句分发；方案头同一行在它下面，不再挂「由智能网关交来」。
   */
  const plan = threeMemberPlan({ planId: 'ma-9-1-game_team-2' })
  const turn = assistantTurn(roundBlocks())
  turn.entryParticipantId = 'gw-ma-3'
  turn.entryParticipantName = '智能网关'

  const segment = buildMaEntrySegment({ turn, plan })
  assert.ok(segment, '网关发出且有分发句时应出入口段')
  assert.equal(segment.card.title, '智能网关', '卡片署名用入口身份名')
  assert.deepEqual(segment.card.lines, ['交给游戏研发团队'], '正文只有这一句分发')
  assert.equal(segment.card.steps.length, 0, '入口段不产出思考折叠区')
  assert.equal(segment.card.answer, '', '入口段不再另起一段长回答')

  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  const first = conversation.messages[0]
  assert.equal(first.kind, 'handoff', '方案段第一句仍是方案头')
  assert.equal(first.title, '游戏研发团队', '方案头写自己的本名')
  assert.equal('entryFrom' in first.card, false, '方案头不再带「由智能网关交来」')
  assert.equal(first.card.answer, '先交给询问实现语言', '方案头只留自己的点名交接')
  assert.equal(conversation.messages[1].kind, 'member', '方案头之后就直接是第一位成员')

  // 刷新回放：同一份块再投影，入口段 key 稳定、正文不空
  const replay = buildMaEntrySegment({ turn, plan })
  assert.ok(replay)
  assert.equal(replay.key, segment.key, '入口段 key 按轮 key 稳定')
  assert.deepEqual(replay.card.lines, ['交给游戏研发团队'])
})

test('入口段只在网关发出时出现：方案自入口 / 直进方案 / 无分发句都没有', () => {
  const plan = threeMemberPlan({ planId: 'ma-9-1-game_team-2' })

  // 方案自己就是入口（MA 调试 / 虚拟根试跑 / 指定方案直进）：不硬补入口段
  const ownScheme = assistantTurn(roundBlocks())
  ownScheme.entryParticipantId = 'gw-ma-9'
  ownScheme.entryParticipantName = '游戏研发团队'
  assert.equal(buildMaEntrySegment({ turn: ownScheme, plan }), undefined,
    '入口身份与计划同属一个方案时不出入口段')

  // 没有网关身份帧（指定方案直进 / 旧会话）：同样不出入口段
  const direct = assistantTurn(roundBlocks())
  assert.equal(buildMaEntrySegment({ turn: direct, plan }), undefined, '没有 gw-* 身份不出入口段')

  // 有网关身份、但分发句还没到：不先画一张空入口卡
  const waiting = assistantTurn([
    block({ kind: 'reasoning', text: '用户要做井字棋。', participantId: 'gw-ma-3', participantName: '智能网关' })
  ])
  waiting.entryParticipantId = 'gw-ma-3'
  waiting.entryParticipantName = '智能网关'
  assert.equal(buildMaEntrySegment({ turn: waiting, plan }), undefined,
    '分发句未到时返回 undefined，不画空卡')

  // 续作轮沿用原运行上下文，没有新的入口判定
  const continuation = assistantTurn(roundBlocks())
  continuation.continuation = true
  continuation.entryParticipantId = 'gw-ma-3'
  continuation.entryParticipantName = '智能网关'
  assert.equal(buildMaEntrySegment({ turn: continuation, plan }), undefined, '续作轮不出入口段')
})

test('行模型按段组合：用户行 → 入口段 → 方案段，单 Agent / 工作流不受影响', () => {
  const plan = threeMemberPlan({ planId: 'ma-9-1-game_team-2' })
  const gateway = assistantTurn(roundBlocks())
  gateway.entryParticipantId = 'gw-ma-3'
  gateway.entryParticipantName = '智能网关'
  const ask: ChatTurn = { key: 'u-1', role: 'user', text: '做个井字棋', blocks: [], phase: 'done', status: 'done', startTime: 0 }

  const rows = buildChatRows([ask, gateway])
  assert.equal(rows.length, 2, '用户轮永远有行')
  assert.equal(rows[0].turn.role, 'user')
  assert.ok(rows[1].entrySegment, '助手行带独立入口段')
  assert.ok(rows[1].schemeRound, '同一助手行同时带方案段')
  assert.deepEqual(rows[1].entrySegment!.card.lines, ['交给游戏研发团队'])

  // 只有入口身份、分发句还没到：入口段与方案段都不出（用户气泡已在上一行）
  const waiting = assistantTurn([
    block({ kind: 'reasoning', text: '用户要做井字棋。', participantId: 'gw-ma-3', participantName: '智能网关' })
  ])
  waiting.entryParticipantId = 'gw-ma-3'
  waiting.entryParticipantName = '智能网关'
  const waitingRow = buildChatRows([waiting])[0]
  assert.equal(waitingRow.entrySegment, undefined, '分发句未到时不画空入口卡')
  assert.equal(waitingRow.schemeRound, undefined, '方案身份未到时不硬造方案段')

  // 方案身份帧先到、计划名单还没到时：入口段先出；方案段建立但不出空白方案主卡，成员随后补
  const early = assistantTurn([
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' })
  ])
  early.entryParticipantId = 'gw-ma-3'
  early.entryParticipantName = '智能网关'
  const earlyRow = buildChatRows([early])[0]
  assert.ok(earlyRow.entrySegment, '分发句一到，入口段先出')
  assert.ok(earlyRow.schemeRound, '方案身份帧一到，方案段建立，计划到达后原位补')
  assert.equal(earlyRow.schemeRound!.messages.length, 0, '没有交接文案时不出空白方案主卡')

  // 纯单 Agent（无方案身份、无 gw 身份）：入口段与方案段都不出，计划流照旧
  const single = assistantTurn([
    block({
      kind: 'plan',
      text: '',
      plan: threeMemberPlan({
        planId: 'plan-1',
        members: [],
        steps: [{ seq: 1, title: '查天气', detail: '' }]
      })
    }),
    block({ kind: 'step', text: '', step: { seq: 1, title: '查天气', state: 'DONE', text: '' } })
  ])
  const singleRow = buildChatRows([single])[0]
  assert.equal(singleRow.entrySegment, undefined, '单 Agent 没有入口段')
  assert.equal(singleRow.schemeRound, undefined, '单 Agent 不被吞进方案段')
  assert.ok(singleRow.flow, '单 Agent 计划流仍按原样成段')
})

test('思考行的显示口径：有推理一直在；工具已到却没有推理时不留空框', () => {
  // 有推理：收口后也一直在（点开就是全文）
  assert.equal(showsThoughtToggle(true, false, false, false, true), true)
  assert.equal(showsThoughtToggle(true, false, false, true, true), true)
  // 还在第一拍（什么都没出来）：先摆上这一行
  assert.equal(showsThoughtToggle(false, true, true, false, false), true)
  // 工具已到、推理还没到：不出空框（打回 / 复检后的第二次上场最容易踩这个时间差）
  assert.equal(showsThoughtToggle(false, true, true, true, false), false)
  // 已经收口且全程没有推理：不留空行
  assert.equal(showsThoughtToggle(false, false, false, true, true), false)
})

test('动态补人：确认卡挂在方案主提议短句下，名单标出准备补上的人，计划不提前升版', () => {
  /*
   * 到了补人落定点：方案主只说明「准备补谁 + 这一版名单」，紧接着出确认卡。
   * 确认前不补人：计划仍两人、没有新人访次，短句里也不能写成已经补上。
   */
  const plan = twoMemberPlan()
  const noteId = 'p-0-root-main-check-ready-add-propose-2'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/2 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已交付第一版井字棋', participantName: '游戏实现' }),
    block({ kind: 'route', text: '路由后串行 2/2 · 质量守门人（game_check）', participantName: '质量守门人' }),
    block({ kind: 'assistant', text: '兼容性未验证，不通过', participantName: '质量守门人' }),
    block({
      kind: 'route',
      text: '现有名单补不上缺口，准备补上「兼容性验证」。确认后计划升到第 2 版。\n\n'
        + '**这一版准备采用的名单（第 2 版）**\n1. 游戏实现（已完成）\n2. 质量守门人（检查）\n'
        + '3. **兼容性验证（准备补上）**',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId
    }),
    block({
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
        reply: '',
        waiting: true,
        eventId: 501
      }
    })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const note = conversation.messages.find((message) => message.card.answer.includes('这一版准备采用的名单'))
  assert.ok(note, '加人环节必须显示这一版准备采用的名单')
  assert.equal(note.kind, 'handoff', '它是方案主的话，不是新人已经上场的成员卡')
  assert.ok(note.card.answer.includes('（准备补上）'), '标出准备补上的人')
  assert.ok(!note.card.answer.includes('（已补上）'), '确认前不能写成已经补上')
  assert.deepEqual(note.choice?.options.map((option) => option.id), ['dynamic_add', 'dynamic_skip'],
    '确认卡紧跟在短句下，是两个可继续的选项')
  assert.equal(note.choice?.waiting, true)
  assert.ok(!conversation.messages.some((message) => message.kind === 'member'
    && message.title === '兼容性验证'), '确认前新人不上场，不画成员卡')
  assert.deepEqual(conversation.progress.map((step) => step.title), ['游戏实现', '质量守门人'],
    '顶部名单仍是第一版，不因为这次提议提前加上新人')
})

test('动态补人：重排路线小行挂在提议短句上，不挂开场方案头', () => {
  /*
   * 补人提议到达时，重排后的顺序只跟着那句「准备补上…」走：
   * 开场方案头仍只有第一轮规划条；提议短句自己那一小行按后端路线顺序画。
   */
  const plan = twoMemberPlan({
    replannedRoute: [
      { key: 'game_implement', title: '游戏实现', role: 'WORK' },
      { key: 'game_writer', title: '文稿起草', role: 'WORK' },
      { key: 'game_check', title: '质量守门人', role: 'GATE' }
    ],
    addedKeys: ['game_writer']
  })
  const noteId = 'ma-9-1-game_team-2-add-propose-2'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/2 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已交付第一版井字棋', participantName: '游戏实现' }),
    block({ kind: 'route', text: '路由后串行 2/2 · 质量守门人（game_check）', participantName: '质量守门人' }),
    block({ kind: 'assistant', text: '规则文本截断，不通过', participantName: '质量守门人' }),
    block({
      kind: 'route',
      text: '现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。\n\n'
        + '**这一版准备采用的名单（第 2 版）**\n'
        + '1. 游戏实现（已完成）\n2. **文稿起草（准备补上）**\n3. 质量守门人（检查）',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId
    }),
    block({
      kind: 'choice',
      text: '',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId,
      choice: {
        question: '是否补上「文稿起草」并继续？',
        options: [
          { id: 'dynamic_add', label: '补上「文稿起草」并继续' },
          { id: 'dynamic_skip', label: '不补' }
        ],
        reply: '',
        waiting: true,
        eventId: 501
      }
    })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const head = conversation.messages.find((message) => message.head === true)
  assert.ok(head)
  assert.equal(head.replannedProgress, undefined, '开场方案头不挂第二条规划条')
  const note = conversation.messages.find((message) => message.card.answer.includes('这一版准备采用的名单'))
  assert.ok(note, '提议短句仍在')
  assert.deepEqual(note.replannedProgress?.map((step) => step.title),
    ['游戏实现', '文稿起草', '质量守门人'], '重排路线挂在提议短句处，写文件的成员排在检查前面')
  assert.equal(conversation.messages.filter((message) => (message.replannedProgress?.length || 0) > 0).length, 1,
    '重排路线只在提议短句那一处出现一次')
  assert.deepEqual(conversation.progress.map((step) => step.title), ['游戏实现', '质量守门人'],
    '第一轮规划条仍只读开跑成员')
})

test('动态补人：确认后回执留在同一条短句上，名单标成已补上', () => {
  const plan = twoMemberPlan()
  const noteId = 'p-0-root-main-check-ready-add-propose-2'
  const noteText = '现有名单补不上缺口，准备补上「兼容性验证」。确认后计划升到第 2 版。\n\n'
    + '1. 游戏实现（已完成）\n2. 质量守门人（检查）\n3. **兼容性验证（准备补上）**'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/2 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已交付第一版井字棋', participantName: '游戏实现' }),
    block({
      kind: 'route',
      text: noteText,
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId
    }),
    block({
      kind: 'choice',
      text: '',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId,
      choice: {
        question: '是否补上「兼容性验证」并继续？',
        options: [],
        reply: '补上「兼容性验证」并继续',
        waiting: false,
        eventId: 501
      }
    })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const note = conversation.messages.find((message) => message.card.answer.includes('准备补上'))
  assert.ok(note)
  assert.ok(note.card.answer.includes('（已补上）'), '确认后名单标成已补上')
  assert.ok(!note.card.answer.includes('（准备补上）'))
  assert.equal(note.choice?.reply, '补上「兼容性验证」并继续', '回执留在同一条短句上')
})

test('确认补人之后不再按新计划依赖拼机械交接，真正的判定和复检句仍在', () => {
  /*
   * 回执已经说明下一位。新计划里文稿的前驱在补人之前就交付了，
   * 投影不能再补「前驱已完成，交给文稿」。后面方案主自己写下的交接，
   * 以及修复完成后的复检句，仍留在它们发生的那一拍。
   */
  const plan: TrialPlanView = {
    planId: 'ma-plan-add-resume',
    state: 'DONE',
    version: 2,
    summary: '计划共 3 步 · 已完成',
    dependencyDispatch: true,
    addedKeys: ['copy_draft'],
    members: [
      { key: 'play_design', title: '游戏玩法设计', role: 'WORK', dependsOn: [] },
      { key: 'copy_draft', title: '文稿起草', role: 'WORK', dependsOn: ['play_design'] },
      { key: 'play_check', title: '游戏体验检查', role: 'GATE', dependsOn: ['copy_draft'] }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '输出玩法' },
      { seq: 2, title: '文稿起草', detail: '起草说明' },
      { seq: 3, title: '游戏体验检查', detail: '验收' }
    ],
    stepStates: { play_design: 'DONE', copy_draft: 'DONE', play_check: 'DONE' },
    cursor: { stepIndex: 3, currentKey: 'play_check', round: 1, state: 'DONE' }
  }
  const noteId = 'ma-plan-add-resume-add-propose-2'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 测试方案', participantName: '测试方案', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/3 · 游戏玩法设计（play_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '玩法方案：3×3 棋盘', participantName: '游戏玩法设计' }),
    block({
      kind: 'route',
      text: '现有名单补不上缺口，准备补上「文稿起草」。\n\n1. 游戏玩法设计（准备补上）',
      participantName: '测试方案',
      participantKind: 'scheme-main',
      participantId: noteId
    }),
    block({
      kind: 'choice',
      text: '',
      participantName: '测试方案',
      participantKind: 'scheme-main',
      participantId: noteId,
      choice: {
        question: '是否补上「文稿起草」并继续？',
        options: [],
        reply: '补上「文稿起草」并继续',
        waiting: false,
        eventId: 880
      }
    }),
    block({ kind: 'route', text: '动态补人 2/3 · 文稿起草（copy_draft）', participantName: '文稿起草' }),
    block({ kind: 'assistant', text: '已写入规则说明', participantName: '文稿起草' }),
    block({
      kind: 'route',
      text: '无严重偏离，交给游戏体验检查',
      participantName: '测试方案',
      participantKind: 'scheme-main',
      participantId: 'p-main-judge'
    }),
    block({ kind: 'route', text: '本轮计划 3/3 · 游戏体验检查（play_check）', participantName: '游戏体验检查' }),
    block({ kind: 'assistant', text: '不通过：九项都未满足', participantName: '游戏体验检查' }),
    block({ kind: 'route', text: '未通过检查，交回文稿起草' }),
    block({ kind: 'assistant', text: '已按九项改完', participantName: '文稿起草' }),
    block({ kind: 'route', text: '修复完成，交给游戏体验检查复检' }),
    block({ kind: 'assistant', text: '通过：九项都已补齐', participantName: '游戏体验检查' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const answers = conversation.messages.map((message) => message.card.answer)
  const noteAt = answers.findIndex((text) => text.includes('（已补上）'))
  const draftAt = answers.indexOf('已写入规则说明')
  const judgeAt = answers.indexOf('无严重偏离，交给游戏体验检查')
  const failAt = answers.indexOf('不通过：九项都未满足')
  const backAt = answers.indexOf('未通过检查，交回文稿起草')
  const fixedAt = answers.indexOf('已按九项改完')
  const recheckAt = answers.indexOf('修复完成，交给游戏体验检查复检')
  const passAt = answers.indexOf('通过：九项都已补齐')
  assert.ok(noteAt >= 0 && draftAt > noteAt, '回执后面直接是文稿起草')
  assert.equal(answers.includes('游戏玩法设计已完成，交给文稿起草'), false,
    '确认之后不再按依赖拼机械交接')
  assert.ok(judgeAt > draftAt && failAt > judgeAt, '方案主后来的判定留在这次交付之后')
  assert.ok(backAt > failAt && fixedAt > backAt && recheckAt > fixedAt && passAt > recheckAt,
    '交回、复检句和后一次检查仍按发生顺序')
  assert.equal(answers.filter((text) => text === '修复完成，交给游戏体验检查复检').length, 1)
})

test('动态补人：拒绝后回执仍留在短句上，重新挂回的到顶询问落回被停住的成员', () => {
  const plan = twoMemberPlan()
  const noteId = 'p-0-root-main-check-ready-add-propose-2'
  const noteText = '现有名单补不上缺口，准备补上「兼容性验证」。确认后计划升到第 2 版。\n\n'
    + '1. 游戏实现（已完成）\n2. 质量守门人（检查）\n3. **兼容性验证（准备补上）**'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/2 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已交付第一版井字棋', participantName: '游戏实现' }),
    block({ kind: 'route', text: '路由后串行 2/2 · 质量守门人（game_check）', participantName: '质量守门人' }),
    block({ kind: 'assistant', text: '兼容性未验证，不通过', participantName: '质量守门人' }),
    block({
      kind: 'route',
      text: noteText,
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId
    }),
    block({
      kind: 'choice',
      text: '',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId,
      choice: {
        question: '是否补上「兼容性验证」并继续？',
        options: [],
        reply: '不补',
        waiting: false,
        eventId: 501
      }
    }),
    // 拒绝补人后重新挂回的到顶询问：同一个参与者 id，但问的是被停住的检查
    block({
      kind: 'choice',
      text: '',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId,
      choice: {
        question: '已交回 2 次（上限 2 次）仍未通过，是否让检查再判一次？',
        options: [
          { id: 'gate_recheck', label: '让检查再判一次' },
          { id: 'adjust', label: '我补充要求后再判' }
        ],
        reply: '',
        waiting: true,
        eventId: 502
      }
    })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const note = conversation.messages.find((message) => message.card.answer.includes('准备补上'))
  assert.ok(note)
  assert.equal(note.choice?.reply, '不补', '拒绝的回执仍留在确认卡那一条短句上')
  assert.ok(note.card.answer.includes('（未补上）'), '名单标成未补上，不改名单')
  const gate = conversation.messages.find((message) => message.kind === 'member'
    && message.title === '质量守门人')
  assert.ok(gate)
  assert.ok((gate.choice?.options?.length || 0) > 0, '到顶询问回到被停住的检查卡上，与现网一致')
  assert.equal(gate.choice?.waiting, true)
})

/**
 * 造一段「动态补人提议已落库、确认卡等在提议短句后面」的回放事件。
 *
 * <p>回放里确认卡的身份不是自己带的，是从最近一次身份切换借的。提议短句与确认卡之间
 * 可能插一条父方案归属帧（begin=false、无 state），确认卡就会借到父方案身份。
 *
 * @param borrowParent true 表示卡借到父方案身份（父方案归属帧插在短句与卡之间）
 * @param receipt      是否在确认卡之后追加一条点选回执
 * @return 按 seq 排列的回放事件
 */
function addProposeEvents(borrowParent: boolean, receipt = false): TrialEvent[] {
  const noteId = 'ma-9-1-game_team-2-add-propose-2'
  const parentId = 'p-0-root-game_team'
  const proposal = '现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。\n\n'
    + '**这一版准备采用的名单（第 2 版）**\n1. 游戏实现（已完成）\n2. 质量守门人（检查）\n'
    + '3. **文稿起草（准备补上）**'
  const events: TrialEvent[] = [
    { id: 1, sessionId: 9, seq: 1, eventType: 'user', contentText: '写一段井字棋规则' },
    {
      id: 2,
      sessionId: 9,
      seq: 2,
      eventType: 'participant',
      contentText: JSON.stringify({ id: parentId, name: '游戏研发团队', kind: 'scheme', begin: true, depth: 0 })
    },
    { id: 3, sessionId: 9, seq: 3, eventType: 'route', contentText: '路由到 游戏研发团队' },
    {
      id: 4,
      sessionId: 9,
      seq: 4,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-impl', name: '游戏实现', kind: 'agent', begin: true })
    },
    { id: 5, sessionId: 9, seq: 5, eventType: 'route', contentText: '本轮计划 1/2 · 游戏实现（game_implement）' },
    { id: 6, sessionId: 9, seq: 6, eventType: 'assistant', contentText: '已交付第一版井字棋' },
    {
      id: 7,
      sessionId: 9,
      seq: 7,
      eventType: 'participant',
      contentText: JSON.stringify({ id: 'p-check', name: '质量守门人', kind: 'agent', begin: true })
    },
    { id: 8, sessionId: 9, seq: 8, eventType: 'route', contentText: '本轮计划 2/2 · 质量守门人（game_check）' },
    { id: 9, sessionId: 9, seq: 9, eventType: 'assistant', contentText: '规则文本截断，不通过' },
    // 提议短句：方案主自己的参与者 id，代码生成时固定带 -add-propose-
    {
      id: 10,
      sessionId: 9,
      seq: 10,
      eventType: 'participant',
      contentText: JSON.stringify({ id: noteId, name: '游戏研发团队', kind: 'scheme-main', begin: true, depth: 0 })
    },
    { id: 11, sessionId: 9, seq: 11, eventType: 'route', contentText: proposal },
    // 纯归属切换：不建块，只把后面的思考与卡换到父方案名下
    ...(borrowParent
      ? [{
        id: 12,
        sessionId: 9,
        seq: 12,
        eventType: 'participant' as const,
        contentText: JSON.stringify({ id: parentId, name: '游戏研发团队', kind: 'scheme', begin: false, depth: 0 })
      }]
      : []),
    { id: 13, sessionId: 9, seq: 13, eventType: 'reasoning', contentText: '检查打回到顶，补一位文稿起草' },
    {
      id: 14,
      sessionId: 9,
      seq: 14,
      eventType: 'participant',
      contentText: JSON.stringify({ id: noteId, name: '游戏研发团队', kind: 'scheme-main', begin: false, state: 'done' })
    },
    {
      id: 15,
      sessionId: 9,
      seq: 15,
      eventType: 'choice',
      summary: '是否补上「文稿起草」并继续？',
      contentText: JSON.stringify({
        question: '是否补上「文稿起草」并继续？',
        options: [
          { id: 'dynamic_add', label: '补上「文稿起草」并继续' },
          { id: 'dynamic_skip', label: '不补' }
        ],
        waiting: true
      })
    }
  ]
  if (receipt) {
    events.push({
      id: 16,
      sessionId: 9,
      seq: 16,
      eventType: 'choice',
      summary: '是否补上「文稿起草」并继续？',
      contentText: JSON.stringify({
        question: '是否补上「文稿起草」并继续？',
        options: [],
        eventId: 15,
        reply: '补上「文稿起草」并继续'
      })
    })
  }
  return events
}

test('动态补人：确认卡借到父方案身份时，刷新回放仍挂回提议短句，不丢卡', () => {
  /*
   * 提议短句与确认卡之间插了一条父方案归属帧：回放里卡借到的是父方案，
   * 既不是成员访次，也不是短句自己那个 id。投影必须认回提议短句，
   * 否则事件在、页面没有卡。
   */
  const plan = twoMemberPlan()
  const turn = turnsFromEvents(addProposeEvents(true)).find((item) => item.role === 'assistant')
  assert.ok(turn)
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  const note = conversation.messages.find((message) => message.card.answer.includes('这一版准备采用的名单'))
  assert.ok(note, '提议短句仍在')
  assert.equal(note.kind, 'handoff', '它是方案主的话，不是成员卡')
  assert.deepEqual(note.choice?.options.map((option) => option.id), ['dynamic_add', 'dynamic_skip'],
    '确认卡挂回提议短句后面')
  assert.equal(note.choice?.waiting, true)
  assert.ok(!conversation.messages.some((message) => message.kind === 'member'
    && message.title === '文稿起草'), '确认前新人不上场')
  assert.deepEqual(conversation.progress.map((step) => step.title), ['游戏实现', '质量守门人'],
    '顶部名单仍是第一版')
})

test('动态补人：卡借到短句自己身份时位置不变，回执不多出一张', () => {
  const plan = twoMemberPlan()
  const turn = turnsFromEvents(addProposeEvents(false, true)).find((item) => item.role === 'assistant')
  assert.ok(turn)
  const conversation = buildMaRoundConversation({ turn, plan })
  assert.ok(conversation)
  const note = conversation.messages.find((message) => message.card.answer.includes('这一版准备采用的名单'))
  assert.ok(note)
  assert.equal(note.choice?.reply, '补上「文稿起草」并继续', '回执留在同一条短句上')
  assert.ok(note.card.answer.includes('（已补上）'))
  assert.equal(conversation.messages.filter((message) => !!message.choice).length, 1,
    '确认卡与回执共一张，不重复')
})

test('动态补人：成员自己的到顶询问仍落成员卡，不串到提议短句', () => {
  /*
   * 提议短句还没有选项时，被停住的检查又来一张到顶询问：它有成员访次，
   * 第一步就命中成员卡，不能因为提议短句在附近就改挂过去。
   */
  const plan = twoMemberPlan()
  const noteId = 'ma-9-1-game_team-2-add-propose-2'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/2 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已交付第一版井字棋', participantName: '游戏实现' }),
    block({ kind: 'route', text: '本轮计划 2/2 · 质量守门人（game_check）', participantName: '质量守门人' }),
    block({ kind: 'assistant', text: '规则文本截断，不通过', participantName: '质量守门人' }),
    block({
      kind: 'route',
      text: '现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId
    }),
    // 到顶询问借到父方案身份（父方案归属帧在回放里不建块，只在后一块带出）
    block({
      kind: 'choice',
      text: '',
      participantName: '质量守门人',
      participantKind: 'agent',
      participantId: 'p-check',
      choice: {
        question: '已交回 2 次（上限 2 次）仍未通过，是否让检查再判一次？',
        options: [
          { id: 'gate_recheck', label: '让检查再判一次' },
          { id: 'adjust', label: '我补充要求后再判' }
        ],
        reply: '',
        waiting: true,
        eventId: 502
      }
    })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const note = conversation.messages.find((message) => message.card.answer.includes('准备补上'))
  assert.ok(note)
  assert.equal(note.choice, undefined, '提议短句不接成员自己的到顶询问')
  const gate = conversation.messages.find((message) => message.kind === 'member'
    && message.title === '质量守门人')
  assert.ok(gate)
  assert.equal(gate.choice?.waiting, true)
  assert.deepEqual(gate.choice?.options.map((option) => option.id), ['gate_recheck', 'adjust'])
})

test('动态补人：借到父方案身份的回执不另挂一张待选卡', () => {
  /*
   * 回执（无选项、带答复）不是待选卡：提议短句已经有确认卡时，
   * 再来一张借到父方案身份的回复帧，不能覆盖或另造一张卡。
   */
  const plan = twoMemberPlan()
  const noteId = 'ma-9-1-game_team-2-add-propose-2'
  const blocks: AssistantBlock[] = [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '本轮计划 1/2 · 游戏实现（game_implement）', participantName: '游戏实现' }),
    block({ kind: 'assistant', text: '已交付第一版井字棋', participantName: '游戏实现' }),
    block({
      kind: 'route',
      text: '现有名单补不上缺口，准备补上「文稿起草」。确认后计划升到第 2 版。',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId
    }),
    block({
      kind: 'choice',
      text: '',
      participantName: '游戏研发团队',
      participantKind: 'scheme-main',
      participantId: noteId,
      choice: {
        question: '是否补上「文稿起草」并继续？',
        options: [
          { id: 'dynamic_add', label: '补上「文稿起草」并继续' },
          { id: 'dynamic_skip', label: '不补' }
        ],
        reply: '',
        waiting: true,
        eventId: 501
      }
    }),
    // 借到父方案身份的回执帧：不认父方案为锚，也不新造一张卡
    block({
      kind: 'choice',
      text: '',
      participantName: '游戏研发团队',
      participantKind: 'scheme',
      participantId: 'p-0-root-game_team',
      choice: {
        question: '是否补上「文稿起草」并继续？',
        options: [],
        reply: '补上「文稿起草」并继续',
        waiting: false,
        eventId: 501
      }
    })
  ]

  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan })
  assert.ok(conversation)
  const cards = conversation.messages.filter((message) => !!message.choice)
  assert.equal(cards.length, 1, '只有提议短句那一张确认卡')
  assert.equal(cards[0].choice?.options.length, 2, '待选卡不被回执顶掉')
})


/**
 * 打回重做的两成员计划：玩法设计 → 玩法检查（闸门）。
 *
 * @return 计划视图
 */
function reworkPlan(): TrialPlanView {
  return {
    planId: 'ma-plan-rework',
    state: 'DONE',
    version: 1,
    summary: '计划共 2 步 · 已完成',
    members: [
      { key: 'game_design', title: '游戏玩法设计', role: 'WORK' },
      { key: 'design_check', title: '玩法检查', role: 'GATE' }
    ],
    steps: [
      { seq: 1, title: '游戏玩法设计', detail: '写玩法规则' },
      { seq: 2, title: '玩法检查', detail: '验收玩法规则' }
    ],
    cursor: { stepIndex: 2, currentKey: 'design_check', round: 1, state: 'DONE' }
  }
}

/** 打回之前的公共块：方案 → 设计 → 检查不通过 → 交回设计者。 */
function reworkPrefix(): AssistantBlock[] {
  return [
    block({ kind: 'route', text: '路由到 游戏研发团队', participantName: '游戏研发团队', participantKind: 'scheme' }),
    block({ kind: 'route', text: '路由后串行 1/2 · 游戏玩法设计（game_design）', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '玩法规则：三连即胜，无平局规则', participantName: '游戏玩法设计' }),
    block({ kind: 'route', text: '路由后串行 2/2 · 玩法检查（design_check）', participantName: '玩法检查' }),
    block({ kind: 'assistant', text: '不通过：缺少平局判定', participantName: '玩法检查' }),
    block({ kind: 'route', text: '未通过检查，交回游戏玩法设计', participantName: '游戏玩法设计' })
  ]
}

test('打回后返工内容还没到：不出只剩头像的空卡，交回句直接跟在检查后面', () => {
  /*
   * 手测现象：「未通过检查，交回游戏玩法设计」之后立刻多出一张只有头像和名字的卡，
   * 因为直播里交回句一到就先开了新访次，而返工正文还在路上（或被中断再没来）。
   * 现在按「这位成员真的有内容到达」才开新访次：没有内容就一张空卡都不出。
   */
  const conversation = buildMaRoundConversation({
    turn: assistantTurn(reworkPrefix()),
    plan: reworkPlan()
  })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title), ['游戏玩法设计', '玩法检查'],
    '返工内容没到就没有第二版成员卡，不能只剩头像')
  const handoff = conversation.messages.find((message) => message.card.answer === '未通过检查，交回游戏玩法设计')
  assert.ok(handoff, '交回句仍要在时间线上')
  // 空白交接（只有头像和「方案」标签）一律不出
  for (const message of conversation.messages.filter((item) => item.kind === 'handoff')) {
    assert.ok((message.card.answer || '').trim().length > 0, '交接卡必须有正文')
  }
})

test('打回后返工正文与思考到达：新卡带正文和「思考与工具执行过程」，不与交回句抢位', () => {
  /*
   * 同一份块在直播里是「交回句先到、返工正文后到」。新访次必须等正文 / 思考到达才建，
   * 建出来要能同时带正文和折叠；顺序仍是「检查 → 交回句 → 返工卡」。
   */
  const blocks: AssistantBlock[] = [
    ...reworkPrefix(),
    block({ kind: 'reasoning', text: '只补平局判定，三连规则不动。', participantName: '游戏玩法设计' }),
    block({ kind: 'assistant', text: '已补平局判定：棋盘填满即平局', participantName: '游戏玩法设计' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan: reworkPlan() })
  assert.ok(conversation)
  const members = conversation.messages.filter((message) => message.kind === 'member')
  assert.deepEqual(members.map((message) => message.title),
    ['游戏玩法设计', '玩法检查', '游戏玩法设计'], '返工是同一成员的第二次上场')
  const rework = members[2]
  assert.equal(rework.key, 'ma-member:ma-plan-rework:1:v2', '按访次区分消息')
  assert.match(rework.card.answer, /已补平局判定/, '返工正文要显示')
  assert.ok(rework.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('只补平局判定')), '返工思考进「思考与工具执行过程」')

  const order = conversation.messages.map((message) => message.card.answer || message.title)
  const checkAt = order.indexOf('玩法检查')
  const noteAt = order.indexOf('未通过检查，交回游戏玩法设计')
  const reworkAt = order.indexOf('已补平局判定：棋盘填满即平局')
  assert.ok(checkAt < noteAt && noteAt < reworkAt, '顺序是「检查 → 交回句 → 返工卡」')

  // 刷新回放读同一份块：切分与顺序完全一致
  const replay = buildMaRoundConversation({ turn: assistantTurn(blocks), plan: reworkPlan() })
  assert.ok(replay)
  assert.deepEqual(replay.messages.map((message) => message.key),
    conversation.messages.map((message) => message.key))
  assert.deepEqual(replay.messages.map((message) => message.card.steps.length),
    conversation.messages.map((message) => message.card.steps.length))
})

test('打回后返工只到思考、没有正文：折叠照样出现，也不补假正文', () => {
  /*
   * 思考先到、正文还没吐完就刷新：这一版已经有真实内容（思考），要显示折叠；
   * 正文没到就是空的，不编一段，也不因为没正文就退化成只剩头像。
   */
  const blocks: AssistantBlock[] = [
    ...reworkPrefix(),
    block({ kind: 'reasoning', text: '先复核棋盘填满的条件。', participantName: '游戏玩法设计' })
  ]
  const conversation = buildMaRoundConversation({ turn: assistantTurn(blocks), plan: reworkPlan() })
  assert.ok(conversation)
  const rework = conversation.messages.filter((message) => message.kind === 'member')[2]
  assert.ok(rework, '有思考就有这一版')
  assert.equal((rework.card.answer || '').trim(), '', '正文没到就保持空，不编造')
  assert.ok(rework.card.steps.some((step) => step.type === 'reasoning'
    && step.text.includes('棋盘填满')), '真实思考要放出折叠')
})
