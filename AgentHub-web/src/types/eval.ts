/**
 * 评测域类型。所属域：eval。
 */

/** 宽松 JSON 节点 */
export type EvalJson = Record<string, unknown> | unknown[] | string | number | boolean | null

/** 被测对象类型 */
export type EvalTargetType = 'AGENT' | 'MA' | 'WORKFLOW'

/** 套件卡片 */
export interface EvalSuiteRow {
  id: number
  tenantId?: number
  suiteKey: string
  name: string
  description?: string
  currentVersion: number
  defaultConfig?: EvalJson
  enabled: number
  readOnly?: boolean
  updateTime?: string
}

/** 用例 */
export interface EvalCaseRow {
  id?: number
  caseKey: string
  title: string
  /** AGENT|MA|WORKFLOW */
  targetType?: string
  tags?: string[]
  enabled?: number
  sortOrder?: number
  input?: EvalJson
  expect?: EvalJson
  assertions?: EvalJson
  scoring?: EvalJson
}

export interface EvalSuiteDetail extends EvalSuiteRow {
  cases?: EvalCaseRow[]
}

/** 跑批 */
export interface EvalRunRow {
  id: number
  suiteId: number
  suiteVersion: number
  /** AGENT|MA|WORKFLOW */
  targetType?: string
  /** 被测对象主键 */
  targetId?: number | null
  agentId?: number | null
  status: string
  gatePassed?: number | null
  totalCases?: number
  /** 同一条用例重复次数；未指定为 1 */
  repeatCount?: number
  passed?: number
  failed?: number
  errored?: number
  skipped?: number
  openjudgeEnabled?: number
  /** 本 run 的打分模型实例 id；null 表示只跑规则门禁 */
  judgeModelInstanceId?: number | null
  reportPath?: string | null
  report?: EvalJson
  errorMessage?: string | null
  startedTime?: string
  finishedTime?: string
  createTime?: string
  agentSnapshotHash?: string | null
}

/** 单 case 结果 */
export interface EvalResultRow {
  id: number
  runId: number
  caseKey: string
  caseId?: number
  title?: string
  input?: EvalJson
  expect?: EvalJson
  verdict?: string | null
  /** ALWAYS_PASS / PARTIAL_PASS / NEVER_PASS / PENDING_ASSERT */
  repeatSummary?: string | null
  /** 每一次重复的判定、输入、实际输出和追踪 */
  repeats?: EvalJson
  rulePassed?: number | null
  openjudgeStatus?: string | null
  scores?: EvalJson
  artifactSummary?: EvalJson
  assertionDetails?: EvalJson
  sessionId?: string | null
  traceId?: string | null
  latencyMs?: number | null
  errorMessage?: string | null
  finishedTime?: string
}

/** 坏案行 */
export interface EvalBadCaseRow {
  resultId: number
  runId: number
  suiteId?: number
  suiteVersion?: number
  agentId?: number
  targetType?: string
  targetId?: number | null
  caseKey: string
  title?: string
  input?: EvalJson
  expect?: EvalJson
  verdict?: string
  rulePassed?: number | null
  openjudgeStatus?: string | null
  scores?: EvalJson
  assertionDetails?: EvalJson
  artifactSummary?: EvalJson
  sessionId?: string | null
  traceId?: string | null
  latencyMs?: number | null
  errorMessage?: string | null
  finishedTime?: string
  createTime?: string
}

/** 对比一侧 */
export interface EvalCompareSide {
  runId?: number
  resultId?: number
  verdict?: string | null
  input?: EvalJson
  expect?: EvalJson
  actual?: string | null
  sessionId?: string | null
  traceId?: string | null
  turns?: EvalJson
}

/** 一条按用例对齐的对比 */
export interface EvalCompareItem {
  caseKey: string
  title?: string
  targetType?: string
  targetId?: number | null
  change: string
  before?: EvalCompareSide
  after?: EvalCompareSide
}

/** 两次跑批对比结果 */
export interface EvalCompareResp {
  comparable: boolean
  reason?: string | null
  beforeRunId?: number
  afterRunId?: number
  suiteId?: number
  suiteVersion?: number
  targetType?: string
  targetId?: number | null
  extraFailCount?: number
  worseCount?: number
  fixedCount?: number
  sameCount?: number
  errorCount?: number
  items?: EvalCompareItem[]
}

export interface EvalImportResult {
  suiteId: number
  suiteKey: string
  previousVersion: number
  currentVersion: number
  caseCount: number
}

/** 一条线上打分 */
export interface EvalOnlineScoreRow {
  id: number
  sessionId?: number
  traceId?: string | null
  targetType?: string
  targetId?: number | null
  verdict?: string
  rulePassed?: number | null
  failReasons?: EvalJson
  checks?: EvalJson
  input?: EvalJson
  hasArtifact?: number | null
  latencyMs?: number | null
  llmCallCount?: number | null
  toolCallCount?: number | null
  errorMessage?: string | null
  finishedTime?: string
  createTime?: string
}

/** 线上打分时间桶 */
export interface EvalOnlineSummaryBucket {
  period: string
  total: number
  passed: number
  failed: number
  errored: number
  passRate: number
  avgLatencyMs?: number | null
  avgLlmCallCount?: number | null
  avgToolCallCount?: number | null
  failReasons?: Record<string, number>
}

/** 线上打分汇总 */
export interface EvalOnlineSummary {
  grain: string
  targetType?: string | null
  targetId?: number | null
  buckets?: EvalOnlineSummaryBucket[]
}
