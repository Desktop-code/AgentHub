<template>
  <!--
    方案本轮计划在对话里的一轮：署名成员消息 + 方案主短交接。
    所属域：runtime（前端展示）。

    直播与回放都只读 {@link MaRoundConversation}：对话页与 MA 调试页中栏共用这一份，
    不各自重算计划、不把多人正文拼成一段总答，也不在底部另画一次选项。
  -->
  <div class="ma-round">
    <!--
      方案段按「段」铺：非两路新计划只有一段主轴，外观与改前一致；
      两路新计划是「主轴开场 → 线路 1 块 → 线路 2 块 → 主轴交接 / 收口」。
      段内消息仍来自同一份投影，不另跑一套渲染。
    -->
    <section
      v-for="section in displaySections"
      :key="section.key"
      class="ma-round-section"
      :class="{ 'is-lane': section.lane }"
    >
      <!-- 线路块标题：块内成员卡不再重复打同一线路标签 -->
      <div v-if="section.lane" class="ma-round-lane-head">{{ section.lane.label }}</div>
      <div
        class="ma-round-section-body"
        :class="{ 'is-lane-body': section.lane, 'is-choice-open': !!section.lane && hasPendingChoice(section) }"
      >
        <!-- 每位成员一条署名消息；主轴段里夹方案主署名的短交接 -->
        <div
          v-for="message in section.messages"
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
          <!--
            名单进度只服务单线方案：跨线的一条「1…N」步进条在两路分块里会跟右侧
            计划卡打架，因此两路新计划不渲染它，改由线路块标题 + 成员卡自身状态表达。
          -->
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
        <!--
          收口正文本地按结构渲染：真两路先出「线路 N」轻标题，再出该路成员行；
          成员名加粗，后面的「：」与结论不加粗。旧扁平收口只有一段无标题的行，
          名称同样按「名称：」前缀加粗，但绝不事后猜线路。
        -->
        <template v-if="message.closingLanes?.length" #answer-body>
          <div class="ma-closing-body">
            <section
              v-for="(group, groupIndex) in message.closingLanes"
              :key="`${message.key}:closing-lane:${groupIndex}`"
              class="ma-closing-lane"
            >
              <!-- 与中栏线路块同一套轻样式：12px 次要色，不加角标、不加灰底 -->
              <div v-if="group.label" class="ma-round-lane-head">{{ group.label }}</div>
              <p
                v-for="(line, lineIndex) in group.lines"
                :key="`${message.key}:closing-line:${groupIndex}-${lineIndex}`"
                class="ma-closing-line"
              >
                <strong v-if="line.name" class="ma-closing-name">{{ line.name }}</strong>{{ line.rest }}
              </p>
            </section>
          </div>
        </template>
        <!--
          收口挂在正文和成员文件行下面。超长检查原因只下展后半段；
          产物用成员卡同一套文件卡，下载地址仍指向成员卡上那一份。
        -->
        <template #after-body>
          <div v-if="hasClosingMore(message)" class="ma-round-more">
            <div
              v-for="(line, index) in message.closingLines"
              :key="`${message.key}:more:${index}`"
              class="ma-round-more-item"
            >
              <template v-if="line.more">
                <button
                  type="button"
                  class="ma-round-more-toggle"
                  @click="toggleMore(message.key, index)"
                >{{ moreOpen(message.key, index) ? '收起原因' : '展开原因' }}</button>
                <p v-if="moreOpen(message.key, index)" class="ma-round-more-text">{{ line.more }}</p>
              </template>
            </div>
          </div>
          <div
            v-if="message.artifacts && message.artifacts.length"
            class="ma-round-files"
            aria-label="本轮产物"
          >
            <FileCard
              v-for="file in message.artifacts"
              :key="`${file.participantId}:${file.fileName}`"
              :file="fileCardOf(file)"
              :producer="file.producer"
            />
          </div>
        </template>
          </WorkbenchActorCard>
        </div>
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
/**
 * 方案本轮计划的对话渲染。所属域：runtime（前端展示）。
 *
 * <p>职责：把 {@link MaRoundConversation}（纯函数投影）画成一轮有主有子的对话：
 * - 方案段按投影的 {@code sections} 铺：非两路新计划只有一段主轴，外观与改前一致；
 *   两路新计划是「主轴开场 → 各线路块 → 主轴交接 / 收口」，线路块固定高度、块内滚动
 *   （块里挂着未答复的选项时改为撑开，选项完整可见）；
 * - 名单进度作为方案头卡片自己名字下面的一行（under-title 插槽），原位更新；两路分块不画；
 * - 每位成员自己的署名消息，复用 {@link WorkbenchActorCard} 的四块；
 * - 相邻成员之间由方案主署名的短交接；
 * - 选项与「您的选择」回执挂在询问者自己的卡里，不落到整轮最底部；
 * - 方案收口的结论和检查句默认露在正文里；超长检查原因单独下展；
 * - 收口下方用与成员卡相同的文件卡列出本轮产物，并标明谁产出，文件本身仍留在成员卡上。
 *
 * <p>不负责：投影（`maRoundConversation.ts`）、点选续跑（壳层 `onChoice`）、
 * 计划生成 / 续跑交接 / 路由判定。本组件不发请求、不改轮次、不重算名单。
 */
import { computed, reactive } from 'vue'
import type { ChatTurn, TrialFileView } from '@/types/runtime'
import type {
  MaRoundArtifact,
  MaRoundConversation,
  MaRoundMessage,
  MaRoundSection
} from '@/components/runtime/ma/maRoundConversation'
import FileCard from '@/components/runtime/FileCard.vue'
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
 * 方案段的渲染分段。
 *
 * <p>投影在门槛分支里已经算好 sections；入口段等旧投影没有这个字段时兜底成一段主轴，
 * 外观与改前一致。这里只读投影，不重算线路、不复制消息。
 */
const displaySections = computed<MaRoundSection[]>(() =>
  props.conversation.sections?.length
    ? props.conversation.sections
    : [{ key: 'ma-axis', messages: props.conversation.messages }]
)

/** 中栏是否进入「新两路计划」分块分支；false 时仍是一条时间线。 */
const parallelMode = computed(() => props.conversation.parallel === true)

/**
 * 这条消息要不要画名单进度。
 *
 * <p>只认投影里标了方案头（{@code head}）的那一条：进度是「{方案名} 方案」这张头卡自己
 * 的一部分，挂在名字下面。入口段（网关卡）与相邻交接、成员卡都不画，
 * 即使它们排在第一、即使本轮有进度。两路分块里不再用跨线的「1…N」步进条，
 * 由线路块标题与成员卡自身状态表达，避免和右侧计划卡打架。
 *
 * @param message 当前署名消息
 * @return true 表示把进度交给这张卡的 under-title 插槽
 */
function showsProgress(message: MaRoundMessage): boolean {
  return !parallelMode.value && message.head === true && props.conversation.progress.length > 0
}

/**
 * 这一块里是否还挂着没答复的询问 / 待确认选项。
 *
 * <p>线路块默认固定高度、块内滚动；块里一旦有选项，就必须按内容撑开，
 * 否则「希望用哪种语言实现？」这类选项会被 420px 的滚动裁掉，
 * 用户得滚到底才能看全、点全。单段主轴没有线路块，本来就不裁。
 *
 * @param section 当前渲染段（主轴段或线路块）
 * @return true 表示这一块要撑开到选项完整可见
 */
function hasPendingChoice(section: MaRoundSection): boolean {
  return section.messages.some((message) =>
    (message.choice?.options?.length || 0) > 0 && !(message.choice?.reply || '').trim()
  )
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

/** 已经点开的超长检查原因。键是消息 key 加行号，收起后再点开仍是同一处。 */
const openMore = reactive<Record<string, boolean>>({})

/**
 * 这一条收口有没有需要下展的检查原因。
 *
 * @param message 署名消息
 * @return true 表示至少一句检查的后半段还没收在正文里
 */
function hasClosingMore(message: MaRoundMessage): boolean {
  return (message.closingLines || []).some((line) => !!line.more)
}

/**
 * 这一句超长原因现在是否展开。
 *
 * @param messageKey 收口消息 key
 * @param index      展示行下标
 * @return true 表示后半段已经画出
 */
function moreOpen(messageKey: string, index: number): boolean {
  return openMore[`${messageKey}:${index}`] === true
}

/**
 * 展开或收起这一句的后半段原因。不碰其它句，也不收起已经露出的「通过：／不通过：」。
 *
 * @param messageKey 收口消息 key
 * @param index      展示行下标
 */
function toggleMore(messageKey: string, index: number) {
  const key = `${messageKey}:${index}`
  openMore[key] = !openMore[key]
}

/**
 * 收口清单交给文件卡的视图。只带名称、大小和成员卡上的下载地址，不含文件内容。
 *
 * @param file 产物指针
 * @return 文件卡入参
 */
function fileCardOf(file: MaRoundArtifact): TrialFileView {
  return {
    fileName: file.fileName,
    size: file.size,
    downloadUrl: file.downloadUrl
  }
}
</script>

<style scoped>
/* 一轮的内部节奏：段与段之间留出「换人说话」的呼吸；段内消息同节奏 */
.ma-round {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

/* 方案段内部的一段：主轴段 / 线路块；主轴段只负责消息间距，视觉与改前一致 */
.ma-round-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

.ma-round-section-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

/*
 * 线路块：轻分组——组头在卡片上方单独一行，整组只用左侧一条很浅的强调线示意，
 * 不再「灰底深井 + 再套一层白卡」。两块上下排，不做左右分屏，
 * 也不把整条中栏改成线路看板。
 *
 * 右侧留出固定空隙（只加在线路块上，不进中栏容器的内边距）：
 * 线路块自己有块内滚动条，若块缘贴着中栏滚动条，两根滚动条几乎叠在同一条缝里，
 * 用户抓不住块内那一根。这里让整组右缘离中栏右缘一段距离，
 * 块内滚动条 → 这段空隙 → 中栏滚动条彼此分开，可各自单独操作；
 * 18px 是「够放开手点 / 拖」的保守值，也不会把成员卡的正文压窄。
 * 单线方案 / 单 Agent 没有线路块，不受影响，中栏与原有主轴排版宽度不变。
 */
.ma-round-section.is-lane {
  margin-right: 18px;
  padding-left: 12px;
  border-left: 2px solid #ece9ff;
  gap: 10px;
}

/*
 * 组头：放在这一路卡片上方，不骑在框角、不与第一张成员卡的头像 / 名字抢位置。
 * 底色只靠上面那条左侧强调线表达「这是一组」，组头本身只用次要字色。
 */
.ma-round-lane-head {
  color: var(--ah-text-muted, #6b7280);
  font-size: 12px;
  font-weight: 600;
  line-height: 18px;
  letter-spacing: 0.04em;
}

/*
 * 线路块固定高度、块内滚动：一路继续加卡只滚动自己，不把另一路顶走。
 * 这正是「不切分块时担心一路把另一路挤走」的兜底方式，而不是退回交叉时间线。
 */
.ma-round-section-body.is-lane-body {
  max-height: 420px;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  /* 底部内边距：滚到最底下时最后一张卡不贴视口边缘，也不被切成半截 */
  padding: 0 4px 12px 0;
  /*
   * 视口最底 12px 的淡出：这一路超高时白底卡片淡入页底色，不在 420px 处被硬切一刀。
   * 用 mask 淡出到透明而不是盖一层渐变——对话页是白底、MA 调试页是浅灰底，
   * 只有淡出到透明才能两页都对。只作用在最底 12px（正好是上面的内边距），
   * 块内滚动条其余部分照常可点、可拖，结论行 / 展开全文的既有规则也不变。
   */
  -webkit-mask-image: linear-gradient(to bottom, #000 calc(100% - 12px), transparent);
  mask-image: linear-gradient(to bottom, #000 calc(100% - 12px), transparent);
}

/*
 * 块内还挂着未答复的选项：整块按内容撑开，选项完整可见。
 * 只改这一块的限高，不动停等协议：选项仍挂在发问的成员卡上，整轮停等仍在主轴。
 */
.ma-round-section-body.is-lane-body.is-choice-open {
  max-height: none;
  overflow-y: visible;
}

/* ===== 收口卡正文：线路分组 ===== */

/*
 * 收口正文：一段是整条平铺（单线 / 旧计划），两段起是真两路。
 * 组与组之间留出「换一路」的呼吸；组内行距与正文段一致。
 */
.ma-closing-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.ma-closing-lane {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

/*
 * 线路标题直接复用中栏线路块的轻样式（12px、次要色、无角标、无灰底），
 * 这里只补与首行之间的小间距，不另造一套视觉。
 */
.ma-closing-lane > .ma-round-lane-head {
  margin-bottom: 2px;
}

/* 成员行：名字在 strong 里加粗，「：」与结论用常规字重 */
.ma-closing-line {
  margin: 0;
  color: #1f2937;
  font-size: 14px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.ma-closing-name {
  font-weight: 650;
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

/* 超长检查原因：按钮只展开后半段，挂在正文下面、文件卡上面 */
.ma-round-more {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 8px;
}

.ma-round-more-toggle {
  border: none;
  background: transparent;
  padding: 0;
  color: #635bff;
  font-size: 13px;
  cursor: pointer;
}

.ma-round-more-text {
  margin: 4px 0 0;
  color: #1f2937;
  font-size: 14px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

/* 引用文件卡：和成员卡的文件行同一间距，不另做文字行 */
.ma-round-files {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
  margin-top: 8px;
}
</style>
