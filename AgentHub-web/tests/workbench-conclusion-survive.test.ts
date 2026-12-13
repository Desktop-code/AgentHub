/**
 * 工作台「方案汇总出过就不许在收尾消失」的单测（node:test，无浏览器）。所属域：runtime（前端）。
 *
 * 覆盖：
 * 1) 没有「方案结论：X」标记：不把方案名下的 ### 正文猜成汇总结论；
 * 2) 有标记、正文是「### 作者」拼接稿：结论记录不靠标题把拼接稿收成汇总正文；
 * 3) 方案内部走 CONCAT（方案那段本身就是子专家拼接稿）：不假造结论块；
 * 4) 收尾合并时回放没有结论标记：收尾也按回放，不再补一张刷新后不存在的结论卡；
 * 5) 回放正文没有身份时保持匿名，不按出现顺序把本地身份借给另一张卡；
 * 6) 本地独有的正文 / 拼接稿不额外保留，收尾画面以刷新回放为准。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import type { AssistantBlock, ChatTurn } from '../src/types/runtime.ts'
import type { ProcessLane } from '../src/components/runtime/trialMessages.ts'
import {
  SUMMARY_REDISTRIBUTED_NOTE,
  buildParticipantFeed as projectParticipantFeed,
  visitParticipantCards
} from '../src/components/runtime/workbench/workbenchParticipantFeed.ts'

/** 断言仍按发生顺序看卡；嵌套之后专家在方案的 children 里，这里展开再对 */
function buildParticipantFeed(input: Parameters<typeof projectParticipantFeed>[0]) {
  return visitParticipantCards(projectParticipantFeed(input))
}
import { stampBeginLanes } from './stampBegin.ts'
import { mergeTurnsAfterRun } from '../src/components/runtime/trialMerge.ts'

/** 决策块：与后端 `RouterTexts.questionDecisionLine` 同形 */
const DECISION = '路由决策\n已拆成 2 个问题，按序交给「企业综合台」「制度要点与报告」'

/** 一位方案 + 它下面两位子专家；工作流那一路是第二问 */
const lanes: ProcessLane[] = [
  { kind: 'agent', title: '路由到 制度要点与报告', steps: [] },
  { kind: 'agent', title: '路由到 企业综合台', steps: [] },
  { kind: 'agent', title: '路由到 制度知识专家', steps: [] },
  { kind: 'agent', title: '路由到 报告撰写专家', steps: [] }
]

/** 一张工作流卡片（本文件只关心位置与正文，不校验节点细节） */
const workflowBlock: AssistantBlock = {
  kind: 'workflow',
  text: '',
  workflow: {
    name: '制度要点与报告',
    code: 'wf_report',
    status: 'SUCCESS',
    answer: '工作流报告已产出。',
    nodes: []
  }
}

function block(kind: AssistantBlock['kind'], text: string, participantName?: string): AssistantBlock {
  return participantName ? { kind, text, participantName } : { kind, text }
}

function feedOf(blocks: AssistantBlock[], streaming = false) {
  const targetTypeOf = (name: string) =>
    name === '企业综合台' ? 'MA' : name === '制度要点与报告' ? 'WORKFLOW' : 'AGENT'
  const isTopLevelOf = (name: string) => name === '企业综合台' || name === '制度要点与报告'
  return buildParticipantFeed({
    routeTexts: blocks.filter((item) => item.kind === 'route').map((item) => item.text),
    lanes: stampBeginLanes(lanes, targetTypeOf, isTopLevelOf),
    blocks,
    streaming,
    fallbackName: '企业综合台',
    entryName: '企业综合台',
    targetTypeOf: (name: string) =>
      name === '企业综合台' ? 'MA' : name === '制度要点与报告' ? 'WORKFLOW' : 'AGENT',
    isTopLevelOf: (name: string) => name === '企业综合台' || name === '制度要点与报告',
    expectEntry: true
  })
}

/**
 * 只比较块序 / 正文 / 归属：渲染 id 是前端态，不参与「收尾与刷新一致」判断。
 * @param blocks 块列表
 * @return 去掉 id 的深拷贝
 */
function stripIds(blocks: AssistantBlock[]): unknown {
  return blocks.map(({ id: _id, ...rest }) => rest)
}

const SUMMARY = '综合结论：制度要点为年假按工龄计算，报告已按骨架完成。'

/** 落库轮廓（本刀之前的旧形状）：没有「方案结论」标记，正文只有末尾一条拼接稿 */
const replayWithoutMark: AssistantBlock[] = [
  block('route', DECISION),
  block('route', '路由到 企业综合台（enterprise），依据：用户点名了该方案'),
  block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
  block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
  block('route', '路由到 制度要点与报告（wf_report），依据：用户要求按工作流跑一次'),
  workflowBlock,
  block('assistant', `### 企业综合台\n${SUMMARY}\n\n### 制度要点与报告\n工作流报告已产出。`)
]

/** 落库轮廓（本刀之后）：标记与汇总推理已落库，正文仍只在末尾拼接稿里 */
const replayWithMark: AssistantBlock[] = [
  block('route', DECISION),
  block('route', '路由到 企业综合台（enterprise），依据：用户点名了该方案'),
  block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
  block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
  block('route', '方案结论：企业综合台'),
  block('reasoning', '把两位子专家的结论合成一段总述'),
  block('route', '路由到 制度要点与报告（wf_report），依据：用户要求按工作流跑一次'),
  workflowBlock,
  block('assistant', `### 企业综合台\n${SUMMARY}\n\n### 制度要点与报告\n工作流报告已产出。`)
]

test('没有汇总标记时，不把方案名下的 ### 正文猜成结论卡', () => {
  const cards = feedOf(replayWithoutMark)
  assert.equal(cards.some((card) => card.kind === 'conclusion'), false)
})

test('有标记但正文是 ### 拼接稿：不把方案标题段收成汇总正文', () => {
  const cards = feedOf(replayWithMark)
  const conclusion = cards.find((card) => card.kind === 'conclusion')
  assert.ok(conclusion)
  assert.equal(conclusion!.answer, '')
  assert.equal(conclusion!.terminalNote, SUMMARY_REDISTRIBUTED_NOTE)
  assert.equal((conclusion!.terminalNote || '').includes(SUMMARY), false)
  // 汇总推理仍留在这条记录的折叠区
  assert.equal((conclusion!.steps || []).length > 0, true)
})

test('方案内部走 CONCAT：方案那段本身是子专家拼接稿，不假造结论', () => {
  const concatReplay: AssistantBlock[] = [
    block('route', DECISION),
    block('route', '路由到 企业综合台（enterprise），依据：用户点名了该方案'),
    block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
    block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
    block(
      'assistant',
      '### 企业综合台\n### 制度知识专家\n制度要点：年假按工龄\n### 报告撰写专家\n报告骨架已生成'
    )
  ]
  const cards = feedOf(concatReplay)
  assert.equal(cards.some((card) => card.kind === 'conclusion'), false)
})

test('收尾合并：回放没有结论标记时，收尾也按回放不造结论卡', () => {
  // 流式：方案分给两位子专家 + 真汇总（标记 + 推理 + 正文）
  const local = [
    block('route', DECISION),
    block('route', '路由到 企业综合台（enterprise），依据：用户点名了该方案'),
    block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
    block('assistant', '制度要点：年假按工龄计算。', '制度知识专家'),
    block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
    block('assistant', '报告骨架已生成。', '报告撰写专家'),
    block('route', '方案结论：企业综合台'),
    block('reasoning', '把两位子专家的结论合成一段总述'),
    block('assistant', SUMMARY),
    workflowBlock
  ]
  const merged = mergeTurnsAfterRun(
    [assistantTurn('wb-a-1', local)],
    [assistantTurn('e-11', replayWithoutMark)]
  )

  // 刷新回放没有标记，也就画不出结论卡；收尾不能多出一张刷新后消失的卡
  assert.deepEqual(stripIds(merged[0].blocks as AssistantBlock[]), stripIds(replayWithoutMark))
  const cards = feedOf(merged[0].blocks as AssistantBlock[])
  assert.equal(cards.some((card) => card.kind === 'conclusion'), false)
})

test('收尾合并：回放正文没有身份时保持匿名，不按顺序借用本地身份', () => {
  const local = [
    block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
    block('assistant', '制度要点：年假按工龄计算。', '制度知识专家'),
    block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
    block('assistant', '报告骨架已生成。', '报告撰写专家')
  ]
  // 回放：正文没有身份字段（落库事件只有 kind / text）
  const fresh = [
    block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
    block('assistant', '制度要点：年假按工龄计算。'),
    block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
    block('assistant', '报告骨架已生成。')
  ]
  const merged = mergeTurnsAfterRun([assistantTurn('wb-a-1', local)], [assistantTurn('e-11', fresh)])
  const blocks = merged[0].blocks as AssistantBlock[]

  assert.deepEqual(stripIds(blocks), stripIds(fresh), '块序、正文与匿名状态都按回放')
  const assistants = blocks.filter((item) => item.kind === 'assistant')
  assert.equal(assistants.length, 2)
  assert.ok(assistants.every((item) => !item.participantName), '回放没身份就保持匿名')
})

test('收尾合并：本地单段正文不与回放拼接稿重复出现', () => {
  const local = [
    block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
    block('assistant', '制度要点：年假按工龄计算。', '制度知识专家')
  ]
  const fresh = [
    block('route', '路由到 制度知识专家（policy），依据：查制度原文'),
    block('assistant', '### 制度知识专家\n制度要点：年假按工龄计算。\n\n### 报告撰写专家\n报告骨架已生成。')
  ]
  const merged = mergeTurnsAfterRun([assistantTurn('wb-a-1', local)], [assistantTurn('e-11', fresh)])
  const blocks = merged[0].blocks as AssistantBlock[]

  // 刷新只有回放这一条拼接稿；收尾不再把本地单段正文额外补进来
  assert.deepEqual(stripIds(blocks), stripIds(fresh))
  assert.equal(blocks.filter((item) => item.kind === 'assistant').length, 1)
  assert.ok(blocks.some((item) => (item.text || '').startsWith('### 制度知识专家')))
})

test('收尾合并：带小标题的本地报告正文不额外保留，以回放拼接稿为准', () => {
  const report = '## 一、制度依据\n年假按工龄计算\n\n## 二、报告骨架\n已完成'
  const local = [
    block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
    block('assistant', report, '报告撰写专家')
  ]
  const fresh = [
    block('route', '路由到 报告撰写专家（writer），依据：起草报告'),
    block('assistant', '### 制度知识专家\n制度要点：年假按工龄计算。\n\n### 报告撰写专家\n报告骨架已生成。')
  ]
  const merged = mergeTurnsAfterRun([assistantTurn('wb-a-1', local)], [assistantTurn('e-11', fresh)])
  const blocks = merged[0].blocks as AssistantBlock[]

  assert.deepEqual(stripIds(blocks), stripIds(fresh))
  assert.equal(blocks.some((item) => item.text === report), false, '刷新不画的本地报告不额外保留')
  assert.equal(blocks.filter((item) => item.kind === 'assistant').length, 1)
})

/** 造一个助手轮：本文件的合并用例只关心 blocks。 */
function assistantTurn(key: string, blocks: AssistantBlock[]): ChatTurn {
  return { key, role: 'assistant', text: '', blocks, phase: 'done', status: 'done', startTime: 0 }
}
