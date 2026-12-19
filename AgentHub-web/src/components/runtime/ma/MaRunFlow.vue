<template>
  <!--
    MA 运行页中栏：多轮问答流。所属域：runtime（展示层）。
    每一轮固定三部分，顺序与 Agent 管理页对话一致：
      1) 用户问题——右对齐气泡，就是普通对话的样子；
      2) 模型思考——保留原来的协作卡排版（路由 → 子 Agent），只显示执行过程，
         运行中会转圈；汇总（父模型结果合成）算在路由卡上，不单出「结论」卡；
      3) 模型回答——正文用 Markdown 直接给用户，与对话页同一套渲染。
    点击任一区块都把右栏切到该轮；思考链与工具明细一律留在右栏。
  -->
  <div class="ma-flow">
    <div ref="scroller" class="ma-flow__scroll">
      <div v-if="!groups.length" class="ma-flow__empty">
        <h3>开始运行</h3>
        <p>在下方输入问题。左侧可切换历史会话；每一轮的思考过程与回答会按顺序排在这里。</p>
      </div>

      <section
        v-for="group in groups"
        :key="group.key"
        class="ma-turn"
        :class="{ 'is-selected': group.key === selectedKey }"
      >
        <!-- 1) 用户问题：与对话页一致，靠右气泡；点它即把右栏切到本轮 -->
        <div
          v-if="group.question || userAttachments(group).length"
          class="ma-turn__ask"
          @click="emit('select', group.key)"
        >
          <div class="ma-turn__stack">
            <UserAttachmentStrip v-if="userAttachments(group).length" :items="userAttachments(group)" />
            <div v-if="group.question" class="ma-turn__bubble" :title="group.question">
              <span>{{ group.question }}</span>
            </div>
          </div>
        </div>

        <!-- 连接断开：只能等落库，如实提示，不假装还在收增量 -->
        <p v-if="group.status === 'running' && detached" class="ma-turn__detached">
          连接已断开，等待本轮结束
        </p>

        <!--
          方案本轮计划：名单进度挂在方案头上 + 每位成员自己的署名消息 + 方案主短交接。
          与对话页走同一份投影（buildMaRoundConversation），不再出「执行计划」大卡，
          也不在对话里画路由 / 命中 / 派发卡片；选项随询问者那条消息原位收口。
        -->
        <div
          v-if="schemeRoundOf(group)"
          class="ma-turn__round chat is-workbench"
          @click="emit('select', group.key)"
        >
          <MaRoundTurn
            :turn="group.assistant!"
            :conversation="schemeRoundOf(group)!"
            :choice-enabled="!choiceDisabled(group)"
            :renames="renamesOfTurn(conflictKeyOf(group))"
            :page-active="pageActive"
            @choose="(option, choiceEventId) => onRoundChoose(group, option, choiceEventId)"
            @other="focusComposer"
          />
        </div>

        <!--
          非方案计划的轮次（单专家 / 工作流 / 已结束的旧会话）保持原有协作卡 + 汇总回答。
          方案段准入只看 {@link schemeRoundOf}（方案成员名单 / 方案身份 / 带 planId 的步骤）：
          命中就只画方案段，未命中（单专家 / 纯工作流）照旧画协作卡，
          不再用「进行中就藏旧卡」这类过渡条件去填空拍。

          方案运行页（schemeRun）例外：本页每一轮都是方案自己为根，计划帧晚于入口帧、
          判路由思考先到，旧分支一旦参与就会先闪一下「路由 / 运行中」。
          因此这里整段不渲染旧卡，空白也不抢先画错东西。
        -->
        <template v-else-if="!schemeRun">
          <!-- 2) 模型思考：直接铺协作卡（路由 → 子 Agent），不再单独加「运行」标题行 -->
          <div v-if="group.cards.length" class="ma-run" @click="emit('select', group.key)">
            <div class="ma-run__cards">
              <!--
                多成员计划：每位成员的正文跟在**自己的卡**下面，读者一眼看出是谁写的；
                没有拆出正文的轮次（单专家 / 旧会话）仍走下方统一「模型回答」，行为不变。
              -->
              <div v-for="card in group.cards" :key="card.key" class="ma-run__item">
                <MaRunCard :card="card" :page-active="pageActive" />
                <div
                  v-if="card.answer"
                  class="md answer ma-run__member-answer"
                  :class="{ 'is-table-scroll': answerClampOf(card.answer) === 'table' }"
                  v-html="cardMarkdown(group, card)"
                />
              </div>
            </div>
          </div>

          <!-- 3) 模型回答：正文直接用 Markdown 给到用户，与对话页同一套渲染 -->
          <div v-if="group.answer" class="ma-turn__answer" @click="emit('select', group.key)">
            <div
              class="md answer"
              :class="{ 'is-table-scroll': answerClampOf(group.answer) === 'table' }"
              v-html="markdown(group)"
            />
            <span v-if="group.status === 'running'" class="ma-turn__caret">|</span>
          </div>

          <!--
            停等选项：与主页 / 工作流共用 ChoiceChips，不另做一套点选交互。
            只有最后一轮、仍在等待、且没有在发送时可点；已答复时画回执而不是按钮。
            方案本轮计划的选项已挂在询问者消息里，不会落到这里。
          -->
          <div v-if="group.choice" class="ma-turn__choice chat is-workbench" @click.stop>
            <ChoiceChips
              :question="group.choice.question"
              :options="group.choice.options"
              :reply="group.choice.reply"
              :waiting="group.choice.waiting === true"
              :disabled="choiceDisabled(group)"
              @choose="(option) => onChoose(group, option, group.choice?.eventId)"
              @other="focusComposer"
            />
          </div>
        </template>

        <!--
          方案运行页没有成员消息可投影（旧方案 / 计划开关关闭 / 名单还没开跑）：
          正文与选项仍在方案头下面给全，绝不回落到旧的路由 / 运行中协作卡。
          已有成员消息时不走这里：正文与选项已挂在各自署名消息上，避免重复。
        -->
        <template v-if="schemeRun && !hasMemberMessages(group)">
          <div v-if="group.answer" class="ma-turn__answer" @click="emit('select', group.key)">
            <div
              class="md answer"
              :class="{ 'is-table-scroll': answerClampOf(group.answer) === 'table' }"
              v-html="markdown(group)"
            />
            <span v-if="group.status === 'running'" class="ma-turn__caret">|</span>
          </div>
          <div v-if="group.choice" class="ma-turn__choice chat is-workbench" @click.stop>
            <ChoiceChips
              :question="group.choice.question"
              :options="group.choice.options"
              :reply="group.choice.reply"
              :waiting="group.choice.waiting === true"
              :disabled="choiceDisabled(group)"
              @choose="(option) => onChoose(group, option, group.choice?.eventId)"
              @other="focusComposer"
            />
          </div>
        </template>

        <p
          v-for="(err, index) in errorsToShow(group)"
          :key="`e-${index}`"
          class="ma-turn__error"
          @click="emit('select', group.key)"
        >
          {{ err }}
        </p>

        <!-- 还在跑且还没有正文：只给一句状态，不编造内容；方案页不铺旧提示 -->
        <p
          v-if="group.status === 'running' && !schemeRun && !schemeRoundOf(group) && !hasVisibleContent(group) && !errorsOf(group).length"
          class="ma-turn__pending"
        >
          思考中…
        </p>

        <!--
          挂在「写出该文件的这一轮」的平台冲突选项卡：与对话页共用同一个组件与同一份投影。
          不挂成员、不进结束汇总，也不触发停等 / HOLD；选完的回执留在本轮，不跟到新轮末尾。
        -->
        <div v-if="conflictChoicesOf(conflictKeyOf(group)).length" class="ma-flow__conflict">
          <WorkspaceConflictChoiceCard
            v-for="entry in conflictChoicesOf(conflictKeyOf(group))"
            :key="entry.key"
            :logical-path="entry.path"
            :signature="entry.signature"
            :turn-key="conflictKeyOf(group)"
            :group="entry.group"
            :receipt="entry.receipt"
            :disabled="sending || detached"
          />
        </div>
      </section>
    </div>

    <!-- 输入条复用 ChatPanel 待发列表：附件、拖入、粘贴、麦克风与首页同一份代码 -->
    <ChatPanel
      ref="composerRef"
      class="ma-flow__composer-panel"
      skin="workbench"
      composer-only
      entry-composer
      :turns="[]"
      :sending="sending"
      :can-send="canSend"
      :can-stop="canStop"
      :session-ready="sessionReady"
      :blocked-hint="blockedHint"
      :detached="detached"
      :vision-enabled="false"
      :asr-enabled="false"
      :tts-enabled="false"
      @send="onSend"
      @stop="emit('stop')"
    />
  </div>
</template>

<script setup lang="ts">
/**
 * MA 运行页中栏多轮问答流。所属域：runtime（展示层）。
 *
 * <p>职责：把 {@link MaRunGroup} 按「问题 → 思考 → 回答」三段铺开，并把「点哪一轮」
 * 交回父组件；自身只负责滚动、选中态与输入区，不发任何请求。
 *
 * <p>约束：
 * - 卡片内容由 maRunView 归纳，本组件不读 spans 明细，思考链与工具正文留在右栏；
 * - 思考段只显示执行过程（含运行中状态），汇总算在路由卡上，不单出结论卡；
 * - 多成员计划轮次里，每位成员的正文挂在**自己的卡**下面（谁写的看得出来），
 *   其余轮次仍合并成下方「模型回答」；
 * - 回答段与 Agent 管理页对话同一套 Markdown 渲染，正文直接给用户；
 * - 新内容到达时只在「用户仍在看最后一轮」的情况下自动滚到底，避免打断回看；
 * - 输入条复用 ChatPanel，不另起第三套待发列表。
 */
import { computed, inject, nextTick, onMounted, ref, watch } from 'vue'
import type { MaRunGroup } from '@/components/runtime/ma/maRunView'
import {
  buildMaRoundConversation,
  type MaRoundConversation
} from '@/components/runtime/ma/maRoundConversation'
import MaRoundTurn from '@/components/runtime/ma/MaRoundTurn.vue'
import MaRunCard from '@/components/runtime/ma/MaRunCard.vue'
import ChatPanel from '@/components/runtime/ChatPanel.vue'
import WorkspaceConflictChoiceCard from '@/components/runtime/WorkspaceConflictChoiceCard.vue'
import {
  WORKSPACE_CONFLICT_KEY,
  buildConflictChoicesByTurn,
  conflictGroupsOf,
  conflictTurnsOf,
  fileNamesOfTurn,
  renamesForTurnOf,
  type WorkspaceConflictChoiceEntry,
  type WorkspaceConflictTurnView
} from '@/components/runtime/workspaceConflictContext'
import type { WorkspaceConflictRenameView } from '@/api/runtime'
import type { ChatTurn } from '@/types/runtime'
import ChoiceChips from '@/components/runtime/workbench/chat/ChoiceChips.vue'
import UserAttachmentStrip from '@/components/runtime/UserAttachmentStrip.vue'
import { type OutgoingFile, type UserAttachmentView } from '@/components/runtime/userMessageImages'
import { renderMarkdownMemo } from '@/utils/simpleMarkdown'
import { answerClampOf } from '@/components/runtime/workbench/workbenchContentBox'
import {
  createFollowScrollState,
  followScrollElement,
  resetFollowScrollState,
  type FollowScrollState
} from '@/components/runtime/chatFollow'

const props = defineProps<{
  /** 全部运行轮次，按提问顺序 */
  groups: MaRunGroup[]
  /** 当前选中的轮次 key；右栏绑定它 */
  selectedKey: string
  /** 本轮是否正在执行（发送 / 续订） */
  sending: boolean
  /** 是否有运行权限 */
  canSend: boolean
  /**
   * 本轮是否可停止。与工作台共用一条判定（{@code sessionProgress.canStopRun}），
   * 刷新后仍在续跑也为真；为真时输入区显示停止而不是发送。
   */
  canStop?: boolean
  /** 当前会话是否可继续发送 */
  sessionReady: boolean
  /** 不能发送时的说明 */
  blockedHint?: string
  /** 是否已与后端断开、只能等落库 */
  detached?: boolean
  /**
   * 本页是否以方案自己为根（MA 运行页的虚拟根入口）。
   *
   * <p>为真时每一轮都按方案段投影：计划帧到达前不画旧的路由 / 子 Agent 协作卡，
   * 避免开跑、点选续跑、刷新回放时先闪旧卡再切新样式。
   * 绑根 Agent 运行页（没有本轮名单）仍为假，保持原有协作卡。
   */
  schemeRun?: boolean
  /**
   * 页签是否在前台。MA 运行页 KeepAlive 失活时为 false，只停卡片秒表。
   * 缺省视为在前台。
   */
  pageActive?: boolean
}>()

const emit = defineEmits<{
  /** 选中某一轮：右栏跟随切换 */
  select: [key: string]
  /** 发送用户输入；附件与首页同一协议 */
  send: [content: string, images?: string[], files?: OutgoingFile[], order?: Array<'image' | 'file'>]
  /** 运行中点停止；处理仍由父组件（会话取消接口）负责 */
  stop: []
  /** 用户点了停等选项：回传所属助手轮 key、option id 与文案，父组件按「同一轮续跑」发送 */
  'choice-selected': [turnKey: string, optionId: string, label: string, choiceEventId?: number]
}>()

/** 缺省视为在前台：未传时卡片秒表保持原行为。 */
const pageActive = computed(() => props.pageActive !== false)

const scroller = ref<HTMLElement>()
/** 中栏输入条：点「其它」时把焦点送回输入框，与主页同一交互 */
const composerRef = ref<InstanceType<typeof ChatPanel>>()
/** 中栏跟滚状态：内容变高不能误判成用户上翻 */
const followState: FollowScrollState = createFollowScrollState()
/** 距底部多少像素内仍算「在底部」：略大于一行，避免轻微抖动就停止跟随 */
const FOLLOW_THRESHOLD_PX = 80

/** 最后一轮 key：决定新内容到达时是否自动跟随滚动 */
const lastKey = computed(() => props.groups[props.groups.length - 1]?.key ?? '')

/** 冲突上下文：由 MA 调试页 / 对话页的会话容器 provide，两边同一份。 */
const conflictContext = inject(WORKSPACE_CONFLICT_KEY, null)

/**
 * 冲突投影用的轮次键：与对话页一样用「助手轮」的稳定键。
 *
 * <p>MA 运行页的分组键是 `user-<用户轮>` / `assistant-<助手轮>`，而会话正本里的回执
 * 事件落在助手轮上。若继续用分组键锚定，刷新后回执会找不到自己那一轮；
 * 统一换成助手轮键，实时与回放才是同一套投影。
 *
 * @param group 运行轮次
 * @return 助手轮键；还没有助手轮时退回分组键
 */
function conflictKeyOf(group: MaRunGroup): string {
  return group.assistant?.key || group.key
}

/**
 * 运行轮次视图：冲突选项卡按「哪一轮写出该路径」挂回原轮，并带上正本里的回执 / 改名。
 *
 * <p>与 ChatPanel 共用同一份口径；MA 运行页只有助手轮，统一按 assistant 处理。
 */
const turnConflictViews = computed(() => {
  const assistantTurns = props.groups
    .map((group) => group.assistant)
    .filter((turn): turn is ChatTurn => !!turn)
  return new Map(conflictTurnsOf(assistantTurns).map((view) => [view.key, view]))
})

/**
 * 每轮的冲突投影输入：键用助手轮键，正本回执与改名随轮带上。
 */
const conflictTurns = computed<WorkspaceConflictTurnView[]>(() => props.groups.map((group) => {
  const key = conflictKeyOf(group)
  const view = turnConflictViews.value.get(key)
  return {
    key,
    role: 'assistant',
    fileNames: fileNamesOfTurn(group.assistant),
    receipts: view?.receipts,
    renames: view?.renames
  }
}))

/**
 * 按轮次投影的平台冲突选项卡：未解除的冲突组 + 已选回执。
 *
 * <p>与 ChatPanel 同一口径：待选组挂回写出该文件的那一轮，回执固定留在作出选择的那一轮；
 * 同一路径在新一轮再次冲突时，旧回执与旧冲突不会跟着搬到新轮末尾。
 */
const conflictEntriesByTurn = computed(() => buildConflictChoicesByTurn(
  conflictTurns.value,
  conflictGroupsOf(conflictContext?.groups.value),
  conflictContext?.receipts.value || {}
))

/**
 * 某一轮要画的冲突条目。
 *
 * @param turnKey 运行轮次稳定键
 * @return 该轮的条目；没有冲突时为空数组
 */
function conflictChoicesOf(turnKey: string): WorkspaceConflictChoiceEntry[] {
  return conflictEntriesByTurn.value.get(turnKey) || []
}

/**
 * 某一轮产物行使用的改名映射：优先用该轮从会话正本重建的映射，
 * 再退回刚选完的页面快照，最后才用接口当前值。
 *
 * @param turnKey 运行轮次稳定键（助手轮键）
 * @return 该轮使用的映射；没有时为空数组
 */
function renamesOfTurn(turnKey: string): WorkspaceConflictRenameView[] {
  const view = turnConflictViews.value.get(turnKey)
  return renamesForTurnOf(
    conflictContext?.roundRenames?.value,
    turnKey,
    conflictContext?.renames?.value || [],
    view?.renames
  )
}

/**
 * 本轮的失败块：与对话页一致，失败正文用红字单独给出，不混进回答。
 *
 * @param group 运行轮次
 * @return 失败说明列表；没有失败返回空数组
 */
function errorsOf(group: MaRunGroup): string[] {
  return (group.assistant?.blocks ?? [])
    .filter((block) => block.kind === 'error')
    .map((block) => (block.text || '').trim())
    .filter(Boolean)
}

/**
 * 方案本轮计划的对话投影：按 group.key 缓存，模板与滚动签名共用同一份。
 *
 * <p>命中口径与对话页同一条纯函数：计划带成员 / 光标、或块上已有方案身份即算。
 * 方案运行页额外传 {@code expectScheme}：虚拟根没有方案身份块，计划帧又要等判路由，
 * 只按块判准入会让开跑后的这段路落到旧协作卡；放宽准入后入口帧一到就出方案头，
 * 计划到了再原位补名单。单专家 / 工作流 / 旧会话仍返回 undefined。
 */
const schemeRounds = computed(() => {
  const map = new Map<string, MaRoundConversation>()
  for (const group of props.groups) {
    if (!group.assistant) {
      continue
    }
    const round = buildMaRoundConversation({
      turn: group.assistant,
      plan: group.plan,
      expectScheme: props.schemeRun === true
    })
    if (round) {
      map.set(group.key, round)
    }
  }
  return map
})

/**
 * 取本轮方案计划的对话投影。
 *
 * @param group 运行轮次
 * @return 投影；不是方案计划轮次时 undefined
 */
function schemeRoundOf(group: MaRunGroup): MaRoundConversation | undefined {
  return schemeRounds.value.get(group.key)
}

/**
 * 本轮投影里是否已经有成员署名消息（方案头占位不算）。
 *
 * <p>方案运行页据此判断「正文 / 选项是否已挂进成员卡」：没有成员消息时
 * 仍要把整轮正文与选项补在方案头下面，不能因为走方案段就吞掉内容。
 *
 * @param group 运行轮次
 * @return true 表示已有成员消息
 */
function hasMemberMessages(group: MaRunGroup): boolean {
  return schemeRoundOf(group)?.messages.some((message) => message.kind === 'member') === true
}

/**
 * 本轮是否已有任何可读内容（成员正文 / 汇总回答 / 计划成员消息）。
 *
 * <p>「思考中…」只在真的一片空白时出现，不能盖在已经流出的成员消息上。
 *
 * @param group 运行轮次
 * @return true 表示已经有内容
 */
function hasVisibleContent(group: MaRunGroup): boolean {
  if ((group.answer || '').trim()) {
    return true
  }
  if (schemeRoundOf(group)?.messages.length) {
    return true
  }
  return group.cards.some((card) => !!(card.answer || '').trim())
}

/**
 * 本轮要单列的失败说明。
 *
 * <p>方案轮次的失败已经挂进对应成员 / 方案主的署名消息，这里不再重复画一遍；
 * 只剩进度、没有任何消息时才退回原来的整轮失败行，避免失败被吞掉。
 *
 * @param group 运行轮次
 * @return 要显示的失败说明
 */
function errorsToShow(group: MaRunGroup): string[] {
  // 只有真正有成员署名消息时才把失败收进成员卡；方案头占位不算，否则失败会被吞掉
  if (hasMemberMessages(group)) {
    return []
  }
  return errorsOf(group)
}

/**
 * 本轮选项是否禁止点击：只在最后一轮、仍在等待、且不在发送 / 断线时开放。
 *
 * @param group 运行轮次
 * @return true 表示置灰
 */
function choiceDisabled(group: MaRunGroup): boolean {
  if (props.sending || props.detached) {
    return true
  }
  if (group.key !== lastKey.value) {
    return true
  }
  return group.choice?.waiting !== true
}

/**
 * 点选项：把所属助手轮、后端 option id 与文案交回父组件，由它走与主页相同的「回复续跑」。
 *
 * <p>带上轮次 key 的原因：试跑页要在等待中的那一轮原位续跑，不能再新开一张用户气泡 +
 * 助手轮（那样计划卡会出现第二张）。
 *
 * @param group          选项所在的运行轮次
 * @param option         被点中的选项
 * @param choiceEventId  被点选项卡的 CHOICE 事件主键；可空
 */
function onChoose(group: MaRunGroup, option: { id: string; label: string }, choiceEventId?: number) {
  emit('choice-selected', group.assistant?.key || '', option.id, option.label, choiceEventId)
}

/**
 * 方案本轮计划里的选项：与其它轮次走同一个续跑出口，不另开协议。
 *
 * @param group         选项所在的运行轮次
 * @param option        被点中的选项（成员卡直接回传原始 option）
 * @param choiceEventId 被点选项卡的 CHOICE 事件主键；可空
 */
function onRoundChoose(group: MaRunGroup, option: { id: string; label: string }, choiceEventId?: number) {
  onChoose(group, option, choiceEventId)
}

/** 点「其它 / 自填」：只聚焦输入框，不提交任何文案。 */
function focusComposer() {
  composerRef.value?.focusComposer()
}

/**
 * 回答正文渲染：流式时用流式渲染（未闭合的代码块也能看），结束后用普通渲染。
 *
 * <p>带位置键缓存：汇总改流式后正文每帧都在变，同内容重复解析会把中栏拖卡；
 * 缓存键按轮次隔离，与 ChatPanel 的槽位缓存互不干扰。
 *
 * @param group 运行轮次
 * @return HTML 字符串
 */
function markdown(group: MaRunGroup): string {
  return renderMarkdownMemo(`ma-answer-${group.key}`, group.answer, group.status === 'running')
}

/**
 * 单张成员卡的正文渲染：与整段回答同一套渲染，缓存键按轮次 + 卡片隔离。
 *
 * @param group 运行轮次
 * @param card  该成员卡
 * @return HTML 字符串
 */
function cardMarkdown(group: MaRunGroup, card: { key: string; answer?: string }): string {
  return renderMarkdownMemo(
    `ma-member-${group.key}-${card.key}`,
    card.answer || '',
    group.status === 'running'
  )
}

/** 按当前跟滚状态钉到底：用户上翻后不拽回，滚回底部附近自动恢复 */
function scrollToBottom() {
  const element = scroller.value
  if (element) {
    followScrollElement(element, followState, FOLLOW_THRESHOLD_PX)
  }
}

/** 切会话 / 首屏：无论之前是否上翻，都强制回到底部 */
function forceScrollToBottom() {
  resetFollowScrollState(followState)
  scrollToBottom()
}

/**
 * 内容签名：只包含轮数、卡片数、状态与回答长度，不包含每秒变化的耗时。
 * 用它在「有新卡 / 状态变化 / 正文增长」时滚到底，而不是每秒都触发滚动。
 */
const scrollSignature = computed(() =>
  props.groups
    .map((group) => {
      const round = schemeRoundOf(group)
      /*
       * 方案轮次的实际视觉内容在成员消息里（正文 / 文件 / 选项），
       * 只把进度状态与各条消息长度卷进签名，流式增量才能继续跟到底。
       */
      const roundSignature = round
        ? `${round.progress.map((step) => step.state).join('')}/${round.messages
            .map((message) => `${message.card.answer.length}:${message.card.files.length}:${message.choice?.reply || ''}:${message.choice?.options.length ?? 0}`)
            .join(',')}`
        : ''
      return `${group.key}:${group.plan ? `${group.plan.planId}:${group.plan.state}:${group.plan.cursor?.stepIndex ?? 0}` : ''}:${group.cards.length}:${group.cards.map((card) => `${card.status}/${(card.answer || '').length}`).join(',')}:${group.status}:${group.answer.length}:${roundSignature}`
    })
    .join('|')
)

// 新内容到达：用户仍停在最后一轮时自动跟随；正在回看旧轮则不打扰
watch(scrollSignature, async () => {
  if (props.selectedKey && props.selectedKey !== lastKey.value) {
    return
  }
  await nextTick()
  scrollToBottom()
})

onMounted(() => {
  void nextTick().then(forceScrollToBottom)
})

/**
 * 本轮用户气泡附件。只发文件时没有文字，附件仍要能看见。
 *
 * @param group 运行轮次
 * @return 图和文件
 */
function userAttachments(group: MaRunGroup): UserAttachmentView[] {
  const turn = group.userTurn
  if (turn?.attachments?.length) {
    return turn.attachments
  }
  return (turn?.images || []).map((url) => ({ kind: 'image' as const, url }))
}

/**
 * 转发 ChatPanel 的发送。空内容但有附件也要发出去。
 */
function onSend(
  content: string,
  images?: string[],
  files?: OutgoingFile[],
  order?: Array<'image' | 'file'>
) {
  emit('send', content, images, files, order)
}
</script>

<style scoped>
/* 只靠 flex:1 撑满中栏剩余高度；写死 100% 会在上方有告警/待批准卡片时把输入区顶出视口 */
.ma-flow {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
}

.ma-flow__scroll {
  flex: 1;
  min-height: 0;
  padding-right: 4px;
  overflow: auto;
}

.ma-flow__empty {
  padding: 48px 12px;
  color: var(--ah-text-secondary);
  text-align: center;
}

.ma-flow__empty h3 {
  margin: 0 0 8px;
  color: var(--ah-text);
  font-size: 18px;
}

.ma-flow__empty p {
  margin: 0;
  font-size: 13px;
}

/* 一轮：三段之间用间距分隔，不套大框，避免把问答又框成一张卡 */
.ma-turn {
  margin-bottom: 20px;
}

/* 1) 用户问题：与对话页一致，靠右气泡，最大 78% 宽 */
.ma-turn__ask {
  display: flex;
  justify-content: flex-end;
  cursor: pointer;
}

.ma-turn__stack {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 8px;
  max-width: 78%;
}

.ma-turn__bubble {
  /* 与对话页同一套：短句按内容撑开成一行，上限是外层 78%，不再套第二层百分比。 */
  width: fit-content;
  max-width: 100%;
  padding: 10px 12px;
  background: #efeefe;
  border-radius: 12px;
  color: var(--ah-text, #1f2430);
  font-size: 13px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: normal;
  overflow-wrap: break-word;
}

.ma-turn__files {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ma-turn__files + span {
  display: block;
  margin-top: 8px;
}

.ma-turn__image {
  max-width: 220px;
  max-height: 160px;
  border-radius: 8px;
}

.ma-turn__file {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 8px;
  background: #fff;
  color: inherit;
  text-decoration: none;
}

/* 选中态：只加一层极浅描边，不动气泡配色，保持「普通对话」的观感 */
.ma-turn.is-selected .ma-turn__bubble {
  box-shadow: 0 0 0 1px #cdc6ff;
}

.ma-turn__detached {
  margin: 6px 0 0;
  color: var(--el-color-warning, #b54708);
  font-size: 12px;
  line-height: 1.5;
  text-align: right;
}

/*
 * 方案本轮计划：问题下方直接是名单进度与成员消息，与用户气泡拉开一点距离。
 * 不再包一层大卡，也不在这里改选项交互。
 */
.ma-turn__round {
  margin-top: 12px;
  cursor: pointer;
}

/* 停等选项：与主页同一套芯片，只补一点与上方内容的间距 */
.ma-turn__choice {
  margin-top: 4px;
}

/* 2) 模型思考：无外框、无左侧缩进，与提问拉开距离；块内只有路由 / 子 Agent 卡 */
.ma-run {
  margin-top: 12px;
  cursor: pointer;
}

/* 卡片纵向 flex-col：中栏主宽，卡片本身不横排 */
.ma-run__cards {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

/* 一张卡 + 它自己的正文：同一成员的正文紧跟卡片，与下一位拉开 8px */
.ma-run__item {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}

/* 成员正文：与「模型回答」同一套 .md 口径，只收掉顶部外边距并给左侧对齐缩进 */
.ma-run__member-answer {
  margin: 0 0 0 16px;
  cursor: pointer;
}

/* 3) 模型回答：左对齐正文，与对话页 answer 区一致，不加气泡底色 */
.ma-turn__answer {
  position: relative;
  margin-top: 12px;
  cursor: pointer;
}

/* 与对话页同一口径：含表时最高约一屏，在回答框内滚动，短回答不设限 */
.md.answer.is-table-scroll {
  max-height: 70vh;
  overflow: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
}

.ma-turn__caret {
  color: var(--ah-primary, #635bff);
}

.ma-turn__error {
  margin: 8px 0 0;
  color: var(--el-color-danger);
  font-size: 13px;
  line-height: 1.6;
}

.ma-turn__pending {
  margin: 8px 0 0;
  color: var(--ah-text-muted, #9ca3af);
  font-size: 13px;
}

/* Markdown 正文：与 ChatPanel 的 .md 口径一致（标题 / 引用 / 列表 / 代码 / 表格 / 链接） */
.md {
  color: var(--ah-text, #1f2430);
  font-size: 13px;
  line-height: 1.7;
  word-break: break-word;
}

.md :deep(h1),
.md :deep(h2),
.md :deep(h3),
.md :deep(h4),
.md :deep(h5),
.md :deep(h6) {
  margin: 0.4em 0 0.25em;
  font-weight: 650;
  line-height: 1.35;
}

.md :deep(h1) {
  font-size: 17px;
}

.md :deep(h2) {
  font-size: 16px;
}

.md :deep(h3) {
  font-size: 15px;
}

.md :deep(h4) {
  font-size: 14px;
}

.md :deep(h5),
.md :deep(h6) {
  font-size: 13px;
}

/* 引用块：左侧竖线弱化，别抢正文注意力 */
.md :deep(blockquote) {
  margin: 0.45em 0;
  padding: 2px 0 2px 10px;
  border-left: 3px solid #d8dce8;
  color: var(--ah-text-secondary, #6b7280);
}

.md :deep(hr) {
  margin: 0.8em 0;
  border: none;
  border-top: 1px solid #e5e7ef;
}

.md :deep(a) {
  color: #635bff;
  text-decoration: none;
}

.md :deep(a:hover) {
  text-decoration: underline;
}

.md :deep(img) {
  max-width: 100%;
  height: auto;
  border-radius: 8px;
}

.md :deep(p) {
  margin: 0.35em 0;
}

.md :deep(ul),
.md :deep(ol) {
  margin: 0.35em 0;
  padding-left: 1.2em;
}

.md :deep(pre) {
  margin: 0.4em 0;
  padding: 8px 10px;
  overflow: auto;
  border-radius: 8px;
  background: #eef0f6;
}

.md :deep(code) {
  font-family: ui-monospace, Consolas, monospace;
}

.md :deep(.md-table-wrap) {
  display: block;
  max-width: 100%;
  margin: 0.45em 0;
  overflow-x: auto;
}

.md :deep(.md-table) {
  display: table;
  width: auto;
  max-width: 100%;
  border-collapse: collapse;
  border: 1px solid #d0d5dd;
  background: #fff;
  font-size: 13px;
  line-height: 1.45;
}

.md :deep(.md-table th),
.md :deep(.md-table td) {
  padding: 6px 10px;
  border: 1px solid #d0d5dd;
  text-align: left;
  vertical-align: top;
  white-space: normal;
}

.md :deep(.md-table th) {
  background: #f3f4f8;
  font-weight: 600;
}

.ma-flow__composer-panel {
  flex: none;
  width: 100%;
  margin-top: 12px;
}
</style>
