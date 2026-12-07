<template>
  <!--
    平台冲突选项卡。所属域：runtime（前端展示）。

    它不是某位成员在提问：没有「先停在这里」、不触发 HOLD / 停等 / 结束本轮，
    也不占成员 NEED_USER 的位置。选完就地收成回执，不拦结束汇总，也不拦继续追问。
  -->
  <div class="ws-conflict" @click.stop>
    <template v-if="receipt">
      <p class="ws-conflict-question">{{ title }}</p>
      <p class="ws-conflict-receipt">您的选择：{{ receipt }}</p>
    </template>
    <template v-else>
      <p class="ws-conflict-question">{{ title }}</p>
      <div class="ws-conflict-options">
        <div v-for="(candidate, index) in candidates" :key="candidate.id" class="ws-conflict-row">
          <button
            type="button"
            class="ws-conflict-chip"
            :disabled="busy"
            @click.stop.prevent="onAdopt(candidate)"
          >
            <span class="ws-conflict-index" aria-hidden="true">{{ letterOf(index) }}</span>
            <span class="ws-conflict-label">{{ adoptLabelOf(candidate) }}</span>
            <span class="ws-conflict-size">{{ formatFileSize(candidate.size) }}</span>
          </button>
          <button
            type="button"
            class="ws-conflict-download"
            :disabled="downloading === candidate.id || !candidate.downloadUrl"
            :title="`下载「${conflictDisplayNameOf(candidate)}」这一份`"
            @click.stop.prevent="onDownload(candidate)"
          >
            {{ downloading === candidate.id ? '下载中' : '下载' }}
          </button>
        </div>
        <button
          type="button"
          class="ws-conflict-chip is-keep"
          :disabled="busy"
          @click.stop.prevent="onKeepBoth"
        >
          <span class="ws-conflict-index" aria-hidden="true">{{ letterOf(candidates.length) }}</span>
          <span class="ws-conflict-label">{{ keepBothLabel }}</span>
        </button>
      </div>
      <p class="ws-conflict-hint">
        未选之前，这条路径不会被当成唯一正本播种；选好后冲突标记消失，也可以继续追问。
      </p>
    </template>
  </div>
</template>

<script setup lang="ts">
/**
 * 平台冲突选项卡。所属域：runtime（前端展示）。
 *
 * <p>职责：把同一逻辑路径的同名冲突画成一张真正的选项卡，并调用会话容器提供的
 * 解除动作。这里不判断「是不是最后一轮」、不收集候选、不拼下载地址：
 * 候选由 `groups` 给出，下载走候选自带的 `entryId` 地址。
 *
 * <p>与成员提问的区别（硬性）：不显示「等待你的回复」，不触发停等 / HOLD，
 * 不结束本轮，也不阻塞结束汇总或后续追问；选项只是平台对文件的处置选择。
 */
import { computed, inject, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { downloadWorkspaceFile, type WorkspaceConflictCandidateView, type WorkspaceConflictGroupView } from '@/api/runtime'
import { fileNameOf, formatFileSize } from '@/components/runtime/trialMessages'
import {
  WORKSPACE_CONFLICT_KEY,
  adoptOptionLabelOf,
  conflictCandidatesOf,
  conflictDisplayNameOf,
  conflictTitleOf,
  keepBothOptionLabelOf
} from '@/components/runtime/workspaceConflictContext'

const props = defineProps<{
  /** 这条冲突的逻辑路径；回执与题面都以它为准 */
  logicalPath: string
  /** 冲突组签名；回执按它区分同一路径的多轮冲突 */
  signature: string
  /** 作出选择的那一轮助手消息 key；回执据此留在原轮 */
  turnKey: string
  /** 一个逻辑路径的冲突组；已选完只剩回执时为空 */
  group?: WorkspaceConflictGroupView
  /** 已选回执文案；为空表示仍在等待选择 */
  receipt?: string
  /** 是否禁止操作（本轮仍在运行 / 页面未激活） */
  disabled?: boolean
}>()

/** 外层会话容器提供的冲突上下文；缺省时保持只读展示，不报错 */
const context = inject(WORKSPACE_CONFLICT_KEY, null)

/** 至少两份候选才画选项 */
const candidates = computed(() => (props.group ? conflictCandidatesOf(props.group) : []))

/**
 * 已选回执：优先用按轮投影带下来的文案；上下文里同签名回执作兜底。
 * 选完后冲突组从接口消失，这一轮仍显示所选结果。
 */
const receipt = computed(() => (props.receipt || '').trim()
  || (context?.receipts.value?.[props.signature]?.text || '').trim())

/** 解除请求进行中 */
const resolving = computed(() => context?.resolving.value === true)

/** 是否禁止操作：请求在途、本轮仍在运行或页面未激活 */
const busy = computed(() => resolving.value || props.disabled === true)

/** 正在下载的候选主键；0 表示没有下载在途 */
const downloading = ref(0)

/** 题面：待选时请求拍板；回执时明确写成已处理，不再出现「请选择保留方式」 */
const title = computed(() => conflictTitleOf(props.logicalPath, !!receipt.value))

/** 第三条的文案：带出各自的新文件名 */
const keepBothLabel = computed(() => (props.group ? keepBothOptionLabelOf(props.group) : '两份都保留，分别改名'))

/**
 * 选项字母：A、B、C…，与现网选项卡的序号观感一致。
 *
 * @param index 行号（0 起）
 * @return 单个大写字母
 */
function letterOf(index: number) {
  return String.fromCharCode(65 + Math.max(0, Math.min(25, index)))
}

/**
 * 「采用某某这份」的文案；显示名缺失时退回中性来源文案，不暴露内部编码。
 *
 * @param candidate 冲突候选
 * @return 一行可读文案
 */
function adoptLabelOf(candidate: WorkspaceConflictCandidateView) {
  return adoptOptionLabelOf(candidate)
}

/**
 * 采用某一份为正本。
 *
 * @param candidate 被选中的候选
 */
async function onAdopt(candidate: WorkspaceConflictCandidateView) {
  if (!context || busy.value || !props.group) {
    return
  }
  const label = conflictDisplayNameOf(candidate)
  try {
    // 回执绑定当前卡片所在的轮次：选完后它就留在这一轮，不跟到后续追问的末尾
    await context.resolve(props.group, candidate.id,
      `已采用「${label}」这份作为正本，冲突标记已解除`, props.turnKey)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '指定正本失败')
  }
}

/**
 * 两份都保留，分别改名。
 *
 * <p>原短名不再留任何一份当正本；每一份落到父级下的新文件名，成为正式文件。
 */
async function onKeepBoth() {
  if (!context || busy.value || !props.group) {
    return
  }
  const names = candidates.value
    .map((candidate) => (candidate.keepBothName || '').trim())
    .filter(Boolean)
  const detail = names.length ? `，已分别改名为 ${names.join(' 和 ')}` : '，已分别改名'
  try {
    // 同「采用一份」：回执与改名快照都锚在作出选择的这一轮
    await context.keepBoth(props.group, `两份都保留${detail}`, props.turnKey)
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '改名失败')
  }
}

/**
 * 下载「这一份」：冲突期内必须按 entryId 取旁路副本，不能都下到正式短名上先到的那份。
 *
 * @param candidate 冲突候选
 */
async function onDownload(candidate: WorkspaceConflictCandidateView) {
  if (downloading.value || !candidate.downloadUrl) {
    return
  }
  downloading.value = candidate.id
  try {
    await downloadWorkspaceFile(candidate.downloadUrl, fileNameOf(candidate.fileName))
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '下载失败')
  } finally {
    downloading.value = 0
  }
}
</script>

<style scoped>
/* 卡片本体：白底细边，和对话里的产品卡同一观感，不抢成员卡的视觉重量 */
.ws-conflict {
  max-width: 680px;
  margin-top: 14px;
  padding: 14px 16px;
  border: 1px solid #e5e7eb;
  border-radius: 10px;
  background: #fff;
}

.ws-conflict-question {
  margin: 0 0 10px;
  color: #374151;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.5;
  overflow-wrap: break-word;
}

.ws-conflict-options {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

/* 一行一项：选项芯片占满，右侧单独放「下载」，两件事不挤在同一个按钮里 */
.ws-conflict-row {
  display: flex;
  align-items: stretch;
  gap: 8px;
}

.ws-conflict-chip {
  display: flex;
  flex: 1;
  align-items: flex-start;
  gap: 10px;
  min-width: 0;
  padding: 10px 12px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #fff;
  color: #1f2937;
  font: inherit;
  font-size: 14px;
  line-height: 1.5;
  text-align: left;
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}

.ws-conflict-chip:hover:not(:disabled),
.ws-conflict-chip:focus-visible:not(:disabled) {
  border-color: #635bff;
  background: #f4f3ff;
  outline: none;
}

.ws-conflict-chip:focus-visible {
  box-shadow: 0 0 0 2px rgba(99, 91, 255, 0.2);
}

.ws-conflict-chip:disabled {
  border-color: #eef0f4;
  background: #f9fafb;
  color: #9ca3af;
  cursor: not-allowed;
}

.ws-conflict-index {
  display: grid;
  flex: none;
  place-items: center;
  width: 20px;
  height: 20px;
  margin-top: 1px;
  border-radius: 5px;
  background: #f3f4f6;
  color: #6b7280;
  font-size: 11px;
  font-weight: 600;
  line-height: 1;
}

.ws-conflict-label {
  flex: 1;
  min-width: 0;
  overflow-wrap: break-word;
}

.ws-conflict-size {
  flex: none;
  margin-top: 2px;
  color: #9ca3af;
  font-size: 12px;
  white-space: nowrap;
}

/* 「两份都保留」是第三类处置，不是某一份候选：虚线边区分动作性质 */
.ws-conflict-chip.is-keep {
  border-style: dashed;
}

.ws-conflict-download {
  flex: none;
  align-self: stretch;
  padding: 0 12px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #fff;
  color: #4b5563;
  font-size: 12px;
  cursor: pointer;
  transition: border-color 0.15s, color 0.15s;
}

.ws-conflict-download:hover:not(:disabled) {
  border-color: #635bff;
  color: #5146f5;
}

.ws-conflict-download:disabled {
  color: #9ca3af;
  cursor: not-allowed;
}

.ws-conflict-hint {
  margin: 10px 0 0;
  color: #6b7280;
  font-size: 12px;
  line-height: 1.5;
}

/* 已选回执：与现网选项卡的回执同一观感，换成平台口吻 */
.ws-conflict-receipt {
  margin: 0;
  padding-left: 10px;
  border-left: 2px solid #ddd6fe;
  color: #4338ca;
  font-size: 13px;
  line-height: 1.5;
  overflow-wrap: break-word;
}
</style>
