/**
 * 评测域 API。所属域：eval。
 * <p>封装套件 / 跑批 / 对比 / 坏案回流 / 线上打分查看；无 SSE。
 */
import request from '@/utils/request'
import type { PageResult, Result } from '@/types'
import type {
  EvalBadCaseRow,
  EvalCaseRow,
  EvalCompareResp,
  EvalImportResult,
  EvalJson,
  EvalResultRow,
  EvalRunRow,
  EvalSuiteDetail,
  EvalSuiteRow,
  EvalOnlineScoreRow,
  EvalOnlineSummary
} from '@/types/eval'

/** 套件分页 */
export function pageEvalSuites(params: {
  current: number
  size: number
  keyword?: string
  enabled?: number
}) {
  return request.get<Result<PageResult<EvalSuiteRow>>>('/api/eval/suites', { params })
}

/** 套件详情（含当前版本 cases） */
export function getEvalSuite(id: number) {
  return request.get<Result<EvalSuiteDetail>>(`/api/eval/suites/${id}`)
}

/** 新建套件 */
export function createEvalSuite(data: {
  suiteKey: string
  name: string
  description?: string
  cases?: EvalCaseRow[]
}) {
  return request.post<Result<EvalSuiteDetail>>('/api/eval/suites', data)
}

/**
 * 更新套件元数据（名称/描述/默认配置/启停）；**不改 cases、不升版**。
 * <p>启停开关复用该接口：后端要求 name 必填，因此调用方需回传当前行名称。
 */
export function updateEvalSuite(
  id: number,
  data: {
    name: string
    description?: string
    defaultConfig?: EvalJson
    enabled?: number
  }
) {
  return request.put<Result<EvalSuiteDetail>>(`/api/eval/suites/${id}`, {
    name: data.name,
    description: data.description,
    default_config: data.defaultConfig,
    enabled: data.enabled
  })
}

/** 导入完整套件 JSON（升版） */
export function importEvalSuite(id: number, data: unknown) {
  return request.post<Result<EvalImportResult>>(`/api/eval/suites/${id}/import`, data)
}

/** 跑批分页 */
export function pageEvalRuns(params: {
  current: number
  size: number
  suiteId?: number
  agentId?: number
  status?: string
}) {
  return request.get<Result<PageResult<EvalRunRow>>>('/api/eval/runs', { params })
}

/**
 * 建跑。
 * <p>judgeModelInstanceId：本 run 的打分模型实例；不传或传 null 表示只跑规则门禁（关闭软评分）。
 * 后端字段名固定为 judge_model_instance_id（此处显式转换，避免与既有 camelCase 参数混淆）。
 * 一次跑批只执行与被测对象同类的用例。
 */
export function createEvalRun(data: {
  suiteId: number
  suiteVersion?: number
  targetType: string
  targetId: number
  agentId?: number
  judgeModelInstanceId?: number | null
  /** 同一条用例重复次数；不传则后端按 1 次运行 */
  repeatCount?: number
  configOverride?: Record<string, unknown>
}) {
  return request.post<Result<EvalRunRow>>('/api/eval/runs', {
    suiteId: data.suiteId,
    suiteVersion: data.suiteVersion,
    target_type: data.targetType,
    target_id: data.targetId,
    agentId: data.agentId,
    judge_model_instance_id: data.judgeModelInstanceId ?? null,
    repeat_count: data.repeatCount,
    configOverride: data.configOverride
  })
}

/**
 * 开跑。
 *
 * <p>后端是同步执行（串行跑完所有 case 才返回），一条跑批可能远超全局 15s 超时。
 * 沿用全局超时会让前端提前断开：按钮转圈结束、却又看到 PENDING 的「执行」按钮，
 * 而后端其实还在跑/已跑完，只能靠手动刷新才对上。这里单独放宽到 10 分钟。
 * 前端超时只做 UX；是否允许重复执行仍由后端 CAS 兜底。
 */
export function executeEvalRun(id: number) {
  return request.post<Result<EvalRunRow>>(`/api/eval/runs/${id}/execute`, {}, { timeout: 600000 })
}

/** 查跑批 */
export function getEvalRun(id: number) {
  return request.get<Result<EvalRunRow>>(`/api/eval/runs/${id}`)
}

/** 跑批结果分页 */
export function pageEvalRunResults(id: number, params: { current: number; size: number }) {
  return request.get<Result<PageResult<EvalResultRow>>>(`/api/eval/runs/${id}/results`, { params })
}

/** 报告 JSON */
export function getEvalReport(id: number) {
  return request.get<Result<unknown>>(`/api/eval/runs/${id}/report`)
}

/** 取消 */
export function cancelEvalRun(id: number) {
  return request.post<Result<EvalRunRow>>(`/api/eval/runs/${id}/cancel`)
}

/**
 * 对比两次跑批。不可比时 comparable=false，reason 说明原因。
 *
 * @param beforeRunId 改前跑批
 * @param afterRunId  改后跑批
 */
export function compareEvalRuns(beforeRunId: number, afterRunId: number) {
  return request.post<Result<EvalCompareResp>>('/api/eval/runs/compare', {
    before_run_id: beforeRunId,
    after_run_id: afterRunId
  })
}

/**
 * 坏案分页。
 * <p>kind：ALL（待补断言 + 规则失败）/ PENDING_ASSERT / FAIL。
 */
export function pageEvalBadCases(params: {
  current: number
  size: number
  kind?: string
  includeError?: boolean
}) {
  return request.get<Result<PageResult<EvalBadCaseRow>>>('/api/eval/results', { params })
}

/** 给待补断言的坏案补检查并升版；保存前该结果仍是待补断言 */
export function fillEvalAssertions(data: { resultId: number; assertions: unknown }) {
  return request.post<Result<EvalImportResult>>('/api/eval/results/assertions', {
    result_id: data.resultId,
    assertions: data.assertions
  })
}

/** 从 result 回流 */
export function promoteFromResult(
  suiteId: number,
  data: { resultId: number; caseKey?: string; title?: string; note?: string; force?: boolean }
) {
  return request.post<Result<EvalImportResult>>(`/api/eval/suites/${suiteId}/cases/from-result`, data)
}

/** 从观测摘要回流 */
export function promoteFromTrace(
  suiteId: number,
  data: {
    message: string
    finalAnswer?: string
    sessionId?: string
    traceId?: string
    caseKey?: string
    title?: string
    note?: string
  }
) {
  return request.post<Result<EvalImportResult>>(`/api/eval/suites/${suiteId}/cases/from-trace`, data)
}

/** 线上打分分页 */
export function pageEvalOnlineScores(params: {
  current: number
  size: number
  targetType?: string
  targetId?: number
  verdict?: string
}) {
  return request.get<Result<PageResult<EvalOnlineScoreRow>>>('/api/eval/online/scores', { params })
}

/** 按天或按周汇总已留下的线上打分 */
export function summarizeEvalOnline(params: {
  grain?: string
  from?: string
  to?: string
  targetType?: string
  targetId?: number
}) {
  return request.get<Result<EvalOnlineSummary>>('/api/eval/online/summary', { params })
}

/** 把线上失败的一轮留进回归用例；写入后仍是待补断言 */
export function promoteEvalOnline(scoreId: number, data: {
  suiteId: number
  caseKey?: string
  title?: string
  note?: string
}) {
  return request.post<Result<EvalImportResult>>(`/api/eval/online/scores/${scoreId}/promote`, {
    suiteId: data.suiteId,
    caseKey: data.caseKey,
    title: data.title,
    note: data.note
  })
}
