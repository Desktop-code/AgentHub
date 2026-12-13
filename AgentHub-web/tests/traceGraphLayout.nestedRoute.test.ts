/**
 * Trace 拓扑「嵌套编排 + 入口 judge」模板判定窄测（node:test，无浏览器）。
 * 所属域：前端 obs。
 *
 * 覆盖验收点（方案主串行上场不得画成并行）：
 * 1) 同一条 trace 里既有入口 `judge`、又有方案内部 `router-then-sequence` 时，
 *    取具体编排（串行），不能因为先遇到 `judge` 就整条 trace 按并行基线画；
 * 2) 只有 `judge` 一条 ROUTE 的真并行 trace，仍按并行组画，不得被改成串行；
 * 3) 显式 `ma.template` 仍然优先于名称兜底。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/traceGraphLayout.nestedRoute.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import {
  groupSiblingSpans,
  resolveTraceLayoutContext,
  resolveTraceTemplate
} from '../src/utils/traceGraphLayout.ts'
import type { ObsSpan } from '../src/types/obs.ts'

/** 造一个步骤；只填布局关心的字段 */
function span(patch: Partial<ObsSpan>): ObsSpan {
  return {
    id: 1,
    parentId: null,
    stepNo: '1',
    seq: 1,
    spanType: 'AGENT',
    name: 'agent',
    agentId: 201,
    agentName: '专家',
    status: 'OK',
    startTime: '2026-12-13 00:43:56',
    endTime: '2026-12-13 00:44:00',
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

/** 入口判路由 ROUTE：名称就是 judge，attrs 里没有模板 */
function judgeRoute(id: number, seq: number): ObsSpan {
  return span({ id, seq, stepNo: String(seq), spanType: 'ROUTE', name: 'judge', attrsJson: '{"brief":"路由到 某团队"}' })
}

/** 方案内部编排 ROUTE：名称点得出模板，attrs 里没有模板 */
function innerRoute(id: number, seq: number, name: string): ObsSpan {
  return span({ id, seq, stepNo: String(seq), spanType: 'ROUTE', name, attrsJson: '{"brief":"子专家等待用户回复"}' })
}

/** 同一个父 LLM 下先后上场的多个 AGENT（时间窗故意不重叠，模拟真实串行） */
function serialAgents(parentId: number, count: number, baseId: number): ObsSpan[] {
  return Array.from({ length: count }, (_, i) =>
    span({
      id: baseId + i,
      parentId,
      stepNo: `8.${i + 1}`,
      seq: 10 + i,
      spanType: 'AGENT',
      name: `成员${i + 1}`,
      // 每一段都比前一段晚，模拟「设计 → 检查 → 设计 → 检查」先后执行
      startTime: `2026-12-13 00:44:0${i}`,
      endTime: `2026-12-13 00:44:0${i + 1}`
    })
  )
}

test('入口 judge + 内部 router-then-sequence：整条 trace 取串行，不按 judge 并行基线', () => {
  const spans = [
    span({ id: 100, parentId: null, stepNo: '1', seq: 1, spanType: 'AGENT', name: '智能网关' }),
    judgeRoute(101, 2),
    innerRoute(102, 3, 'router-then-sequence'),
    span({ id: 103, parentId: 102, stepNo: '6', seq: 6, spanType: 'LLM', name: 'deepseek-flash' })
  ]
  assert.equal(resolveTraceTemplate(spans), 'ROUTER_THEN_SEQUENCE')
  const ctx = resolveTraceLayoutContext(spans)
  assert.equal(ctx.agentParallel, false)

  // 同父兄弟里既有方案规划 LLM、又有四次上场：全部按执行序串链，不扇成并行组
  const siblings = [
    span({ id: 200, parentId: 103, stepNo: '7', seq: 7, spanType: 'LLM', name: 'deepseek-flash' }),
    ...serialAgents(103, 4, 201)
  ]
  const items = groupSiblingSpans(siblings, spans[3], ctx)
  assert.equal(items.length, 5)
  assert.ok(items.every((item) => item.kind === 'single'))
  assert.deepEqual(
    items.map((item) => (item.kind === 'single' ? item.span.id : -1)),
    [200, 201, 202, 203, 204]
  )
})

test('只有 judge 一条 ROUTE 的真并行 trace：仍按并行组画，不被改成串行', () => {
  const spans = [judgeRoute(1, 1), ...serialAgents(1, 3, 10)]
  assert.equal(resolveTraceLayoutContext(spans).agentParallel, true)
  const items = groupSiblingSpans(serialAgents(1, 3, 10), spans[0], resolveTraceLayoutContext(spans))
  assert.equal(items.length, 1)
  assert.equal(items[0].kind, 'parallel')
  if (items[0].kind === 'parallel') {
    assert.deepEqual(items[0].spans.map((item) => item.id), [10, 11, 12])
  }
})

test('显式 ma.template 优先于名称兜底', () => {
  const explicit = span({
    id: 2,
    seq: 5,
    stepNo: '5',
    spanType: 'ROUTE',
    name: 'router-then-sequence',
    attrsJson: JSON.stringify({ 'ma.template': 'FIXED_PARALLEL' })
  })
  assert.equal(resolveTraceTemplate([judgeRoute(1, 1), explicit]), 'FIXED_PARALLEL')
})
