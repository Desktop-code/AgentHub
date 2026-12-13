/**
 * 收尾轮次合并单测。所属域：runtime（前端）。
 *
 * <p>这一刀的口径：一轮跑完、页面还没刷新时，中栏的块、先后、挂在谁下面
 * 必须与随后整页刷新（纯回放）看到的一致。合并只沿用本地行 key / 前端语义，
 * 块序、正文、身份一律以落库回放为准；回放没有的直播块不额外保留，
 * 回放块没有身份时也不按出现顺序借用本地身份。
 *
 * <p>收尾对齐另有一条：回放里的用户提问比本地少（本地多一句在落库前失败的提问）
 * 也不整份跳过合并——那句话刷新画不出来，收尾画面同样不保留它，其余仍取回放。
 *
 * 运行：node --experimental-strip-types --test tests/workbench-turn-merge.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

import { alignTurnsAfterRun, mergeTurnsAfterRun } from '../src/components/runtime/trialMerge.ts'
import type { ChatTurn } from '../src/types/runtime.ts'

/** 前端工程根目录：收尾对齐的源码契约断言读同一份仓内文件。 */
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

/**
 * 只比较「块序 + 正文 + 归属」：行 key / 渲染 id / 自增序号都是前端态，不参与一致性判断。
 * @param turns 时间线
 * @return 去掉前端态的深拷贝
 */
function withoutIds(turns: ChatTurn[]): unknown {
  return turns.map((turn) => ({
    role: turn.role,
    blocks: turn.blocks.map(({ id: _id, ...rest }) => rest)
  }))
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

test('收尾合并：块序与归属按回放，跑完不刷新与刷新逐块一致（id 除外）', () => {
  const local = [
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#b1', kind: 'reasoning', text: '先想', participantName: '设计' },
      { id: 'wb-a-1#b2', kind: 'assistant', text: '旧正文', participantName: '设计' },
      { id: 'wb-a-1#b3', kind: 'route', text: '未通过检查，交回设计' },
      { id: 'wb-a-1#b4', kind: 'assistant', text: '修复版', participantName: '设计' }
    ])
  ]
  const fresh = [
    assistantTurn('e-11', [
      { id: 'e-11#b1', kind: 'route', text: '未通过检查，交回设计' },
      { id: 'e-11#b2', kind: 'reasoning', text: '先想很久', participantName: '设计' },
      { id: 'e-11#b3', kind: 'assistant', text: '修复版最终', participantName: '设计' },
      { id: 'e-11#b4', kind: 'assistant', text: '旧正文最终', participantName: '设计' }
    ])
  ]

  const merged = mergeTurnsAfterRun(local, fresh)

  // 块序、正文、身份全部与纯回放一致；只有渲染 id 允许不同
  assert.deepEqual(withoutIds(merged), withoutIds(fresh))
  assert.deepEqual(
    merged[0].blocks.map((block) => block.kind),
    ['route', 'reasoning', 'assistant', 'assistant'],
    '直播当时的块序不再钉死，按回放排'
  )
  assert.equal(merged[0].blocks[1].text, '先想很久', '内容以回放为准')
})

test('收尾合并：落库把工作流写在后、流式已把它画在前——收尾按回放放在后面', () => {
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

  // 与刷新一致：工作流卡在子专家正文之后；内容已换成终态
  assert.deepEqual(
    blocks.map((block) => block.kind),
    ['route', 'route', 'route', 'assistant', 'route', 'workflow']
  )
  assert.equal(blocks[5].id, 'wb-a-1#wf', '同一工作流块仍沿用旧 id，少一次重建')
  assert.equal(blocks[5].workflow?.status, 'SUCCESS', '终态由回放补上')
  assert.equal(blocks[5].workflow?.answer, '报告已产出。')
  assert.equal(blocks[3].text, '制度要点：年假按工龄计算。')
})

test('收尾合并：回放没有的直播块不留在收尾画面里', () => {
  const local = [
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#d', kind: 'route', text: '路由到 A' },
      // 只在直播里出现过、还没落库的正文
      { id: 'wb-a-1#ans', kind: 'assistant', text: '直播里已经画出的半截正文' }
    ])
  ]
  const fresh = [
    assistantTurn('e-11', [
      { id: 'e-11#d', kind: 'route', text: '路由到 A' }
    ])
  ]

  const merged = mergeTurnsAfterRun(local, fresh)

  assert.deepEqual(withoutIds(merged), withoutIds(fresh), '收尾必须与刷新看到的一致')
  assert.equal(merged[0].blocks.length, 1)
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

test('收尾合并：结构对不上时不补本地独有的产物行，以刷新为准', () => {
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
  // 回放：角色序列错位（本地多出占位），且回放里还没有文件事件
  const fresh = [userTurn('u-10', '帮我写周末市集方案'), assistantTurn('e-11'), assistantTurn('e-12')]

  const merged = mergeTurnsAfterRun(local, fresh)
  const files = merged.flatMap((turn) => turn.blocks).filter((block) => block.kind === 'file')

  assert.equal(files.length, 0, '刷新画不出来的产物行，收尾也不额外保留')
  assert.deepEqual(withoutIds(merged), withoutIds(fresh))
})

test('收尾合并：回放块没有身份时不按出现顺序借用本地身份（选项卡 / 助手块）', () => {
  const localChoice = (id: string, name: string, reply: string) => ({
    id,
    kind: 'choice' as const,
    text: '',
    participantId: `p-${name}`,
    participantName: name,
    choice: { question: `${name} 问`, options: [{ id: '1', label: '确定' }], reply }
  })
  const local = [
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#r1', kind: 'route', text: '路由到 A' },
      { id: 'wb-a-1#a1', kind: 'assistant', text: 'A 的正文', participantName: 'A' },
      { id: 'wb-a-1#c1', kind: 'choice', text: '', participantName: 'A', choice: { question: 'A 问', options: [{ id: '1', label: '确定' }], reply: '已选 A' } },
      { id: 'wb-a-1#r2', kind: 'route', text: '路由到 B' },
      { id: 'wb-a-1#a2', kind: 'assistant', text: 'B 的正文', participantName: 'B' },
      localChoice('wb-a-1#c2', 'B', '已选 B')
    ])
  ]
  // 回放顺序与本地不同，且正文 / 选项卡都没有稳定身份（历史数据形状）
  const fresh = [
    assistantTurn('e-11', [
      { id: 'e-11#r1', kind: 'route', text: '路由到 A' },
      { id: 'e-11#a1', kind: 'assistant', text: 'A 的正文' },
      { id: 'e-11#r2', kind: 'route', text: '路由到 B' },
      { id: 'e-11#a2', kind: 'assistant', text: 'B 的正文' },
      { id: 'e-11#c2', kind: 'choice', text: '', choice: { question: 'B 问', options: [{ id: '1', label: '确定' }], reply: '已选 B' } },
      { id: 'e-11#c1', kind: 'choice', text: '', choice: { question: 'A 问', options: [{ id: '1', label: '确定' }], reply: '已选 A' } }
    ])
  ]

  const merged = mergeTurnsAfterRun(local, fresh)
  const blocks = merged[0].blocks

  assert.deepEqual(withoutIds(merged), withoutIds(fresh), '顺序与身份按回放，不能把本地身份按顺序贴过去')
  assert.deepEqual(
    blocks.filter((block) => block.kind === 'choice').map((block) => block.choice?.reply),
    ['已选 B', '已选 A'],
    '两张回执按回放自己的顺序与内容排'
  )
  assert.ok(
    blocks.filter((block) => block.kind === 'choice').every((block) => !block.participantName),
    '回放没身份就保持匿名，不能按出现顺序配到本地另一张卡上'
  )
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

  // 身份不同就不算同一块：不借旧 id，也不把旧身份贴上去
  assert.equal(merged[0].blocks[0].id, 'e-11#b1')
  assert.equal(merged[0].blocks[0].participantId, 'p-draft')
  assert.equal(merged[0].blocks[0].participantName, '文稿起草')
})

test('收尾合并：直播里已有的停等选项按回放留在当前访次之后', () => {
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

  assert.deepEqual(withoutIds(merged), withoutIds(fresh), '与刷新回放逐块一致')
  assert.equal(blocks.filter((block) => block.kind === 'choice').length, 1, '选项只能有一张')
  assert.equal(blocks[blocks.length - 1].kind, 'choice', '选项仍在最后一次检查之后')
  assert.deepEqual(
    blocks.filter((block) => block.kind === 'assistant').map((block) => block.text),
    ['第一版规则', '补齐缺口后的规则', '复检结论：不通过'],
    '两次设计访次与复检都要在位，顺序不变'
  )
})

test('收尾合并：回放缺前半段时只画回放有的块，不把本地独有访次补进来', () => {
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

  // 刷新只画得出回放这几块；收尾必须与之一致，本地独有的设计访次不额外保留
  assert.deepEqual(withoutIds(merged), withoutIds(fresh))
  assert.equal(blocks.filter((block) => block.kind === 'assistant').length, 1)
  assert.equal(blocks[blocks.length - 1].kind, 'choice')
  assert.equal(blocks.filter((block) => block.kind === 'choice').length, 1)
})

test('收尾合并：两侧都为空时安全返回空数组', () => {
  assert.deepEqual(mergeTurnsAfterRun([], []), [])
})

/* ------------------------------------------------------------------ *
 * 收尾对齐：回放里的用户提问比本地少（本地多一句在落库前失败的提问）
 * ------------------------------------------------------------------ */

test('收尾对齐：回放里的用户提问比本地少时不再跳过，块 / 先后 / 正文取回放', () => {
  // 本地：第一轮已落库；中间夹一句「落库前失败」的提问（库里没有 USER 事件），之后又成功问了一轮
  const local = [
    userTurn('wb-u-1', '第一问'),
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#b1', kind: 'route', text: '路由到 企业综合台' },
      { id: 'wb-a-1#b2', kind: 'assistant', text: '第一问的直播正文' }
    ]),
    userTurn('wb-u-lost', '这句在落库前失败'),
    {
      ...assistantTurn('wb-a-lost', [{ id: 'wb-a-lost#e1', kind: 'error', text: '发送失败' }]),
      status: 'error',
      phase: 'error'
    },
    userTurn('wb-u-3', '第二问'),
    assistantTurn('wb-a-3', [
      { id: 'wb-a-3#b1', kind: 'route', text: '路由到 企业综合台' },
      { id: 'wb-a-3#b2', kind: 'assistant', text: '第二问的直播半截正文' }
    ])
  ]
  // 回放：只含真正落库的两轮；块序、正文都是落库后的那一版
  const fresh = [
    userTurn('u-10', '第一问'),
    assistantTurn('e-11', [
      { id: 'e-11#b1', kind: 'route', text: '路由到 企业综合台' },
      { id: 'e-11#b2', kind: 'assistant', text: '第一问的落库正文' }
    ]),
    userTurn('u-12', '第二问'),
    assistantTurn('e-13', [
      { id: 'e-13#b1', kind: 'route', text: '路由到 企业综合台' },
      { id: 'e-13#b2', kind: 'assistant', text: '第二问的落库正文' }
    ])
  ]

  const merged = alignTurnsAfterRun(local, fresh, true)

  // 少一句用户提问也不再保留整份直播：角色序列对不上，整表取回放，与刷新逐块一致
  assert.deepEqual(withoutIds(merged), withoutIds(fresh), '收尾画面必须与刷新回放逐块一致')
  assert.deepEqual(merged.map((turn) => turn.key), fresh.map((turn) => turn.key), '不再停在直播投影上')
  assert.equal(merged.some((turn) => turn.text === '这句在落库前失败'), false, '没落库的气泡不保留')
  assert.equal(
    merged.some((turn) => turn.blocks.some((block) => block.kind === 'error')),
    false,
    '只在直播里出现的失败轮也不保留'
  )
})

test('收尾对齐：本地多出的是本轮提问、回放已有答复时，仍按回放的块与正文', () => {
  const local = [
    userTurn('wb-u-1', '第一问'),
    assistantTurn('wb-a-1', [{ id: 'wb-a-1#b1', kind: 'assistant', text: '第一问的直播正文' }]),
    userTurn('wb-u-2', '这一问没落库'),
    assistantTurn('wb-a-2', [
      { id: 'wb-a-2#r', kind: 'route', text: '路由到 企业综合台' },
      { id: 'wb-a-2#a', kind: 'assistant', text: '直播里已经画出的半截正文' }
    ])
  ]
  // 回放：这一轮只有助手侧落了库（USER 事件落后），答复正文比直播完整
  const fresh = [
    userTurn('u-10', '第一问'),
    assistantTurn('e-11', [{ id: 'e-11#b1', kind: 'assistant', text: '第一问的落库正文' }]),
    assistantTurn('e-12', [
      { id: 'e-12#r', kind: 'route', text: '路由到 企业综合台' },
      { id: 'e-12#a', kind: 'assistant', text: '落库后的完整正文' }
    ])
  ]

  const merged = alignTurnsAfterRun(local, fresh, true)
  const last = merged[merged.length - 1]

  assert.deepEqual(withoutIds(merged), withoutIds(fresh))
  assert.equal(merged.filter((turn) => turn.role === 'user').length, 1, '没落库的那句不进收尾画面')
  assert.equal(last.blocks[last.blocks.length - 1].text, '落库后的完整正文', '正文取回放')
})

test('收尾对齐：两边用户提问一样时，沿用本地行 key、块与正文取回放（与改前一致）', () => {
  const local = [
    userTurn('wb-u-1', '第一问'),
    assistantTurn('wb-a-1', [
      { id: 'wb-a-1#b1', kind: 'reasoning', text: '想' },
      { id: 'wb-a-1#b2', kind: 'assistant', text: '答' }
    ]),
    userTurn('wb-u-2', '第二问'),
    assistantTurn('wb-a-2', [{ id: 'wb-a-2#b1', kind: 'assistant', text: '半截' }])
  ]
  const fresh = [
    userTurn('u-10', '第一问'),
    assistantTurn('e-11', [{ id: 'e-11#b1', kind: 'assistant', text: '答完整' }]),
    userTurn('u-12', '第二问'),
    assistantTurn('e-13', [{ id: 'e-13#b1', kind: 'assistant', text: '完整' }])
  ]

  const merged = alignTurnsAfterRun(local, fresh, true)

  assert.deepEqual(
    merged.map((turn) => turn.key),
    ['wb-u-1', 'wb-a-1', 'wb-u-2', 'wb-a-2'],
    '提问数一样时仍按位置配对，沿用本地行 key'
  )
  assert.deepEqual(withoutIds(merged), withoutIds(fresh), '块与正文仍取回放')
})

test('点历史会话：整表用回放，即使本地提问更多也不沿用本地标识', () => {
  const local = [userTurn('wb-u-1', '本地'), assistantTurn('wb-a-1')]
  const fresh = [userTurn('u-10', '回放')]

  const merged = alignTurnsAfterRun(local, fresh, false)

  assert.deepEqual(merged.map((turn) => turn.key), ['u-10'])
  assert.equal(merged.length, 1)
})

test('收尾对齐：openHistory 不再因为回放少提问就整份跳过合并（源码契约）', () => {
  const chat = readSrc('src/components/runtime/workbench/useWorkbenchChat.ts')
  assert.equal(chat.includes('replayLostAsk'), false, '少提问不能成为跳过整份合并的开关')
  assert.match(
    chat,
    /turns\.value = alignTurnsAfterRun\(turns\.value, fresh, mergeKeys\)/,
    '收尾对齐与点历史会话都走同一个对齐入口'
  )
})
