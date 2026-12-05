/**
 * 本轮计划的「多路」投影工具。
 *
 * <p>所属域：runtime 前端展示层。只做纯计算，不依赖 Vue 组件，便于单测。
 * 约定：数组顺序只是名单排列；真正决定谁先跑的是 {@code dependsOn}。
 * 互不依赖的成员各占一条线，同一路里有依赖的人沿这条线向下串。
 */
import type { TrialPlanView } from '../../types/runtime'

/** 计划卡里的一步：既可能是新计划的成员，也可能是旧计划的纯 steps。 */
export interface PlanLaneStep {
  /** 计划内顺序号（仅用于列表排序，不代表执行先后） */
  seq: number
  title: string
  /** 角色：WORK=执行，GATE=检查 */
  role: string
  /** 方案主写给这一位的子任务 */
  task: string
  /** 前置成员 key；空数组表示可以立即开跑 */
  dependsOn: string[]
  /** 前置成员标题，用于计划卡上标注「等待谁」 */
  dependsOnTitles: string[]
  memberKey?: string
  /** 成员最近一次 STEP 状态；旧计划/旧事件可能没有 */
  state?: string
}

/** 一条并行线路：同一路内按依赖串行。 */
export interface PlanLane {
  /** 线路下标，从 0 开始；仅用于渲染 key 与「线路 n」提示 */
  index: number
  /** 稳定的渲染 key */
  key: string
  steps: PlanLaneStep[]
}

/**
 * 旧计划 / 单列记录：按原步骤顺序还原成一条线。
 *
 * <p>有 members 的旧计划仍读成员的角色 / 依赖（回放当时的角色与等待），但不画多路、
 * 不合并 stepStates；没有 members 的单 Agent P&E 计划继续只读 steps。
 *
 * @param plan 计划视图
 * @return 唯一的一条线路
 */
function singleLaneOf(plan: TrialPlanView): PlanLane {
  const steps = plan.steps || []
  const members = plan.members || []
  /*
   * 旧计划回放必须按当时落库的 steps 还原（标题 / 说明 / 顺序都不改写）；
   * 角色与等待只按成员名单的下标补回，刚好等价于改前的 roleBySeq / dependsBySeq。
   * 不把今天合并出的 stepStates 当成历史状态。
   */
  if (steps.length) {
    const titleOf = titleMapOf(members)
    const exists = new Set(members.map((member) => member.key))
    return {
      index: 0,
      key: 'lane-0',
      steps: steps.map((step, index) => {
        const member = members[index]
        const dependsOn = member?.dependsOn || []
        return {
          seq: step.seq,
          title: step.title,
          role: (member?.role || '').toUpperCase(),
          // 旧计划保留后端原说明，PlanCard 再按原规则拆结构行 / 任务行
          task: step.detail || '',
          dependsOn,
          dependsOnTitles: dependsOn
            .filter((key) => exists.has(key))
            .map((key) => titleOf.get(key) || key),
          state: undefined
        }
      })
    }
  }
  // 极端旧记录没有 steps：才用成员名单兜底，避免整卡空白
  return {
    index: 0,
    key: 'lane-0',
    steps: members.map((member) => ({
      ...toLaneStep(member, members, titleMapOf(members), plan),
      state: undefined
    }))
  }
}

/** @return 成员 key → 展示名 */
function titleMapOf(members: NonNullable<TrialPlanView['members']>): Map<string, string> {
  return new Map(members.map((member) => [member.key, member.title]))
}

/**
 * 分块门槛：这一层计划里是否有「真正」的并行支路。
 *
 * <p>「真有」＝至少两条线路各自还带着自己的后续成员：开跑时两件事互不影响，
 * 并且各自后面还有人在等它（如「玩法设计 → 游戏实现」与「文稿起草 → 文案审核」）。
 *
 * <p>为什么不能只看「起点数 ≥ 2」：名单上有好几个人、或 dependsOn 没写全时，
 * 一条先后链会被拆成 N 条各自只有一个人的线——那是一名接一名上场，不是并行，
 * 一律收成一段主轴；部分 dependsOn 缺失时也最多只有一条线带后续，同样不分块。
 * 宁可把真实单成员支路也保守收成主轴，也不把一条链画成多路、并留下空线路块。
 *
 * @param lanes 按 dependsOn 拆出的全部线路
 * @return true 表示可以按路分块
 */
function hasRealParallelBranches(lanes: PlanLane[]): boolean {
  return lanes.filter((lane) => lane.steps.length >= 2).length >= 2
}

/**
 * 把整份名单收成一段主轴（单列）。
 *
 * <p>只用于「没有真正并行支路」：一条先后链、或 dependsOn 没写全的假多路。
 * 成员按名单顺序排，角色 / 等待 / 状态照常标出，只是不套「线路 n」框，
 * 与实际「一位接一位上场」的派工一致。
 *
 * @param members 计划成员（名单顺序）
 * @param titleOf 成员 key → 展示名
 * @param plan    计划视图
 * @return 唯一的线路
 */
function mergedLaneOf(
  members: NonNullable<TrialPlanView['members']>,
  titleOf: Map<string, string>,
  plan: TrialPlanView
): PlanLane {
  return {
    index: 0,
    key: 'lane-0',
    steps: members.map((member) => toLaneStep(member, members, titleOf, plan))
  }
}

/**
 * 把计划拆成并排线路。
 *
 * <p>没有 members 的旧计划、或未开启依赖派工的计划只有一条线，调用方按原单列渲染即可。
 * 有 members 时：无依赖的成员各自起一条线；有依赖的成员并到第一个前置所在线。
 *
 * <p>门槛写死为「真正有并行支路」：算出来的线路里至少两条各自带后续成员才按路分块；
 * 否则整份名单收成一段主轴。计划卡（PlanCard）与中栏方案段（`laneMetaOf`）共用本函数，
 * 同一份计划在两边得到同一结论，不另写一套只给某一页用的算路结果。
 *
 * @param plan 计划视图
 * @return 线路列表；始终至少返回一条（计划为空时 steps 为空）
 */
export function planLanesOf(plan: TrialPlanView): PlanLane[] {
  const members = plan.members || []
  /*
   * 旧会话 / 未开启依赖派工的计划：历史记录就是一条队，回放必须按当时的单列还原，
   * 不能用今天的 dependsOn 把旧记录改画成多路。新计划由 dependencyDispatch 标记区分。
   */
  if (plan.dependencyDispatch !== true || !members.length) {
    return [singleLaneOf(plan)]
  }

  const titleOf = new Map(members.map((member) => [member.key, member.title]))
  const laneOf = new Map<string, number>()
  const lanes: PlanLane[] = []
  const stepsOfLane: PlanLaneStep[][] = []

  /** 新建一条线，并把成员挂到这条线上。 */
  const openLane = (member: (typeof members)[number]) => {
    const index = lanes.length
    lanes.push({ index, key: `lane-${index}`, steps: [] })
    stepsOfLane.push([])
    laneOf.set(member.key, index)
    stepsOfLane[index].push(toLaneStep(member, members, titleOf, plan))
  }

  // 第一遍：无依赖成员各自起一条线，数组顺序只影响线路先后，不影响开跑时机。
  members
    .filter((member) => !(member.dependsOn || []).length)
    .forEach(openLane)

  // 第二遍：有依赖成员并到第一个前置所在线。反复扫描以兼容前置排在其后的非法计划。
  let pending = members.filter((member) => (member.dependsOn || []).length > 0)
  let guard = 0
  while (pending.length && guard <= members.length) {
    guard += 1
    const next: typeof pending = []
    for (const member of pending) {
      const deps = member.dependsOn || []
      const laneIndex = deps.map((key) => laneOf.get(key)).find((value) => value !== undefined)
      if (laneIndex === undefined) {
        next.push(member)
        continue
      }
      laneOf.set(member.key, laneIndex)
      stepsOfLane[laneIndex].push(toLaneStep(member, members, titleOf, plan))
    }
    pending = next
  }

  // 前置不在本计划里的成员（脏数据）各自兜底一条线，保证不丢步骤。
  pending.forEach(openLane)

  // 同一路内按名单顺序排序；不要用这个顺序推断执行先后。
  lanes.forEach((lane, index) => {
    lane.steps = stepsOfLane[index].sort((left, right) => left.seq - right.seq)
  })
  /*
   * 只有真并行才按路分块。一条先后链（含 dependsOn 没写全、多人像多个起点）
   * 在依赖图上只剩一串单成员线，按门槛收成一段主轴：不套线路框、不留空块。
   * 计划卡与中栏共用本函数，因此「假多路」在两边同时收成单列，不是只藏中栏的块。
   */
  return hasRealParallelBranches(lanes) ? lanes : [mergedLaneOf(members, titleOf, plan)]
}

/**
 * 计划卡上实际显示的整体状态。
 *
 * <p>为什么不能只看 {@code plan.state}：并行派工收口后，成员的 STEP 已全部 DONE，
 * 但最后一条 PLAN 状态帧可能还没到 / 已被覆盖，卡片就会一直停在「执行中」。
 * 新计划只要全部成员都有自己的 DONE 状态，就按整轮已完成展示；旧计划仍读原状态，
 * 回放不改写历史。
 *
 * @param plan 计划视图
 * @return 计划状态；终态 / 待批准 / 旧计划保持原值
 */
export function planDisplayState(plan: TrialPlanView): string {
  const state = (plan.state || '').toUpperCase()
  // 已终态或待批准：直接按原状态展示，不用成员状态反推
  if (state === 'DONE' || state === 'FAILED' || state === 'CANCELLED'
    || state === 'REJECTED' || state === 'PENDING') {
    return plan.state
  }
  if (plan.dependencyDispatch === true) {
    // 全部成员都有 DONE：整轮已经收口，卡片标题与标签不能再显示「执行中」
    const members = plan.members || []
    if (members.length && members.every((member) => plan.stepStates?.[member.key] === 'DONE')) {
      return 'DONE'
    }
    // 光标已经收成 DONE（部分旧帧只带光标）也按已完成展示
    if ((plan.cursor?.state || '').toUpperCase() === 'DONE') {
      return 'DONE'
    }
  }
  return plan.state
}

/**
 * 该步骤是否已经收口。
 *
 * <p>收口后不再显示「执行中 / 等待」：这些标签只描述仍在跑 / 仍在等的前置关系。
 * 新计划以成员 STEP 状态为准；旧计划仍按当时的单线光标回放。
 *
 * @param plan 计划视图
 * @param step 当前步骤
 * @return true 表示已完成 / 已失败 / 整轮已收口
 */
export function planStepSettled(plan: TrialPlanView, step: PlanLaneStep): boolean {
  if ((planDisplayState(plan) || '').toUpperCase() === 'DONE') {
    return true
  }
  if (plan.dependencyDispatch === true) {
    const state = (step.memberKey ? plan.stepStates?.[step.memberKey] : step.state) || ''
    return state === 'DONE' || state === 'FAILED'
  }
  // 旧计划回放：光标走过该步 / 光标收成完成，才算这一步已过
  const cursor = plan.cursor
  if (!cursor) {
    return false
  }
  if (cursor.state === 'DONE') {
    return true
  }
  return cursor.state === 'EXECUTING' && cursor.stepIndex > step.seq
}

/**
 * 步骤旁仍需要标出来的「等待：X」。
 *
 * <p>前置已经 DONE 或该步自己已收口时，等待标签必须消失，不能看起来还在等。
 * 旧计划 / 旧会话不按今天的 STEP 状态改写历史，仍返回当时落库的前置名。
 *
 * @param plan 计划视图
 * @param step 当前步骤
 * @return 仍在等待的前置展示名；没有时为空数组
 */
export function planStepWaitTitles(plan: TrialPlanView, step: PlanLaneStep): string[] {
  if (plan.dependencyDispatch !== true) {
    return step.dependsOnTitles
  }
  if (planStepSettled(plan, step)) {
    return []
  }
  if (!step.dependsOn.length) {
    return []
  }
  const states = plan.stepStates || {}
  const titleByKey = new Map((plan.members || []).map((member) => [member.key, member.title]))
  return step.dependsOn
    .filter((key) => states[key] !== 'DONE')
    .map((key) => titleByKey.get(key) || key)
}

/**
 * 计划卡标题：只显示轮次与状态，不再用「第 n/m 步」的一条龙光标。
 *
 * @param plan 计划视图
 * @param stateText 计划状态中文（由调用方传入，避免本模块依赖文案模块）
 * @return 轮次标题；没有 cursor 的旧计划返回空串，调用方保留原文案
 */
export function planRoundTitle(plan: TrialPlanView, stateText: string): string {
  const round = Number(plan.cursor?.round) || 0
  if (!round) {
    return ''
  }
  return `第 ${round} 轮 · ${stateText}`
}

/** 把成员转成线路步骤，补上前置标题与最近状态。 */
function toLaneStep(
  member: (NonNullable<TrialPlanView['members']>)[number],
  members: NonNullable<TrialPlanView['members']>,
  titleOf: Map<string, string>,
  plan: TrialPlanView
): PlanLaneStep {
  const dependsOn = member.dependsOn || []
  const exists = new Set(members.map((item) => item.key))
  return {
    seq: members.findIndex((item) => item.key === member.key) + 1,
    title: member.title,
    role: member.role,
    task: member.task || '',
    dependsOn,
    dependsOnTitles: dependsOn.filter((key) => exists.has(key)).map((key) => titleOf.get(key) || key),
    memberKey: member.key,
    state: plan.stepStates?.[member.key]
  }
}
