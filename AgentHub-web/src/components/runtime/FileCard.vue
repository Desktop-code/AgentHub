/**
 * 产物下载卡片。所属域：runtime（对话区）。
 *
 * 只负责展示与触发下载，不自己请求接口：下载动作由 api/runtime 的
 * downloadWorkspaceFile 完成（必须带 Bearer 头，window.open 会被 Sa-Token 拦成 401）。
 *
 * 为什么单独成组件：计划执行模式与 REACT / ROUTER 两套模板都要渲染产物，
 * 复用一份才不会出现「一边能下载、另一边样式不一致」。
 * 方案收口要同时列出多个人的文件时，可额外传入产出者；成员卡不传，外观不变。
 *
 * 同名冲突只留轻量标记：完整候选与解除动作放在本轮末尾的平台冲突选项卡里，
 * 不在每个成员卡、结束汇总里各复制一套。本组件不提供「用这份」按钮。
 *
 * 硬性约束：冲突数据是**辅助信息**。它只允许让「同名冲突」标记不出现，
 * 绝不允许让已经画出来的产物行消失——凡是读上下文的地方都先过
 * {@link conflictGroupsOf} 收成数组，任何形状脏数据都不进模板遍历。
 */
<script setup lang="ts">
import { computed, inject, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  downloadWorkspaceFile,
  type WorkspaceConflictCandidateView,
  type WorkspaceConflictRenameView
} from '@/api/runtime'
import { fileNameOf, formatFileSize } from '@/components/runtime/trialMessages'
import {
  WORKSPACE_CONFLICT_KEY,
  conflictCandidatesOf,
  conflictGroupsOf,
  conflictRenamesOf,
  matchConflictGroup,
  matchConflictRename
} from '@/components/runtime/workspaceConflictContext'
import type { TrialFileView } from '@/types/runtime'

const props = defineProps<{
  /** 产物视图：fileName / size / downloadUrl */
  file: TrialFileView
  /** 写出者展示名。同一张卡上可能有多个人的文件时才传；成员自己的卡不传 */
  producer?: string
  /**
   * 这一行所属轮次使用的改名映射。
   *
   * <p>由壳层按轮传入：作出「分别改名」的那一轮用当时快照，后续轮次用接口当前值。
   * 不传时退回上下文里的当前映射，保证旧的单测与独立用法不受影响。
   */
  renames?: WorkspaceConflictRenameView[]
}>()

/** 单个卡片的下载中状态：避免连点触发多次请求 */
const downloading = ref(false)

/** 冲突上下文由外层会话容器 provide；缺省时卡片保持原样，不显示冲突入口。 */
const conflictContext = inject(WORKSPACE_CONFLICT_KEY, null)

/** 上下文里的冲突组：形状不对一律按「没有冲突」处理，绝不在渲染期抛错。 */
const conflictGroups = computed(() => conflictGroupsOf(conflictContext?.groups.value))

/**
 * 这一行的改名映射：壳层按轮传入优先，缺省退回上下文当前值。
 * 同样先收成数组，形状脏时只让展示名保持原样。
 */
const conflictRenames = computed(() => conflictRenamesOf(
  props.renames ?? conflictContext?.renames?.value))

/**
 * 这一行是否已经被「两份都保留，分别改名」搬到新正式名。
 *
 * <p>匹配旧短名 + 大小 + 产出者；无法唯一确定时返回 null，继续显示当时那份短名。
 */
const renamedFile = computed(() => matchConflictRename(
  props.file.fileName, props.file.size, props.producer, conflictRenames.value))

/** 展示文件名：改名后与回执、磁盘一致，采用一份时仍是当时的短名。 */
const displayFileName = computed(() => renamedFile.value?.toPath || props.file.fileName)

/** 当前文件对应的冲突组（按短文件名匹配完整逻辑路径的末段）。 */
const conflictGroup = computed(() => matchConflictGroup(props.file.fileName, conflictGroups.value))

/** 卡片上要列的候选；一份候选不构成冲突。 */
const conflictCandidates = computed(() => conflictCandidatesOf(conflictGroup.value))

/** 有真冲突（两份以上候选）才显示轻量标记。 */
const showConflict = computed(() => conflictCandidates.value.length > 1)

/**
 * 这一行对应哪一份候选：先按产出者显示名 + 大小对齐，再按大小唯一命中。
 * 对不上时返回 null，行内下载仍用原地址，不猜、不把先到者当成这一位写的。
 */
const conflictCandidate = computed<WorkspaceConflictCandidateView | null>(() => {
  if (!showConflict.value) {
    return null
  }
  const candidates = conflictCandidates.value
  const bySize = candidates.filter((candidate) => candidate.size === props.file.size)
  const pool = bySize.length ? bySize : candidates
  const producer = (props.producer || '').trim()
  if (producer) {
    const named = pool.find((candidate) => (candidate.displayName || '').trim() === producer)
    if (named) {
      return named
    }
  }
  return pool.length === 1 ? pool[0] : null
})

/** 正在下载的候选清单主键；0 表示没有候选下载在途 */
const candidateDownloading = ref(0)

/** 主下载按钮的忙碌态：候选下载也算这一次点击的下载中 */
const busy = computed(() => downloading.value
  || (conflictCandidate.value != null && candidateDownloading.value === conflictCandidate.value.id))

/**
 * 下载「这一份」。
 *
 * <p>必须走候选自带的下载地址（后端按清单主键 `entryId` 解析旁路副本）：
 * 冲突尚未指定正本时，短名下载永远命中正式路径上先到的那一份，
 * 成员行若都按短名下载，就分不出这一位当时写的是哪份。
 *
 * @param candidate 候选项（含 entryId 下载地址）
 */
async function onCandidateDownload(candidate: WorkspaceConflictCandidateView) {
  if (candidateDownloading.value || !candidate.downloadUrl) {
    return
  }
  candidateDownloading.value = candidate.id
  try {
    await downloadWorkspaceFile(candidate.downloadUrl, fileNameOf(candidate.fileName || props.file.fileName))
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '下载失败')
  } finally {
    candidateDownloading.value = 0
  }
}

/**
 * 触发下载。
 *
 * 用 fetch + blob 而不是 window.open：后端只认 Authorization 头，
 * 新开标签的导航带不上它。失败时把服务端 msg 抛给调用方展示。
 */
async function onDownload() {
  if (downloading.value) {
    return
  }
  // 已分别改名：历史行仍指向旧短名，必须按这一行自己的清单主键下新正式文件
  const renamed = renamedFile.value
  if (renamed?.downloadUrl) {
    downloading.value = true
    try {
      await downloadWorkspaceFile(renamed.downloadUrl, fileNameOf(renamed.toPath))
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : '下载失败')
    } finally {
      downloading.value = false
    }
    return
  }
  if (!props.file.downloadUrl) {
    return
  }
  // 认得出这一行对应的候选时，优先下这一份，避免只下到正式短名上的先到者
  if (conflictCandidate.value?.downloadUrl) {
    await onCandidateDownload(conflictCandidate.value)
    return
  }
  downloading.value = true
  try {
    await downloadWorkspaceFile(props.file.downloadUrl, fileNameOf(props.file.fileName))
  } catch (error) {
    // 这里只做提示，不改变卡片状态：下载失败往往是临时的（文件被清理等）
    ElMessage.error(error instanceof Error ? error.message : '下载失败')
  } finally {
    downloading.value = false
  }
}
</script>

<template>
  <div class="file-card">
    <div class="file-icon" aria-hidden="true">📄</div>
    <div class="file-meta">
      <!-- 标题只显示末段文件名；完整相对路径放 title，含子目录时可悬停查看 -->
      <div class="file-name" :title="displayFileName">{{ fileNameOf(displayFileName) }}</div>
      <div class="file-size">{{ formatFileSize(file.size) }}</div>
      <div v-if="producer" class="file-producer">{{ producer }}</div>
      <!--
        冲突态只留轻量标记：这里不再摊开整组候选，也不放「用这份」。
        完整的三种选择（采用某份 / 两份都保留分别改名）统一放在本轮末尾的平台选项卡；
        成员卡与结束汇总保留各自当轮的历史产物行，下载仍是各人当时那份。
        文案只用短名与份数，不显示旁路目录、.run 或主机路径。
      -->
      <div v-if="showConflict" class="file-conflict">
        <span class="file-conflict-tag" title="这条路径有两份内容不同的同名文件，请在下方选择保留方式">
          同名冲突 · {{ conflictCandidates.length }} 份
        </span>
      </div>
    </div>
    <button
      type="button"
      class="file-download"
      :disabled="busy || (!file.downloadUrl && !renamedFile?.downloadUrl)"
      :aria-label="`下载 ${fileNameOf(displayFileName)}`"
      @click.stop.prevent="onDownload"
    >
      {{ busy ? '下载中' : '下载' }}
    </button>
  </div>
</template>

<style scoped>
/* 附件行：图标 + 文件名 + 大小，右侧下载。不进正文框。 */
.file-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  box-sizing: border-box;
  margin-top: 0;
  padding: 12px 16px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  background: #f9fafb;
  transition: border-color 0.15s ease;
}

.file-card:hover {
  border-color: #4f46e5;
}

.file-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 36px;
  height: 36px;
  border-radius: 6px;
  background: #e0e7ff;
  color: #4f46e5;
  font-size: 18px;
  line-height: 1;
}

.file-meta {
  flex: 1;
  min-width: 0;
}

.file-name {
  overflow: hidden;
  color: #1f2937;
  font-size: 14px;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.file-size {
  margin-top: 2px;
  color: #6b7280;
  font-size: 12px;
}

.file-producer {
  margin-top: 2px;
  color: #4b5563;
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.file-conflict {
  margin-top: 6px;
}

.file-conflict-tag {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 4px;
  background: #fef3c7;
  color: #b45309;
  font-size: 12px;
  line-height: 1.5;
}

.file-download {
  flex: none;
  padding: 6px 12px;
  border: 1px solid #d1d5db;
  border-radius: 6px;
  background: #fff;
  color: #374151;
  cursor: pointer;
  font-size: 13px;
  font-weight: 500;
  line-height: 1.4;
  transition: background-color 0.15s ease, color 0.15s ease, border-color 0.15s ease;
}

.file-download:hover:not(:disabled) {
  background: #4f46e5;
  border-color: #4f46e5;
  color: #fff;
}

.file-download:disabled {
  border-color: #e5e7eb;
  color: #9ca3af;
  cursor: not-allowed;
}
</style>
