<template>
  <el-drawer
    :model-value="modelValue"
    class="trial-drawer"
    direction="rtl"
    size="calc(100vw - var(--ah-sidebar) - 324px)"
    append-to-body
    :modal="true"
    :close-on-click-modal="true"
    :close-on-press-escape="true"
    :lock-scroll="true"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #header>
      <div class="trial-head">
        <span class="trial-name">{{ shownName }}</span>
        <el-tag
          v-if="modeLabel"
          size="small"
          effect="plain"
          :type="shownMode === 'ROUTER' ? 'warning' : shownMode === 'PLAN_AND_EXECUTE' ? 'success' : 'primary'"
        >
          {{ modeLabel }}
        </el-tag>
      </div>
    </template>
    <!--
      首次打开后保持面板挂载：关闭抽屉只把 page-active 置 false，不销毁对话、历史和运行态。
      换 Agent 仍靠 key 重挂，避免把上一个 Agent 的会话留在面板里。
    -->
    <TrialPanel
      v-if="panelKept"
      :key="agentId || 'none'"
      variant="drawer"
      :agent-id="agentId"
      :run-mode="shownMode"
      :page-active="modelValue"
    />
  </el-drawer>
</template>

<script setup lang="ts">
/**
 * Agent 试跑抽屉。所属域：runtime。
 * 列表和详情共用。点遮罩或右上角关闭，点抽屉内部不关闭。对话仍走 TrialPanel，不新开路由。
 * 标题只显示 Agent 名称，运行模式标签跟在名称后面。
 * 宽度对齐主从详情区左缘（侧栏 240 + 主区内边距 28 + 左轨 280 + 间距 16）。
 *
 * <p>挂载：抽屉本身仍由壳层首次打开后才异步挂上。内层面板在第一次可见后常驻，
 * 关闭只隐藏并通知停表，不再随 `modelValue` 卸载。换 Agent 按当前 `agentId` 重挂。
 */
import { computed, ref, watch } from 'vue'
import { getAgent } from '@/api/agent'
import TrialPanel from '@/components/runtime/TrialPanel.vue'
import { runModeLabel } from '@/composables/agentViewFlip'

const props = defineProps<{
  modelValue: boolean
  /** 未选中时抽屉仍可开，对话区提示先选 Agent */
  agentId?: number
  agentName?: string
  runMode?: string
}>()

const emit = defineEmits<{
  'update:modelValue': [open: boolean]
}>()

const fetchedName = ref('')
const fetchedMode = ref('')
/**
 * 内层面板是否已经挂过。第一次打开后保持 true，关闭抽屉不再拆掉 TrialPanel。
 * 首开前保持 false，避免抽屉以关闭态挂上时提前拉起整棵对话树。
 */
const panelKept = ref(false)

watch(
  () => props.modelValue,
  (open) => {
    // 只在真正打开时挂面板；之后关闭不再回退，二次打开直接复用已有实例
    if (open) {
      panelKept.value = true
    }
  },
  { immediate: true }
)

const shownName = computed(() => props.agentName || fetchedName.value)
const shownMode = computed(() => props.runMode || fetchedMode.value)
const modeLabel = computed(() => (shownMode.value ? runModeLabel(shownMode.value) : ''))

watch(
  () => [props.modelValue, props.agentId, props.agentName, props.runMode] as const,
  async ([visible, id, name, mode]) => {
    if (!visible) {
      return
    }
    // 调用方已经带了名称和模式，不必再打详情
    if (!id || (name && mode)) {
      fetchedName.value = ''
      fetchedMode.value = ''
      return
    }
    try {
      const { data } = await getAgent(id)
      if (props.agentId !== id) {
        return
      }
      fetchedName.value = data.data?.name || ''
      fetchedMode.value = data.data?.runMode || ''
    } catch {
      // 名称没取到就留空，发送仍按 agentId 走现有试跑接口
      fetchedName.value = ''
      fetchedMode.value = ''
    }
  },
  { immediate: true }
)
</script>

<style>
/* 类名落在遮罩或抽屉根上都能选中正文。正文自己滚动，遮罩点击仍由组件关闭。 */
.trial-drawer .el-drawer__header,
.trial-drawer.el-drawer .el-drawer__header {
  align-items: center;
  margin-bottom: 0;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--ah-border, #ebeef5);
}

/* 窄屏别把左轨挤没；至少留侧栏宽度 */
@media (max-width: 1100px) {
  .trial-drawer.el-drawer {
    width: min(96vw, calc(100vw - 64px)) !important;
  }
}

.trial-drawer .trial-head,
.trial-drawer.el-drawer .trial-head {
  display: flex;
  flex: 1;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding-right: 8px;
}

.trial-drawer .trial-name,
.trial-drawer.el-drawer .trial-name {
  overflow: hidden;
  color: var(--el-text-color-primary);
  font-size: 16px;
  font-weight: 600;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trial-drawer .el-drawer__body,
.trial-drawer.el-drawer .el-drawer__body {
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
</style>
