<template>
  <!--
    执行计划卡（单 Agent P&E 与业务方案本轮计划共用）。所属域：runtime（展示层）。
    只渲染结构化计划：状态、光标、步骤；操作按钮由外层通过 actions 插槽下发，
    这样试跑页 / 对话页 / 方案运行页读的是同一份投影、同一张卡，不再各画一套。
  -->
  <div class="plan-block">
    <div class="plan-head">
      <div class="section-label">执行计划</div>
      <el-tag size="small" effect="plain" :type="planTagType(displayState)">
        {{ planStateText(displayState) }}
      </el-tag>
    </div>
    <!-- 新计划标题只留轮次与状态；旧计划仍按当时的「第 n/m 步」光标回放，不改写历史 -->
    <div v-if="plan.cursor" class="plan-cursor">{{ cursorTitle }}</div>
    <!--
      依赖派工时卡内上下分块：每一路自己一块、块内从 1 单独编号，同一路里有依赖的人向下串。
      仍是一张「执行计划」卡、同一个 planId；旧计划 / 单线任务只有一块，外观与原来一致。
    -->
    <div class="plan-steps" :class="{ 'is-multi-lane': multiLane }">
      <div v-for="lane in planLanes" :key="lane.key" class="plan-lane">
        <div v-if="multiLane" class="plan-lane-label">线路 {{ lane.index + 1 }}</div>
        <ol class="plan-lane-steps">
          <li
            v-for="(step, stepIndex) in lane.steps"
            :key="step.seq"
            class="plan-step"
            :class="{ current: isPlanCurrentStep(step) }"
          >
            <span class="plan-seq">{{ displaySeq(step, stepIndex) }}</span>
            <span class="plan-text">
              <span class="plan-title">
                {{ step.title }}
                <span
                  v-if="roleBySeq.get(step.seq)"
                  class="plan-role"
                  :class="roleBySeq.get(step.seq) === '检查' ? 'is-gate' : 'is-work'"
                >
                  {{ roleBySeq.get(step.seq) }}
                </span>
                <!-- 旧记录没有线路块，保留原来的「可并行」；新计划由上下分块表达 -->
                <span v-if="legacyParallelSeqs.has(step.seq)" class="plan-flow is-parallel">可并行</span>
                <span v-else-if="waitTitlesOf(step).length" class="plan-flow is-wait">
                  等待：{{ waitTitlesOf(step).join('、') }}
                </span>
                <!-- 多路并行时没有唯一「当前步」，正在跑的每一位都在自己的线上标出来 -->
                <span
                  v-if="stepStateLabel(step)"
                  class="plan-state"
                  :class="stepStateClass(step.state, stepStateLabel(step))"
                >
                  {{ stepStateLabel(step) }}
                </span>
              </span>
              <!--
                说明拆两行：结构信息（角色 / 等待）单独一行，任务说明另起一行。
                没有任务说明时第二行不渲染，不留空白行；两行都按原文输出，不改文案规则。
              -->
              <span v-if="step.meta" class="plan-detail">{{ step.meta }}</span>
              <span v-if="step.task" class="plan-detail">{{ step.task }}</span>
            </span>
          </li>
        </ol>
      </div>
    </div>
    <!-- 批准 / 取消等动作由调用方决定，卡片本身不判断权限 -->
    <slot name="actions" />
    <!-- 批准后接口要跑完整轮才返回：这段时间必须有进行态，不能只剩一个转圈的按钮 -->
    <p v-if="running" class="plan-running">已批准，正在按计划逐步执行…</p>
  </div>
</template>

<script setup lang="ts">
/**
 * 执行计划卡。所属域：runtime（展示层）。
 *
 * <p>职责：把 {@code TrialPlanView} 渲染成「执行计划」卡，状态 / 光标 / 步骤三块。
 * 约束：不发请求、不判断权限、不写回执；动作按钮由外层插槽决定。
 * 单 Agent P&E 与业务方案本轮计划共用本卡，保证对话页与方案运行页展示一致。
 */
import { computed } from 'vue'
import { planStateText } from '@/components/runtime/trialMessages'
import {
  planDisplayState,
  planLanesOf,
  planRoundTitle,
  planStepSettled,
  planStepWaitTitles,
  type PlanLaneStep
} from '@/components/runtime/planLanes'
import type { TrialPlanView } from '@/types/runtime'

const props = defineProps<{
  /** 计划卡视图；调用方保证非空 */
  plan: TrialPlanView
  /** 已批准且正在执行：显示一行进行态（待批准时由外层按钮负责） */
  running?: boolean
}>()

/** 步骤 + 结构信息行；成员计划用角色行，旧计划仍解析后端原有说明。 */
interface DisplayPlanStep extends PlanLaneStep {
  /** 结构信息行（角色 / 等待），与任务说明分两行 */
  meta: string
}

/**
 * 计划的线路视图。
 *
 * <p>只在真有并行支路（至少两条线各自带后续成员）时才上下分块；一条先后链、
 * dependsOn 没写全的假多路、单线计划和非本轮计划都只有一条线，保持单列外观。
 * 线路内步骤仍按名单顺序排，不把数组顺序当执行先后。
 */
const planLanes = computed(() => {
  const lanes = planLanesOf(props.plan)
  return lanes.map((lane) => ({
    ...lane,
    steps: lane.steps.map((step): DisplayPlanStep => {
      // 成员计划的结构行只写角色；等待对象已经在标题旁的「等待」标签里。
      if (step.memberKey) {
        const role = roleLabel(step.role)
        return { ...step, meta: role ? `角色：${role}` : '' }
      }
      // 旧计划 / 单 Agent P&E：沿用原来的「角色 · 顺序 · 等待」拆行规则。
      const parts = splitPlanDetail(step.task)
      return { ...step, meta: parts.meta, task: parts.task }
    })
  }))
})

/**
 * 步骤序号 → 计划角色标签（执行 / 检查）。
 *
 * <p>口径：成员名单按计划顺序下发，第 i 位成员的步骤序号即 i + 1；
 * 只认 {WORK, GATE} 两种角色，其他值不给标签。
 * 单 Agent P&E 计划没有 {@code members}，这里返回空表，卡片外观与原来完全一致。
 */
const roleBySeq = computed(() => {
  const map = new Map<number, string>()
  ;(props.plan.members || []).forEach((member, index) => {
    const role = (member.role || '').toUpperCase()
    const label = role === 'GATE' ? '检查' : role === 'WORK' ? '执行' : ''
    if (label) {
      map.set(index + 1, label)
    }
  })
  return map
})

/**
 * 整卡展示状态。
 *
 * <p>并行派工全部成员收口后，即使最后一条 PLAN 状态帧没到，也要按「已完成」展示，
 * 不能停留在「执行中」。旧计划 / 单 Agent 计划仍直接读原状态。
 */
const displayState = computed(() => planDisplayState(props.plan))

/** 是否画成多路：只有开启依赖派工且确实存在两条以上真并行支路才上下分块。 */
const multiLane = computed(() => props.plan.dependencyDispatch === true && planLanes.value.length > 1)

/**
 * 旧计划 / 旧会话的「可并行」标记。
 *
 * <p>新计划已经有上下分块的线路，不再重复挂这个标签；旧记录没有线路视图，
 * 仍按当时的名单补回「可并行」，保证回放外观与改前一致。
 * 口径与执行器一致：同一批里两位以上无依赖的执行成员才标，闸门和询问者不标。
 */
const legacyParallelSeqs = computed(() => {
  if (props.plan.dependencyDispatch === true) {
    return new Set<number>()
  }
  const ready: number[] = []
  ;(props.plan.members || []).forEach((member, index) => {
    const role = (member.role || '').toUpperCase()
    if (role === 'WORK' && (member.dependsOn || []).length === 0) {
      ready.push(index + 1)
    }
  })
  return new Set(ready.length > 1 ? ready : [])
})

/**
 * 计划卡标题：新计划按依赖派工，只报轮次与状态；旧计划回放保留当时的「第 n/m 步」光标。
 */
const cursorTitle = computed(() => props.plan.dependencyDispatch === true
  ? planRoundTitle(props.plan, planStateText(displayState.value))
  : legacyPlanCursorText(props.plan))

/**
 * 块内序号：新计划每条线路从 1 单独编号，不再跨线写成 1 到 5；
 * 旧计划仍按落库时的 seq 回放，不改写历史。
 *
 * @param step      当前步骤
 * @param stepIndex 该步骤在本线路内的下标（从 0 开始）
 * @return 展示用序号
 */
function displaySeq(step: PlanLaneStep, stepIndex: number): number {
  return props.plan.dependencyDispatch === true ? stepIndex + 1 : step.seq
}

/**
 * 这一步旁仍要显示的「等待：X」。依赖已满足或步骤已收口时返回空数组。
 *
 * @param step 当前步骤
 * @return 仍在等待的前置名
 */
function waitTitlesOf(step: PlanLaneStep): string[] {
  return planStepWaitTitles(props.plan, step)
}

/**
 * 旧计划 / 旧会话的光标文案（回放不改写历史）。
 *
 * @param plan 计划卡视图
 * @returns 例「第 2/3 步 · 第 1 轮 · 执行中」；无光标时为空串
 */
function legacyPlanCursorText(plan: TrialPlanView): string {
  const cursor = plan.cursor
  if (!cursor) {
    return ''
  }
  const total = Math.max(1, plan.members?.length || plan.steps.length)
  const stateText = cursor.state === 'DONE'
    ? '已完成'
    : cursor.state === 'EXECUTING'
      ? '执行中'
      : cursor.state === 'CANCELLED' ? '已结束' : '执行失败'
  return `第 ${Math.min(cursor.stepIndex || 1, total)}/${total} 步 · 第 ${Math.max(1, cursor.round)} 轮 · ${stateText}`
}

/** 结构信息前缀：后端按「角色：X · 顺序 n/m」开头拼步骤说明，是识别两段的锚点 */
const PLAN_META_PREFIX = /^角色：[^·]+ · 顺序 \d+\/\d+/
/** 结构信息尾部的等待段：等待对象用「、」连接、不含「·」，因此只吃到下一个分隔符前 */
const PLAN_WAIT_PREFIX = /^ · 等待 [^·]+/

/**
 * 把步骤说明拆成结构信息与任务说明两段。
 *
 * <p>为什么不整串按「 · 」切开：任务说明本身可能带「·」，只有开头的角色 / 顺序 /
 * 等待是固定格式，按前缀切才不会把任务正文拆散。两段都是原串切片，不改写文案。
 * 单 Agent P&E 的自由说明不匹配前缀时，整串留给任务行，保持原来的一行外观。
 *
 * @param detail 后端下发的步骤说明，可空
 * @return meta＝结构信息行（角色 / 顺序 / 等待），task＝任务说明行；没有则为空串
 */
function splitPlanDetail(detail?: string): { meta: string; task: string } {
  const text = detail || ''
  const head = PLAN_META_PREFIX.exec(text)
  if (!head) {
    return { meta: '', task: text }
  }
  let metaEnd = head[0].length
  // 等待段末尾会粘住分隔符前的空格：先收掉再切片，任务行才不会被多缩一格
  const wait = PLAN_WAIT_PREFIX.exec(text.slice(metaEnd))
  if (wait) {
    metaEnd += wait[0].trimEnd().length
  }
  const tail = text.slice(metaEnd)
  return {
    meta: text.slice(0, metaEnd),
    task: tail.startsWith(' · ') ? tail.slice(3) : tail
  }
}

/**
 * 成员角色 → 中文标签。
 *
 * @param role WORK / GATE
 * @return 执行 / 检查；未知角色返回空串，不硬造标签
 */
function roleLabel(input?: string): string {
  const role = (input || '').toUpperCase()
  return role === 'GATE' ? '检查' : role === 'WORK' ? '执行' : ''
}

/**
 * 成员当前状态 → 行内标签。
 *
 * <p>并行时同一时刻可能多位在跑，状态必须逐个成员标；已完成不重复占位。
 * 已经收口（含整轮已完成 / 该步 DONE）的步骤不再挂「执行中」，避免名单全打勾后
 * 卡片里仍残留进行态。
 *
 * @param step 当前步骤
 * @return 执行中 / 重试中 / 失败；其它状态返回空串
 */
function stepStateLabel(step: PlanLaneStep): string {
  // 失败永远要保留原因，不能被「已收口」吞掉
  if (step.state === 'FAILED') {
    return '失败'
  }
  if (planStepSettled(props.plan, step)) {
    // 新计划收口后显示「已完成」；旧计划回放不补新标签，保持改前外观
    return props.plan.dependencyDispatch === true ? '已完成' : ''
  }
  if (step.state === 'RUNNING') return '执行中'
  if (step.state === 'RETRYING') return '重试中'
  return ''
}

/**
 * 成员状态对应的标签配色。
 *
 * @param state STEP 状态
 * @param label 当前状态文案；已完成用中性绿，执行中 / 重试中仍走主色
 * @return 样式类名
 */
function stepStateClass(state?: string, label?: string): string {
  if (state === 'FAILED') {
    return 'is-error'
  }
  return label === '已完成' ? 'is-done' : 'is-running'
}

/**
 * 计划状态对应的标签色。失败用 danger，待批准用 warning 提示需要人工介入。
 *
 * @param state 计划状态
 * @return Element Plus 标签类型
 */
function planTagType(state?: string): 'primary' | 'success' | 'info' | 'warning' | 'danger' {
  if (state === 'PENDING') {
    return 'warning'
  }
  if (state === 'DONE') {
    return 'success'
  }
  if (state === 'EXECUTING') {
    return 'primary'
  }
  // 用户中断不是失败，用 info 保持「已结束」的中性口径
  if (state === 'REJECTED' || state === 'CANCELLED') {
    return 'info'
  }
  return 'danger'
}

/**
 * 该步是否正在跑。
 *
 * <p>依赖派工的轮次没有唯一光标：以成员 STEP 状态为准，允许多位同时为 current；
 * 旧计划仍按原光标判断，保持单线展示不变。
 *
 * @param step 线路步骤
 * @returns 是否正在执行
 */
function isPlanCurrentStep(step: PlanLaneStep): boolean {
  // 整轮已收口：任何步骤都不能再高亮成「当前步」
  if ((displayState.value || '').toUpperCase() === 'DONE') {
    return false
  }
  if (props.plan.dependencyDispatch === true) {
    return step.state === 'RUNNING' || step.state === 'RETRYING'
  }
  return !!props.plan.cursor
    && props.plan.cursor.state === 'EXECUTING'
    && props.plan.cursor.stepIndex === step.seq
}
</script>

<style scoped>
/* 计划卡：白底细框，与「最终回答」区分；步骤用序号圆点，读起来像清单 */
.plan-block {
  margin-top: 12px;
  padding: 10px 12px;
  border: 1px solid #e6e8ef;
  border-radius: 10px;
  background: #fafbff;
}

.plan-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.plan-steps {
  margin: 8px 0 0;
  padding: 0;
  list-style: none;
}

/*
 * 多路布局：每条线路上下各占一块，块内从 1 单独编号。
 * 仍是同一张卡、同一时间线，不做左右并排，也不把两块搬进中栏。
 */
.plan-steps.is-multi-lane {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.plan-lane {
  min-width: 0;
}

/* 线路之间用浅色横线分隔，上下两块一眼能分清 */
.plan-steps.is-multi-lane .plan-lane + .plan-lane {
  padding-top: 10px;
  border-top: 1px dashed #e6e8ef;
}

.plan-lane-label {
  margin-bottom: 2px;
  color: #8b90a0;
  font-size: 11px;
  font-weight: 600;
  line-height: 17px;
}

.plan-lane-steps {
  margin: 0;
  padding: 0;
  list-style: none;
}

/* 方案本轮计划标题：一行小字，只说明第几轮与整体状态，刷新后仍可读 */
.plan-cursor {
  margin-top: 6px;
  color: #6b7280;
  font-size: 12px;
}

.plan-step {
  display: flex;
  gap: 8px;
  padding: 5px 0;
  font-size: 13px;
  line-height: 1.5;
}

/* 当前光标所在步：只加左侧强调，不把历史步骤重排或隐藏 */
.plan-step.current {
  color: var(--ah-primary, #635bff);
  font-weight: 600;
}

.plan-seq {
  flex: none;
  width: 20px;
  height: 20px;
  color: var(--ah-primary, #635bff);
  font-size: 12px;
  font-weight: 650;
  line-height: 20px;
  text-align: center;
  background: rgba(99, 91, 255, 0.1);
  border-radius: 50%;
}

.plan-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.plan-title {
  color: var(--ah-text, #1f2430);
}

/*
 * 本轮名单角色标签：执行走主色，闸门检查走暖色区分；
 * 行内小标签，单 Agent 计划没有名单时不渲染，不影响原卡片排版。
 */
.plan-role {
  display: inline-block;
  margin-left: 6px;
  padding: 0 6px;
  color: var(--ah-primary, #635bff);
  font-size: 11px;
  font-weight: 500;
  line-height: 17px;
  vertical-align: 1px;
  background: rgba(99, 91, 255, 0.1);
  border-radius: 9px;
}

.plan-role.is-gate {
  color: #b45309;
  background: rgba(245, 158, 11, 0.14);
}

/*
 * 依赖 / 并行提示：与角色标签同排但更轻，避免计划卡变成流程图。
 * 可并行用主色虚边，等待用灰色，刷新回放沿用同一份计划字段。
 */
.plan-flow {
  display: inline-block;
  margin-left: 6px;
  padding: 0 6px;
  color: #6b7280;
  font-size: 11px;
  font-weight: 500;
  line-height: 17px;
  vertical-align: 1px;
  background: rgba(107, 114, 128, 0.1);
  border-radius: 9px;
}

.plan-flow.is-parallel {
  color: var(--ah-primary, #635bff);
  background: rgba(99, 91, 255, 0.08);
  border: 1px dashed rgba(99, 91, 255, 0.35);
}

.plan-flow.is-wait {
  color: #6b7280;
  background: rgba(107, 114, 128, 0.08);
}

/* 并行步骤的进行态：每一位在各自线路上标出来，不再只靠唯一光标 */
.plan-state {
  display: inline-block;
  margin-left: 6px;
  padding: 0 6px;
  font-size: 11px;
  font-weight: 500;
  line-height: 17px;
  vertical-align: 1px;
  border-radius: 9px;
}

.plan-state.is-running {
  color: var(--ah-primary, #635bff);
  background: rgba(99, 91, 255, 0.12);
}

.plan-state.is-error {
  color: #b91c1c;
  background: rgba(239, 68, 68, 0.12);
}

.plan-state.is-done {
  color: #15803d;
  background: rgba(22, 163, 74, 0.1);
}

.plan-detail {
  margin-top: 2px;
  color: var(--ah-text-secondary, #8b90a0);
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-word;
}

.plan-running {
  margin: 8px 0 0;
  color: var(--ah-primary, #635bff);
  font-size: 12px;
}
</style>
