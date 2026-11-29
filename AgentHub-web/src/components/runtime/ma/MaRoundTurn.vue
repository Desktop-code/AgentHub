<template>
  <!--
    方案本轮计划在对话里的一轮：署名成员消息 + 方案主短交接。
    所属域：runtime（前端展示）。

    直播与回放都只读 {@link MaRoundConversation}：对话页与 MA 调试页中栏共用这一份，
    不各自重算计划、不把多人正文拼成一段总答，也不在底部另画一次选项。
  -->
  <div class="ma-round">
    <!-- 每位成员一条署名消息；中间夹方案主署名的短交接 -->
    <div
      v-for="message in conversation.messages"
      :key="message.key"
      class="ma-round-message"
      :class="`is-${message.kind}`"
    >
      <!--
        四块（思考 / 工具气泡 / 正文 / 附件）与单 Agent 完全同一套组件：
        这里只交投影好的卡片。成员正文沿用单 Agent 非综答的「约四行 + 展开全文 / 收起」，
        收口后不自动铺开；单 Agent / 工作流行为不变。
      -->
      <WorkbenchActorCard
        :turn="turnOf(message)"
        :card="message.card"
        :workbench="true"
        :hold="false"
        :choice-enabled="message.kind === 'member' && choiceEnabled"
        :page-active="pageActive"
        :before-attachments="NO_ATTACHMENTS"
        @choose="onChoose"
        @other="emit('other')"
      >
        <!--
          名单进度挂在方案头上：作为方案头卡片自己的「名字下面那一行」渲染，
          不再当作方案头上方的兄弟节点——那样会夹在入口卡与方案名之间。
          只有方案头那一条（投影里标了 head）出一行；同一 planId 原位更新（1 → 2 → 3），
          完成打勾；不再出「执行计划」大卡。入口段 / 成员 / 相邻交接都不出进度。
        -->
        <template #under-title>
          <ol
            v-if="showsProgress(message)"
            class="ma-round-progress"
            :aria-label="`本轮名单：${progressText}`"
          >
            <li
              v-for="step in conversation.progress"
              :key="step.seq"
              class="ma-round-progress-step"
              :class="`is-${step.state}`"
              :aria-current="step.state === 'current' ? 'step' : undefined"
            >
              <span class="ma-round-progress-dot" aria-hidden="true">
                <span v-if="step.state === 'done'">✓</span>
                <span v-else>{{ step.seq }}</span>
              </span>
              <span class="ma-round-progress-title">{{ step.title }}</span>
            </li>
          </ol>
        </template>
      </WorkbenchActorCard>
    </div>
  </div>
</template>

<script setup lang="ts">
/**
 * 方案本轮计划的对话渲染。所属域：runtime（前端展示）。
 *
 * <p>职责：把 {@link MaRoundConversation}（纯函数投影）画成一轮有主有子的对话：
 * - 名单进度作为方案头卡片自己名字下面的一行（under-title 插槽），原位更新；
 * - 每位成员自己的署名消息，复用 {@link WorkbenchActorCard} 的四块；
 * - 相邻成员之间由方案主署名的短交接；
 * - 选项与「您的选择」回执挂在询问者自己的卡里，不落到整轮最底部。
 *
 * <p>不负责：投影（`maRoundConversation.ts`）、点选续跑（壳层 `onChoice`）、
 * 计划生成 / 续跑交接 / 路由判定。本组件不发请求、不改轮次、不重算名单。
 */
import { computed } from 'vue'
import type { ChatTurn } from '@/types/runtime'
import type {
  MaRoundConversation,
  MaRoundMessage
} from '@/components/runtime/ma/maRoundConversation'
import type { UserAttachmentView } from '@/components/runtime/userMessageImages'
import type { ParticipantChoiceOption } from '@/components/runtime/workbench/workbenchParticipantFeed'
import WorkbenchActorCard from '@/components/runtime/workbench/chat/WorkbenchActorCard.vue'

const props = withDefaults(
  defineProps<{
    /** 本轮助手消息（参与者卡按它读流式状态 / 折叠键） */
    turn: ChatTurn
    /** 本轮计划 → 对话投影；由 `buildMaRoundConversation` 产出 */
    conversation: MaRoundConversation
    /** 选项现在能不能点（由壳层按整会话规则算好） */
    choiceEnabled?: boolean
    /** 页签是否在前台（失活只停思考秒表） */
    pageActive?: boolean
  }>(),
  {
    choiceEnabled: false,
    pageActive: true
  }
)

const emit = defineEmits<{
  /** 用户点了某位成员的选项；壳层走与主页相同的续跑 */
  choose: [option: ParticipantChoiceOption]
  /** 用户点了平台追加的「其它 / 自填」行；壳层只聚焦输入 */
  other: []
}>()

/**
 * 固定的空附件表：成员卡不是入口网关，不需要回溯用户附件。
 *
 * <p>用同一个常量而不是每次渲染新建数组，避免子组件拿到新引用后重复排序。
 */
const NO_ATTACHMENTS: UserAttachmentView[] = []

/** 进度行的无障碍文案：按名单顺序拼成一句 */
const progressText = computed(() =>
  props.conversation.progress.map((step) => step.title).join(' → ')
)

/**
 * 这条消息要不要画名单进度。
 *
 * <p>只认投影里标了方案头（{@code head}）的那一条：进度是「{方案名} 方案」这张头卡自己
 * 的一部分，挂在名字下面。入口段（网关卡）与相邻交接、成员卡都不画，
 * 即使它们排在第一、即使本轮有进度。
 *
 * @param message 当前署名消息
 * @return true 表示把进度交给这张卡的 under-title 插槽
 */
function showsProgress(message: MaRoundMessage): boolean {
  return message.head === true && props.conversation.progress.length > 0
}

/**
 * 这条消息自己的流式状态。
 *
 * <p>为什么按消息拆：成员按计划顺序上场，上一位已经收口时，它的思考应折叠、
 * 正文仍保持四行（与单 Agent 非综答同一口径），不陪着后面仍在跑的实现者继续跟滚。
 * 交接恒为完成态。这些标记在投影里算好（直播 / 回放同一份），这里只翻译成轮次状态。
 *
 * @param message 当前这条署名消息
 * @return 交给参与者卡的轮次视图（key 不变，只切状态）
 */
function turnOf(message: MaRoundMessage): ChatTurn {
  if (message.streaming) {
    return props.turn
  }
  // 整轮还在流、这一位已经收口：只把状态切成完成，思考折叠、正文回到四行口径
  if (props.turn.status === 'streaming') {
    return { ...props.turn, status: 'done' }
  }
  return props.turn
}

/**
 * 选项点击：只把原始 option 交回壳层。
 *
 * <p>回执、清选项、续跑全部由壳层既有逻辑完成，本组件不写任何状态。
 *
 * @param option 被点中的选项
 */
function onChoose(option: ParticipantChoiceOption) {
  emit('choose', option)
}
</script>

<style scoped>
/* 一轮的内部节奏：消息之间留出「换人说话」的呼吸（名单进度已收进方案头卡片内部） */
.ma-round {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

/* ===== 轻量进度行：一行，不套大卡片 ===== */
.ma-round-progress {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  /*
   * 挂在方案头卡片内部：缩进到名称列（36px 头像 + 12px 间距），
   * 与下方正文左缘对齐；不再当作头卡上方的兄弟节点。
   */
  margin: -2px 0 2px 48px;
  padding: 0;
  list-style: none;
  color: var(--ah-text-muted, #9ca3af);
  font-size: 12px;
  line-height: 1.6;
  max-width: calc(100% - 48px);
}

.ma-round-progress-step {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

/* 步骤之间用箭头连起来；最后一步没有箭头 */
.ma-round-progress-step + .ma-round-progress-step::before {
  content: '→';
  color: #c6cad6;
  font-size: 11px;
}

.ma-round-progress-dot {
  display: inline-grid;
  flex: none;
  place-items: center;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: #f1f2f7;
  color: #8a90a2;
  font-size: 10px;
  font-weight: 650;
  line-height: 1;
}

.ma-round-progress-title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 已完成的步骤：灰底打勾，文字降到次要色，不再抢当前步 */
.ma-round-progress-step.is-done {
  color: var(--ah-text-secondary, #6b7280);
}

.ma-round-progress-step.is-done .ma-round-progress-dot {
  background: #e8f7ee;
  color: #12b76a;
}

/* 当前步：轻紫底 + 紫字，只做一处高亮 */
.ma-round-progress-step.is-current {
  color: #4c43c9;
  font-weight: 600;
}

.ma-round-progress-step.is-current .ma-round-progress-dot {
  background: #ece9ff;
  color: #635bff;
}

/* 当前步失败：红字红底，和卡片失败态同一语义 */
.ma-round-progress-step.is-error {
  color: var(--el-color-danger, #f56c6c);
  font-weight: 600;
}

.ma-round-progress-step.is-error .ma-round-progress-dot {
  background: #fdecec;
  color: var(--el-color-danger, #f56c6c);
}

/* 消息本体：宽度交给参与者卡自己的 640px 口径，不再套第二层缩进 */
.ma-round-message {
  min-width: 0;
}

/*
 * 成员卡的气泡底色 / 内边距由 workbench-chat.css 的
 * `.chat.is-workbench .answer-block` 提供，但那一层要求祖先带 `.chat.is-workbench`；
 * 对话页本身满足，MA 中栏由壳层包了同一层类名，这里不重复声明，避免两套视觉。
 */

/*
 * MA 成员正文的块级排版兜底：模型常把长表格塞进正文，表格按卡片宽度固定列宽并允许
 * 单元格换行，展开全文时也不在卡片底部撑出横向滚动条。只作用于 MA 这条消息，
 * 单 Agent / 工作流的表格样式保持原样。
 */
.ma-round-message :deep(.md.answer) {
  max-width: 100%;
  overflow-wrap: anywhere;
}

.ma-round-message :deep(.md.answer .md-table) {
  width: 100%;
  table-layout: auto;
}

.ma-round-message :deep(.md.answer .md-table th),
.ma-round-message :deep(.md.answer .md-table td) {
  overflow-wrap: anywhere;
  word-break: break-word;
}
</style>
