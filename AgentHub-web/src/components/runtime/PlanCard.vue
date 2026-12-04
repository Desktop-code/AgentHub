<template>
  <!--
    执行计划卡（单 Agent P&E 与业务方案本轮计划共用）。所属域：runtime（展示层）。
    只渲染结构化计划：状态、光标、步骤；操作按钮由外层通过 actions 插槽下发，
    这样试跑页 / 对话页 / 方案运行页读的是同一份投影、同一张卡，不再各画一套。
  -->
  <div class="plan-block">
    <div class="plan-head">
      <div class="section-label">执行计划</div>
      <el-tag size="small" effect="plain" :type="planTagType(plan.state)">
        {{ planStateText(plan.state) }}
      </el-tag>
    </div>
    <!-- 方案本轮计划的光标：刷新后仍能读到第几步 / 第几轮，不靠内部点名 -->
    <div v-if="plan.cursor" class="plan-cursor">{{ planCursorText(plan) }}</div>
    <ol class="plan-steps">
      <li
        v-for="step in planSteps"
        :key="step.seq"
        class="plan-step"
        :class="{ current: isPlanCurrentStep(plan, step.seq) }"
      >
        <span class="plan-seq">{{ step.seq }}</span>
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
            <span v-if="parallelSeqs.has(step.seq)" class="plan-flow is-parallel">可并行</span>
            <span v-else-if="dependsBySeq.get(step.seq)" class="plan-flow is-wait">
              等待：{{ dependsBySeq.get(step.seq) }}
            </span>
          </span>
          <!--
            说明拆两行：结构信息（角色 / 顺序 / 等待）单独一行，任务说明另起一行。
            没有任务说明时第二行不渲染，不留空白行；两行都按原文输出，不改文案规则。
          -->
          <span v-if="step.parts.meta" class="plan-detail">{{ step.parts.meta }}</span>
          <span v-if="step.parts.task" class="plan-detail">{{ step.parts.task }}</span>
        </span>
      </li>
    </ol>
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
import type { TrialPlanView } from '@/types/runtime'

const props = defineProps<{
  /** 计划卡视图；调用方保证非空 */
  plan: TrialPlanView
  /** 已批准且正在执行：显示一行进行态（待批准时由外层按钮负责） */
  running?: boolean
}>()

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
 * 步骤序号 → 前置成员展示名。
 *
 * <p>只用于计划卡提示「这一位要等谁」；依赖 key 已在后端校验为本计划内候选，
 * 这里找不到展示名时直接回落 key，不改计划顺序，也不推断新的依赖。
 */
const dependsBySeq = computed(() => {
  const titleByKey = new Map<string, string>()
  ;(props.plan.members || []).forEach((member) => {
    titleByKey.set(member.key, (member.title || member.key || '').trim())
  })
  const map = new Map<number, string>()
  ;(props.plan.members || []).forEach((member, index) => {
    const deps = member.dependsOn || []
    if (deps.length > 0) {
      map.set(index + 1, deps.map((key) => titleByKey.get(key) || key).join('、'))
    }
  })
  return map
})

/**
 * 可以同批开跑的步骤序号。
 *
 * <p>口径与执行器一致：同一批里两位以上无依赖的执行成员才标「可并行」；
 * 单线计划、闸门和询问者都不标，避免把「能等」误画成「在并行」。
 */
const parallelSeqs = computed(() => {
  const ready: number[] = []
  ;(props.plan.members || []).forEach((member, index) => {
    const role = (member.role || '').toUpperCase()
    if (role === 'WORK' && (member.dependsOn || []).length === 0) {
      ready.push(index + 1)
    }
  })
  return new Set(ready.length > 1 ? ready : [])
})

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
 * 步骤 + 已拆好的两行说明。
 *
 * <p>在 computed 里算一次，模板只读结果，不在渲染期反复解析同一段字符串。
 */
const planSteps = computed(() =>
  (props.plan.steps || []).map((step) => ({ ...step, parts: splitPlanDetail(step.detail) }))
)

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
 * 方案本轮计划的光标文案：第几步 / 共几步 / 第几轮 / 状态。
 *
 * @param plan 计划卡视图
 * @returns 例「第 2/3 步 · 第 1 轮 · 执行中」；无光标时退化为空串
 */
function planCursorText(plan: TrialPlanView): string {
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
  return `第 ${Math.min(cursor.stepIndex, total)}/${total} 步 · 第 ${Math.max(1, cursor.round)} 轮 · ${stateText}`
}

/**
 * @param plan 计划卡视图
 * @param seq  步骤序号
 * @returns 该步是否就是当前光标所在步
 */
function isPlanCurrentStep(plan: TrialPlanView, seq: number): boolean {
  return !!plan.cursor && plan.cursor.state === 'EXECUTING' && plan.cursor.stepIndex === seq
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

/* 方案本轮计划光标：一行小字，说明第几步 / 第几轮，刷新后仍可读 */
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
