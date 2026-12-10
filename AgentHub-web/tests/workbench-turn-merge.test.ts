/**
 * 收尾轮次合并单测。所属域：runtime（前端）。
 *
 * <p>这条逻辑直接决定「终答落地时整行会不会卸载重建」（行 key / 块 id 是否沿用），
 * 是纯数据口径，不需要 DOM / Vue 响应式即可覆盖。
 *
 * 运行：node --experimental-strip-types --test tests/workbench-turn-merge.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'

import { mergeTurnsAfterRun } from '../src/components/runtime/trialMerge.ts'
import type { ChatTurn } from '../src/types/runtime.ts'

/**
 * 造一个用户轮。
 * @param key 行 key
 * @param text 气泡正文
 */
function userTurn(key: string, text: string): ChatTurn {
  return { key, role: 'user', text, blocks: [], phase: 'done', status: 'done', startTime: 0 }
}

/**
 * 造一个助手轮。
 * @param key    行 key
 * @param blocks 块列表
 * @param extra  额外字段
 */
function assistantTurn(
  key: string,
  blocks: ChatTurn['blocks'] = [],
  extra: Partial<ChatTurn> = {}
): ChatTurn {
  return {
    key,
    role: 'assistant',
    text: '',
    blocks,
    phase: 'done',
    status: 'done',
    startTime: 0,
    ...extra
  }
}

test('收尾合并：沿用本地行 key，终答落地不卸载整行', () => {
  const local = [userTurn('wb-u-1', '问题'), assistantTurn('wb-a-1')]
  const fresh = [userTurn('u-10', '问题'), assistantTurn('e-11')]

  const merged = mergeTurnsAfterRun(local, fresh)

  assert.deepEqual(
    merged.map((turn) => turn.key),
    ['wb-u-1', 'wb-a-1']
  )
  // 内容仍以落库回放为准
  assert.equal(merged[0].text, '问题')
})

test('收尾合并：块序沿用本地，配对上的块沿用旧 id，只把内容换成回放的', () => {
  const local = [
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#b1', kind: 'reasoning', text: '想' },
      { id: 'wb-a-1#b2', kind: 'assistant', text: '答' }
    ])
  ]
  const fresh = [
    assistantTurn('e-11', [
      { id: 'e-11#b1', kind: 'reasoning', text: '想更久' },
      { id: 'e-11#b2', kind: 'tool', text: '调用' },
      { id: 'e-11#b3', kind: 'assistant', text: '答完整' }
    ])
  ]

  const merged = mergeTurnsAfterRun(local, fresh)

  // 本地已有顺序不动：推理 → 正文；回放多出来的工具块按落库相邻关系补在它前面（推理之后）
  assert.deepEqual(
    merged[0].blocks.map((block) => block.kind),
    ['reasoning', 'tool', 'assistant']
  )
  assert.equal(merged[0].blocks[0].id, 'wb-a-1#b1', '配对上的块沿用作旧 id')
  assert.equal(merged[0].blocks[2].id, 'wb-a-1#b2', '配对上的块沿用作旧 id')
  assert.equal(merged[0].blocks[2].text, '答完整', '内容一律以回放为准')
  assert.equal(merged[0].blockSeq, 3, '自增序号不得小于已有块数')
})

test('收尾合并：落库把工作流写在后、流式已把它画在前——合并后位置不换', () => {
  // 流式：决策 → 工作流路由 → 工作流卡 → 方案路由 → 子专家正文
  const local = [
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#d', kind: 'route', text: '路由决策\n已拆成 2 个问题，按序交给「企业综合台」「制度要点与报告」' },
      { id: 'wb-a-1#wf-route', kind: 'route', text: '路由到 制度要点与报告（wf_report）' },
      {
        id: 'wb-a-1#wf',
        kind: 'workflow',
        text: '制度要点与报告',
        workflow: { name: '制度要点与报告', code: 'wf_report', status: 'RUNNING', answer: '', nodes: [] }
      },
      { id: 'wb-a-1#ma', kind: 'route', text: '路由到 企业综合台（enterprise）' },
      { id: 'wb-a-1#child', kind: 'route', text: '路由到 制度知识专家（policy），依据：查制度' }
    ])
  ]
  // 落库：分段顺序是方案在前，工作流事件写在方案分段之后
  const fresh = [
    assistantTurn('e-11', [
      { id: 'e-11#d', kind: 'route', text: '路由决策\n已拆成 2 个问题，按序交给「企业综合台」「制度要点与报告」' },
      { id: 'e-11#ma', kind: 'route', text: '路由到 企业综合台（enterprise）' },
      { id: 'e-11#child', kind: 'route', text: '路由到 制度知识专家（policy），依据：查制度' },
      { id: 'e-11#ans', kind: 'assistant', text: '制度要点：年假按工龄计算。' },
      { id: 'e-11#wf-route', kind: 'route', text: '路由到 制度要点与报告（wf_report）' },
      {
        id: 'e-11#wf',
        kind: 'workflow',
        text: '制度要点与报告',
        workflow: { name: '制度要点与报告', code: 'wf_report', status: 'SUCCESS', answer: '报告已产出。', nodes: [] }
      }
    ])
  ]

  const merged = mergeTurnsAfterRun(local, fresh)
  const blocks = merged[0].blocks
  const names = blocks.map((block) => `${block.kind}:${block.text.split('\n').slice(-1)[0]}`)

  // 工作流卡仍在方案之前（本地位置），内容已换成终态；回放多出来的子专家正文补在它对应的路由之后
  assert.deepEqual(
    blocks.map((block) => block.kind),
    ['route', 'route', 'workflow', 'route', 'route', 'assistant']
  )
  assert.equal(blocks[2].id, 'wb-a-1#wf', '工作流块沿用本地 id，不重建')
  assert.equal(blocks[2].workflow?.status, 'SUCCESS', '终态由回放补上')
  assert.equal(blocks[2].workflow?.answer, '报告已产出。')
  assert.equal(blocks[5].text, '制度要点：年假按工龄计算。', '多出来的正文按回放相邻关系补位')
  assert.equal(names.length, 6)
})

test('收尾合并：结构对不上时整表以回放为准，不做错配', () => {
  // 本地少了一轮（例如 SSE 丢过事件）：角色序列不一致
  const local = [userTurn('wb-u-1', '问题一')]
  const fresh = [userTurn('u-10', '问题一'), assistantTurn('e-11')]

  const merged = mergeTurnsAfterRun(local, fresh)

  assert.deepEqual(
    merged.map((turn) => turn.key),
    ['u-10', 'e-11'],
    '结构不一致时不能沿用本地 key'
  )
})

test('收尾合并：结构对不上时，直播里已画出的产物行不能被抹掉', () => {
  // 直播：一轮问答，两个并行成员各写了一个同名文件（已是两行产物）
  const local = [
    userTurn('wb-u-1', '帮我写周末市集方案'),
    assistantTurn('wb-a-1', [
      {
        id: 'wb-a-1#f1',
        kind: 'file',
        text: '',
        participantId: 'p-family',
        participantName: '家庭类文案写手',
        file: { fileName: '周末市集方案.md', size: 8300, downloadUrl: '/d1' }
      },
      {
        id: 'wb-a-1#f2',
        kind: 'file',
        text: '',
        participantId: 'p-biz',
        participantName: '招商类文案写手',
        file: { fileName: '周末市集方案.md', size: 10300, downloadUrl: '/d2' }
      }
    ])
  ]
  // 回放：角色序列错位（本地多出占位），且回放里漏了文件事件
  const fresh = [userTurn('u-10', '帮我写周末市集方案'), assistantTurn('e-11'), assistantTurn('e-12')]

  const merged = mergeTurnsAfterRun(local, fresh)
  const files = merged.flatMap((turn) => turn.blocks).filter((block) => block.kind === 'file')

  assert.equal(files.length, 2, '收口后两行产物都要在，不能先出后没')
  assert.deepEqual(
    files.map((block) => block.participantName).sort(),
    ['家庭类文案写手', '招商类文案写手'],
    '同名不同人的两份都要保留'
  )
})

test('收尾合并：补产物行按「短名 + 归属」去重，不重复堆行', () => {
  const fileBlock = {
    id: 'wb-a-1#f1',
    kind: 'file' as const,
    text: '',
    participantId: 'p-family',
    participantName: '家庭类文案写手',
    file: { fileName: '周末市集方案.md', size: 8300, downloadUrl: '/d1' }
  }
  const local = [userTurn('wb-u-1', '问题'), assistantTurn('wb-a-1', [fileBlock])]
  // 回放里已经有同一份（换了 id），行 key 仍按本地复用
  const fresh = [
    userTurn('u-10', '问题'),
    assistantTurn('e-11', [{ ...fileBlock, id: 'e-11#f1' }])
  ]

  const merged = mergeTurnsAfterRun(local, fresh)
  const assistant = merged.find((turn) => turn.role === 'assistant')
  const files = (assistant?.blocks || []).filter((block) => block.kind === 'file')

  assert.equal(files.length, 1, '同一人同一路径只算一份')
})

test('收尾合并：本地独有语义（入口身份 / 续作 / 待批）不丢', () => {
  const local = [
    assistantTurn('wb-a-1', [], {
      entryParticipantId: 'gw-1',
      continuation: true,
      planPending: true,
      planId: 'p-1'
    })
  ]
  const fresh = [assistantTurn('e-11')]

  const merged = mergeTurnsAfterRun(local, fresh)

  assert.equal(merged[0].entryParticipantId, 'gw-1')
  assert.equal(merged[0].continuation, true)
  assert.equal(merged[0].planPending, true)
  assert.equal(merged[0].planId, 'p-1')
})

test('收尾合并：回放已经带上的身份盖过本地旧戳', () => {
  const local = [
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#b1', kind: 'assistant', text: '半截', participantId: 'p-old', participantName: '智能助手' }
    ])
  ]
  const fresh = [
    assistantTurn('e-11', [
      { id: 'e-11#b1', kind: 'assistant', text: '### 文稿起草\n正文', participantId: 'p-draft', participantName: '文稿起草' }
    ])
  ]

  const merged = mergeTurnsAfterRun(local, fresh)

  assert.equal(merged[0].blocks[0].id, 'wb-a-1#b1')
  assert.equal(merged[0].blocks[0].participantId, 'p-draft')
  assert.equal(merged[0].blocks[0].participantName, '文稿起草')
})

test('收尾合并：直播里已有的停等选项留在当前访次之后，不被补插到更早的检查卡后面', () => {
  const check = (id: string, text: string) => ({
    id, kind: 'assistant' as const, text, participantId: 'p-check', participantName: '游戏体验检查'
  })
  const design = (id: string, text: string) => ({
    id, kind: 'assistant' as const, text, participantId: 'p-design', participantName: '游戏玩法设计'
  })
  const handoff = (id: string, text: string) => ({
    id, kind: 'route' as const, text, participantId: 'p-main', participantName: '游戏研发团队'
  })
  const waitingChoice = (id: string) => ({
    id,
    kind: 'choice' as const,
    text: '',
    participantId: 'p-check',
    participantName: '游戏体验检查',
    choice: {
      question: '检查仍未通过，是否交回玩法设计继续修？',
      options: [{ id: 'fix', label: '交回玩法设计继续修' }],
      waiting: true
    }
  })
  // 直播：初次上场 → 检查不通过 → 交回后那一版 → 复检 → 当场推来的停等选项
  const local = [userTurn('wb-u-1', '写一段井字棋规则'), assistantTurn('wb-a-1', [
    handoff('wb-a-1#r1', '先交给游戏玩法设计'),
    design('wb-a-1#d1', '第一版规则'),
    handoff('wb-a-1#r2', '未通过检查，交回游戏玩法设计'),
    design('wb-a-1#d2', '补齐缺口后的规则'),
    handoff('wb-a-1#r3', '修复完成，交给游戏体验检查复检'),
    check('wb-a-1#c1', '复检结论：不通过'),
    waitingChoice('wb-a-1#ch1')
  ])]
  // 回放：各访次都在，选项落在最后一次检查之后
  const fresh = [userTurn('u-10', '写一段井字棋规则'), assistantTurn('e-11', [
    handoff('e-11#r1', '先交给游戏玩法设计'),
    design('e-11#d1', '第一版规则'),
    handoff('e-11#r2', '未通过检查，交回游戏玩法设计'),
    design('e-11#d2', '补齐缺口后的规则'),
    handoff('e-11#r3', '修复完成，交给游戏体验检查复检'),
    check('e-11#c1', '复检结论：不通过'),
    waitingChoice('e-11#ch1')
  ])]

  const merged = mergeTurnsAfterRun(local, fresh)
  const blocks = merged.find((turn) => turn.role === 'assistant')?.blocks || []

  assert.equal(blocks.filter((block) => block.kind === 'choice').length, 1, '选项只能有一张')
  assert.equal(blocks[blocks.length - 1].kind, 'choice', '选项必须仍在最后一次检查之后，不能挪到旧检查卡后面')
  assert.deepEqual(
    blocks.filter((block) => block.kind === 'assistant').map((block) => block.text),
    ['第一版规则', '补齐缺口后的规则', '复检结论：不通过'],
    '两次设计访次与复检都要在位，顺序不变'
  )
})

test('收尾合并：回放缺前半段时，直播已有的选项也不会被拖到旧检查卡后面', () => {
  const design = { id: 'wb-a-1#d1', kind: 'assistant' as const, text: '补齐缺口后的规则',
    participantId: 'p-design', participantName: '游戏玩法设计' }
  const check = { id: 'wb-a-1#c1', kind: 'assistant' as const, text: '复检结论：不通过',
    participantId: 'p-check', participantName: '游戏体验检查' }
  const choice = {
    id: 'wb-a-1#ch1',
    kind: 'choice' as const,
    text: '',
    participantId: 'p-check',
    participantName: '游戏体验检查',
    choice: { question: '是否交回玩法设计继续修？', options: [{ id: 'fix', label: '交回' }], waiting: true }
  }
  const local = [userTurn('wb-u-1', '写一段井字棋规则'), assistantTurn('wb-a-1', [
    { id: 'wb-a-1#r1', kind: 'route' as const, text: '先交给游戏玩法设计' },
    design,
    check,
    choice
  ])]
  // 落库只留下最后一步（旧问题复现形状：前半段访次没写进事件）
  const fresh = [userTurn('u-10', '写一段井字棋规则'), assistantTurn('e-11', [
    { id: 'e-11#r1', kind: 'route' as const, text: '先交给游戏玩法设计' },
    { ...check, id: 'e-11#c1', text: '复检结论：不通过' },
    { ...choice, id: 'e-11#ch1' }
  ])]

  const merged = mergeTurnsAfterRun(local, fresh)
  const blocks = merged.find((turn) => turn.role === 'assistant')?.blocks || []

  assert.equal(blocks[blocks.length - 1].kind, 'choice',
    '选项仍在本地这一处，不会被补插到更早的检查正文后面')
  assert.equal(blocks.filter((block) => block.kind === 'choice').length, 1)
})

test('收尾合并：两侧都为空时安全返回空数组', () => {
  assert.deepEqual(mergeTurnsAfterRun([], []), [])
})
