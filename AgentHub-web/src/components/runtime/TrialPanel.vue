<template>
  <!--
    工作台是独立入口（无 Agent / 方案归属），状态与请求在 useWorkbenchChat；
    本组件只做分支，调试三态（page / drawer / ma）的模板与行为完全不动。
  -->
  <WorkbenchChat v-if="variant === 'workbench'" :page-active="pageActive" />
  <div v-else class="trial" :class="variant">
    <section v-if="variant === 'page'" class="picker-bar">
      <el-select v-model="pickedId" filterable placeholder="选择启用中的 Agent" class="agent-select">
        <el-option v-for="item in agents" :key="item.id" :label="item.name" :value="item.id" />
      </el-select>
      <el-tag
        v-if="shown.runMode"
        size="small"
        effect="plain"
        :type="shown.runMode === 'ROUTER' ? 'warning' : shown.runMode === 'PLAN_AND_EXECUTE' ? 'success' : 'primary'"
      >
        {{ runModeLabel(shown.runMode) }}
      </el-tag>
      <!-- 本次运行实际隔离形态：容器后端还是降级后的目录隔离；只做展示，不改交互 -->
      <el-tag
        v-if="session?.sandboxMode"
        size="small"
        effect="plain"
        :type="session.sandboxMode === 'CONTAINER' ? 'success' : 'info'"
      >
        {{ session.sandboxMode === 'CONTAINER' ? '容器隔离' : '目录隔离' }}
      </el-tag>
    </section>

    <el-empty v-if="variant === 'drawer' && !ownerId" description="请先选择一个 Agent" />

    <!--
      MA 运行页走三栏：左会话 / 中协作流 / 右执行链路；
      其余入口仍是原来的「左会话 + 右对话」两栏，不做任何视觉改动。
    -->
    <div v-else class="split" :class="{ 'split--ma': variant === 'ma' }">
      <!--
        左栏「历史会话」：纯展示子组件，分组/文案/执行中判定仍由本组件计算，
        拆分只搬模板与样式，不改会话生命周期与轮询行为。
      -->
      <TrialSessionList
        :groups="historyGroups"
        :active-id="session?.id"
        :owner-id="ownerId"
        :can-create="!!ownerId"
        :can-run="canRun"
        :session="session"
        :sending="sending"
        :resuming="resuming"
        :history-loading="historyLoading"
        :has-more="historyHasMore"
        :loading-more="historyLoadingMore"
        :is-temp="isTempSession"
        :is-running="isRowRunning"
        :title-of="sessionTitle"
        :subtitle-of="sessionSubtitle"
        :tooltip-of="sessionTooltip"
        @create="createSession"
        @clear="clearCurrent"
        @open="openHistory"
        @command="onSessionCommand"
        @load-more="loadMoreHistory"
      />

      <!--
        MA 运行页中栏：业务协作流。每轮固定「路由 → 子 Agent → 结论」，
        子 Agent 卡只给名/状态/耗时，思维链与工具明细留在右栏。
      -->
      <section v-if="variant === 'ma'" class="ma-center">
        <el-alert v-if="pageError" :title="pageError" type="error" show-icon :closable="false" class="block-alert" />
        <!--
          MA 中栏与对话栏各需要一个待批条位置，模板原先完全重复两份；
          现统一收敛到 TrialChildPlanBar，状态仍在父组件（SSE / 刷新恢复接口驱动）。
        -->
        <TrialChildPlanBar
          v-if="childPending && canRun"
          :pending="childPending"
          :deciding="childDeciding"
          @decide="decideChildPlan"
        />
        <!--
          maId 根即「方案自己为根」：中栏从第一帧起就走方案段投影，
          不给路由 / 运行中旧协作卡留出闪一下的空拍（判路由的思考帧先到）。
        -->
        <MaRunFlow
          :groups="maGroups"
          :selected-key="selectedMaTurn"
          :sending="sending || resuming"
          :can-send="canRun"
          :can-stop="canStopRun"
          :session-ready="sessionReady"
          :blocked-hint="blockedHint"
          :detached="detached"
          :scheme-run="maMode"
          :page-active="pageActive"
          @select="selectedMaTurn = $event"
          @send="onMaSend"
          @stop="stopRun"
          @choice-selected="onChoiceSelected"
        />
      </section>

      <section v-else class="chat-col">
        <el-alert v-if="pageError" :title="pageError" type="error" show-icon :closable="false" class="block-alert" />
        <!--
          子专家计划待批准：根试跑暂停时由 SSE ma_child_plan_pending / 刷新恢复接口驱动。
          同时仅一个待批（后端单批准槽），因此这里只渲染一条，不排队多张卡片。
        -->
        <TrialChildPlanBar
          v-if="childPending && canRun"
          :pending="childPending"
          :deciding="childDeciding"
          @decide="decideChildPlan"
        />
        <ChatPanel
          :turns="turns"
          :sending="sending || resuming"
          :detached="detached"
          :can-send="canRun"
          :session-ready="sessionReady"
          :blocked-hint="blockedHint"
          :can-approve="canRun"
          :approving="approving"
          :vision-enabled="visionEnabled"
          :agent-id="maMode ? undefined : activeId"
          :asr-enabled="asrEnabled"
          :tts-enabled="ttsEnabled"
          :router-trace="routerTrace"
          :page-active="pageActive"
          @send="send"
          @stop="stopRun"
          @choice-selected="onChatChoiceSelected"
          @approve="approvePlan"
          @reject="rejectPlan"
          @refresh-router="reloadRouterTrace"
          @open-gantt="ganttVisible = true"
        />
      </section>

      <!-- MA 运行页右栏：固定约 500px，跟随中间选中的轮次；不折叠、不进抽屉 -->
      <aside v-if="variant === 'ma'" class="ma-chain-col">
        <MaRunChain
          :group="selectedMaGroup"
          :scheme-run="maMode"
          :round-plan-scheme="session?.roundPlanEnabled === true"
          :error="maTraceError"
          :loading="maTraceLoading"
          :can-view="maCanView"
          :page-active="pageActive"
        />
      </aside>
    </div>

    <!--
      详细甘特图抽屉：由对话流内紧凑时间线底部的「查看详细甘特图」触发。
      复用既有泳道正文（RouterExecutionCard），数据仍是同一份 obs span 树；
      未来要接「深色日志」时，在这里加第二个 Tab 即可，不必再改时间线。
    -->
    <el-drawer v-if="variant !== 'ma'" v-model="ganttVisible" title="编排详细 · 甘特图" size="680px" append-to-body>
      <RouterExecutionCard
        v-if="routerTrace?.model?.hasRouterTrace"
        :trace-data="routerTrace.model"
        :events="routerTrace.events"
        :spans="routerTrace.spans"
        :status="routerTraceActive ? 'running' : 'done'"
        :error="routerTrace?.error ?? ''"
        :loading="routerTrace?.loading === true"
        :trace-id="routerTrace?.traceId ?? ''"
        :session-id="routerTrace?.sessionId != null ? String(routerTrace.sessionId) : null"
        :default-expanded="true"
        :auto-collapse="false"
        @refresh="reloadRouterTrace"
      />
      <el-empty v-else description="本轮还没有可展示的编排追踪数据" />
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
/**
 * 试跑工作台。所属域：runtime。
 * 抽屉里左栏是当前用户、当前 Agent 的历史会话（按今日 / 7天内 / 30天内 / 更早分组），右栏是对话。
 * 点「新会话」= 仅前端顶插「新对话」临时条并清空右栏；不调创建接口、不落库。
 * 首条用户消息发送时再 create + 流式；临时条用返回的 session 转正。切历史/关页丢掉临时。
 * 「清空当前」只对已落库会话：删事件并重置轮次，会话和标题保留。
 */
import { computed, onBeforeUnmount, onMounted, provide, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  approveTrialPlan,
  cancelTrialSession,
  clearTrialSession,
  createMaTrialSession,
  createTrialSession,
  deleteTrialSession,
  getPendingChildPlan,
  getPendingTrialPlan,
  getTrialCapability,
  getTrialSession,
  listTrialAgents,
  listTrialEvents,
  listTrialLiveEvents,
  listWorkspaceConflicts,
  listWorkspaceRenames,
  renameWorkspaceConflicts,
  resolveWorkspaceConflict,
  type WorkspaceConflictGroupView,
  type WorkspaceConflictRenameView,
  newTrialIdempotencyKey,
  pageTrialSessions,
  rejectTrialPlan,
  renameTrialSession,
  streamTrialChoice,
  streamTrialMessage,
  type TrialChildPlanPendingChunk
} from '@/api/runtime'
import ChatPanel from '@/components/runtime/ChatPanel.vue'
import {
  WORKSPACE_CONFLICT_KEY,
  conflictGroupsOf,
  conflictRenamesOf,
  conflictSignatureOf,
  workspaceConflictReceiptOf,
  type WorkspaceConflictReceipts
} from '@/components/runtime/workspaceConflictContext'
import { pendingAttachments } from '@/components/runtime/userMessageImages'
import RouterExecutionCard from '@/components/runtime/RouterExecutionCard.vue'
import MaRunFlow from '@/components/runtime/ma/MaRunFlow.vue'
import MaRunChain from '@/components/runtime/ma/MaRunChain.vue'
import { buildMaRunGroups } from '@/components/runtime/ma/maRunView'
import {
  advancePlanState,
  appendChoice,
  appendError,
  appendFile,
  appendParticipantBegin,
  appendParticipantEnd,
  appendRoute,
  appendText,
  appendPreprocess,
  appendTool,
  appendVision,
  assistantTurn,
  choiceBlockByEventId,
  formatRelativeTime,
  hasOpenTurn,
  isCurrentWaitingChoice,
  markLiveTail,
  markRouterTrace,
  markWaitingChoiceReplied,
  turnAwaitingBroughtContent,
  openTurnStale,
  parseFile,
  parsePlan,
  parseStep,
  retractAssistantText,
  retractWaitingChoice,
  turnsFromEvents,
  upsertPlan,
  upsertStep
} from '@/components/runtime/trialMessages'
import { attachBroughtContent, foldNextMessageContentTurns } from '@/components/runtime/nextMessageContentTurns'
import { forgetTrialSession, recallTrialSession, rememberTrialSession } from '@/components/runtime/trialResume'
import {
  beginLive,
  bindLiveTurns,
  clearSnapshot,
  dropLive,
  finishLive,
  hasLiveStream,
  isTurnRunning,
  liveOf,
  loadSnapshot,
  markTurnRunning,
  saveSnapshot
} from '@/components/runtime/trialStream'
import { runModeLabel } from '@/composables/agentViewFlip'
import { useRouterLane } from '@/composables/useRouterLane'
import { useMaTurnTraces } from '@/composables/useMaTurnTraces'
import { useUserStore } from '@/stores/user'
import TrialChildPlanBar from '@/components/runtime/trial/TrialChildPlanBar.vue'
import TrialSessionList from '@/components/runtime/trial/TrialSessionList.vue'
import WorkbenchChat from '@/components/runtime/workbench/WorkbenchChat.vue'
import type { SessionGroup } from '@/components/runtime/trial/sessionGroup'
import { groupSessionsByDay, parseSessionTime } from '@/components/runtime/trial/sessionGroup'
import {
  canStopRun as canStopRunOf,
  rowShowsSpinner,
  sessionStillRunning,
  shouldResumeTurn
} from '@/components/runtime/sessionProgress'
import type { ChatTurn, TrialAgent, TrialEvent, TrialPlanView, TrialSession } from '@/types/runtime'

const props = withDefaults(
  defineProps<{
    /**
     * page：整页试跑；drawer：管理页右侧抽屉；ma：多智能体运行页三栏；
     * workbench：工作台正式对话（无归属，只做分支，逻辑在 WorkbenchChat）
     */
    variant?: 'page' | 'drawer' | 'ma' | 'workbench'
    /** 抽屉由外部指定当前 Agent；整页只当作初始选中 */
    agentId?: number
    runMode?: string
    /**
     * 虚拟根试跑归属的方案（MA-P2 刀2）。
     * 有它时不再按 agentId 建会话/拉列表，改走方案入口；与 agentId 互斥，优先 maId。
     */
    maId?: number
    /**
     * 宿主是否在前台。工作台 / 多智能体运行页是 KeepAlive 缓存根的子组件，
     * 收不到 onDeactivated，分别由 `views/workspace` 与 `views/ma/trial` 传入。
     * 运行抽屉关闭时由 `AgentTrialDrawer` 传 false。缺省 true：整页运行保持原行为。
     * 失活或抽屉关闭只停表，不清对话、不断直播。
     */
    pageActive?: boolean
  }>(),
  { variant: 'drawer', pageActive: true }
)

const user = useUserStore()
const canRun = computed(() => user.hasPerm('runtime:trial:run'))
const canList = computed(() => user.hasPerm('runtime:trial:list'))

const agents = ref<TrialAgent[]>([])
const pickedId = ref<number>()
const session = ref<TrialSession>()
const turns = ref<ChatTurn[]>([])
const history = ref<TrialSession[]>([])
/**
 * 本地已知会话（id → 会话），用于兜住「服务端列表暂时看不到」的行。
 * 主要是本轮进行中的会话：后端整轮结束才回写轮次与预览，列表接口会把它当空壳过滤掉。
 * 切走再切回、关面板再开都要靠它保住列表项，不能只依赖当前 session 一个变量。
 */
const knownSessions = ref<Map<number, TrialSession>>(new Map())
const pageError = ref('')
const sending = ref(false)
/** 用户已点停止。本轮后续增量不再把状态条拉回「工具执行中」 */
const userHalted = ref(false)
/**
 * 用户在哪一条会话上点的停止。
 *
 * <p>`userHalted` 是「当前这一轮已停」的闸门，若跨会话沿用，切到另一条还在跑的会话后
 * 停止按钮会一进来就置灰、点了也不发取消。这里记下所属会话，切到别的会话即复位。
 */
let haltedSessionId: number | undefined
/** 点停止前的阶段，接口拒绝时还原，避免一律写成工具执行 */
let haltedPhase = 'tool'
const historyLoading = ref(false)
/**
 * 历史会话分页状态。所属域：runtime（前端列表）。
 * 服务端已是真分页：total 是全量 COUNT，records 只给当前页。左栏触底 current++ 追加，
 * 不再出现「请求 size=100 却被裁成 20」的截断。
 */
const HISTORY_PAGE_SIZE = 50
/** 已加载到的页码；首屏重置为 1，追加成功才前进 */
const historyCurrent = ref(1)
/** 服务端全量条数（COUNT，不含 LIMIT），用于判断还有没有下一页 */
const historyTotal = ref(0)
/** 正在追加下一页。只驱动列表底部的 loading，不盖整栏 */
const historyLoadingMore = ref(false)
/**
 * 已从服务端取回的<b>原始</b>行数（含被前端判定为空壳而没展示的行）。
 * 用它（而不是 history.length）与 total 比较：否则空壳被滤掉后会被误判成「还没取完」而反复触底。
 */
const historyLoadedRows = ref(0)
/** 是否还有下一页：原始已取行数 < 服务端全量 */
const historyHasMore = computed(() => historyLoadedRows.value < historyTotal.value)
/** 列表请求令牌：切 Agent / 切方案 / 重新首屏都要作废在途请求，避免串列表 */
let historyToken = 0
/** 前端临时「新对话」：未发首问前可输入；不占库。 */
const draftReady = ref(false)
let restoring = false
/** 重进续订时的轮询定时器；关窗、切会话、发送前都要停。 */
let pollTimer: number | undefined
/** 会话标题补拉的定时器（后端异步生成，落库晚于 SSE 结束）。 */
let titleTimer: number | undefined
/** 标题补拉尚未完成的会话。抽屉关闭只停表，再打开还要按这个 id 接着补。 */
let pendingTitleSessionId: number | undefined
/** 批准执行期间的快照轮询句柄。抽屉关闭只 pause，不把批准请求本身停掉。 */
let approveWatcher: { stop: () => void; pause: () => void; resume: () => void } | undefined
/** 续订轮次令牌：每次开/停都自增，迟到的异步结果直接丢弃，避免串会话。 */
let pollToken = 0
/** 当前正在续订的会话 id。用于「续订只服务当前会话」的判断，切换会话即失效。 */
let resumingId: number | undefined
/**
 * 本轮续订的起始时刻。失活只停表、不清 resumingId，切回补拉仍用这个起点判断超时。
 */
let resumeStartedAt = 0
/** 上一拍已渲染的事件签名（条数 + 末尾 seq）。签名不变就不重放，避免每 2 秒整体重渲并强制滚到底。 */
let resumeSignature = ''
/** 当前会话是否正在续订。只绑当前会话，供按钮禁用与粉条状态。 */
const resuming = computed(() => {
  const id = session.value && !isTempSession(session.value) ? session.value.id : undefined
  return id != null && resumingId === id && isTurnRunning(id)
})

/** 计划批准/取消请求进行中。避免连点导致同一份计划被消费两次 */
const approving = ref(false)

/**
 * 编排根下当前待批的子专家计划。同一根同时只允许一个，因此只存一条；
 * 来源有两条：SSE {@code ma_child_plan_pending} 与刷新后的 child-pending 接口。
 */
const childPending = ref<TrialChildPlanPendingChunk | null>(null)
/** 子计划批准/拒绝请求进行中；只影响这两个按钮，不复用单 Agent 的 approving */
const childDeciding = ref(false)

/**
 * 当前会话是否处于「连接已断、只能等落库」的状态。
 * 整页刷新后本页已没有任何 SSE，后端又不落中间增量，
 * 此时轮询只能拿到旧事件；必须如实告诉用户，不能一直假装「思考中」。
 */
const detached = ref(false)

/** 仅前端临时会话 id，禁止拿去调删除/清空/事件接口。 */
const TEMP_SESSION_ID = -1

/** 重进续订的轮询间隔。后端思考/工具要等整轮结束才入库，故用短轮询而非 SSE。 */
const RESUME_POLL_MS = 2000
/**
 * 批准执行期间的轮询间隔。批准接口要跑完整轮才返回，
 * 期间只能靠「内存快照」把「第 N 步进行中」一点点取回来，所以比常规续订更勤。
 */
const APPROVE_POLL_MS = 1200
/** 续订上限。对齐后端 limits.timeout-ms 硬顶（20 分钟）再留缓冲，防止库里僵尸 RUNNING 让前端一直转。 */
const RESUME_MAX_MS = 1_260_000
/**
 * 自动续订的静默上限。末尾事件超过这个时间还没更新，就认为不是本轮（历史僵尸 RUNNING），
 * 只渲染已落库内容、不自动轮询；用户重新发问才接管。
 *
 * <p>必须大于平台整轮墙钟硬顶（20 分钟）：长思考 / 单次工具可能长时间不落新事件，
 * 沿用旧 10 分钟会把真在跑的长轮误判成僵尸。
 */
const RESUME_FRESH_MS = 21 * 60_000
/**
 * 「刚建会话、USER 事件还没落库」这个极短窗口的长度。
 * 在这段时间内即使 events 为空也按进行中处理，避免关窗重进正好卡在中间时右栏全空。
 */
const PENDING_FIRST_EVENT_MS = 2 * 60_000
/** 续订期间事件一直为空时的等待上限。超过就静默停止，避免这一轮其实没起来还空转满整轮上限。 */
const RESUME_EMPTY_MS = 45_000
/**
 * 首轮标题补拉的延迟点（毫秒）。
 * 标题在本轮请求内同步写库，正常情况 done 之后立刻拉一次就能拿到；
 * 这里按两次延迟重拉兜底（服务端列表缓存 / 写读时序异常），命中即停，避免一直轮询。
 */
const TITLE_REFRESH_DELAYS = [3000, 8000] as const
/** 打开会话的请求令牌：连点两个会话时丢弃迟到的响应，避免串台。 */
let openToken = 0

const activeId = computed(() =>
  props.variant === 'drawer' || props.variant === 'ma' ? props.agentId : pickedId.value
)
/** 虚拟根模式：有 maId 就按方案归属会话，不再依赖 Agent */
const maMode = computed(() => (props.maId ?? 0) > 0)
/**
 * 会话归属键：虚拟根＝方案 id，否则＝Agent id。
 * 左栏记忆、草稿壳、创建会话都只认这一个键，避免两条入口各写一套分支。
 */
const ownerId = computed(() => (maMode.value ? props.maId : activeId.value))

const shown = computed(() => {
  // 虚拟根恒为 ROUTER：方案只承载一层编排，没有其它运行模式
  if (maMode.value) {
    return { runMode: 'ROUTER' }
  }
  if (props.variant === 'drawer' || props.variant === 'ma') {
    return { runMode: props.runMode || '' }
  }
  const found = agents.value.find((item) => item.id === pickedId.value)
  return { runMode: found?.runMode || '' }
})

/**
 * 对话流内编排卡的数据源。
 * 只有 Router 且已落库的会话才取 trace：临时草稿没会话、P&E/ReAct 没有编排泳道。
 */
const routerSessionId = computed(() => {
  const current = session.value
  if (!current || current.id <= 0 || shown.value.runMode !== 'ROUTER') {
    return null
  }
  return current.id
})
/** 本轮是否还在跑：决定编排卡是否轮询 obs trace */
const routerTraceActive = computed(() => sending.value || resuming.value)

/**
 * MA 运行页三栏数据：
 * - 右栏跟轮：按会话拉全部轮次的 trace，再按用户提问对齐（useMaTurnTraces）；
 * - 中栏协作流：由 turns + 逐轮 trace 归纳，禁止把思维链塞进卡片；
 * - Agent 管理里的试跑仍走原来的 useRouterLane，传 null 避免重复请求。
 */
const maEnabled = computed(() => props.variant === 'ma' && shown.value.runMode === 'ROUTER')
const laneSessionId = computed(() => (props.variant === 'ma' ? null : routerSessionId.value))
/** 传给编排卡轮询：页签失活或抽屉关闭时停表，已有 span 留着。 */
const lanePageActive = computed(() => props.pageActive !== false)
const { view: routerTrace, reload: reloadRouterTrace } = useRouterLane(
  laneSessionId,
  routerTraceActive,
  lanePageActive
)
const {
  traces: maTraces,
  canView: maCanView,
  loading: maTraceLoading,
  error: maTraceError
} = useMaTurnTraces(routerSessionId, routerTraceActive, maEnabled, lanePageActive)
/**
 * 中栏运行轮次：一条用户提问 + 本轮协作卡。
 * 不再依赖每秒变化的 now：只在时间线与 trace 真的变化时重建，
 * 运行中耗时由卡片 / 右栏各自的秒表叶子继续走，避免整页秒闪。
 */
const maGroups = computed(() => buildMaRunGroups(turns.value, maTraces.value))
/** 右栏绑定的轮次 key；进入页 / 新增一轮时跟到最后 */
const selectedMaTurn = ref('')
let maKnownGroupCount = 0
watch(
  () => maGroups.value.map((group) => group.key).join('|'),
  () => {
    const groups = maGroups.value
    if (!groups.length) {
      selectedMaTurn.value = ''
      maKnownGroupCount = 0
      return
    }
    const exists = groups.some((group) => group.key === selectedMaTurn.value)
    // 用户手动回看旧轮时保持选中；新轮出现（发送新问题）则跟到最新一轮
    if (!exists || groups.length > maKnownGroupCount) {
      selectedMaTurn.value = groups[groups.length - 1].key
    }
    maKnownGroupCount = groups.length
  },
  { immediate: true }
)
const selectedMaGroup = computed(
  () => maGroups.value.find((group) => group.key === selectedMaTurn.value) ?? maGroups.value[maGroups.value.length - 1]
)

/**
 * 右侧「详细甘特图」抽屉。
 * 时间线只 emit 一个打开意图，抽屉归属页面层，后续接深色日志或拖拽联动都不用改卡片。
 */
const ganttVisible = ref(false)

// 切会话即关抽屉：旧会话的甘特图不能挂在新会话上，避免用户以为在看当前轮
watch(routerSessionId, () => {
  ganttVisible.value = false
})

/** 本地草稿，或未取消的落库会话，均可续聊。仅 CANCELLED 禁发。 */
const sessionReady = computed(
  () => draftReady.value || (!!session.value && session.value.status !== 'CANCELLED')
)

/**
 * 本轮是否可停止（MA / 管理端运行页用）。
 *
 * <p>判据与工作台共用一条（{@code sessionProgress.canStopRun}）：
 * 在途流、或刷新后仍在续订（含方案点选续跑这一拍）都算「运行还在进行」，
 * 输入区必须显示停止而不是可点的发送；跑完、已点过停止或还没有真实会话时不可停。
 *
 * <p>这里没有单独的「停止请求在途」信号：点下去立刻置 {@code userHalted}，
 * 同一拍内按钮就置灰，连点不会重复发取消，所以第三个参数固定传 false。
 *
 * <p>MA 也没有独立的「等待回复」信号（等待中的选项不在这条通道里），
 * 只用 sending / resuming 两个信号，不另造一套按钮判定。
 */
const canStopRun = computed(() =>
  canStopRunOf(
    { sending: sending.value, resuming: resuming.value },
    userHalted.value,
    false,
    !!session.value && !isTempSession(session.value)
  )
)

/**
 * 当前 Agent 是否已绑定可用的 VISION 模型。
 * 决定上传图片按钮是否可用：未绑定时置灰并提示，而不是让用户传完图再被后端拒。
 * 未知（还没取到）时按 false 处理——宁可不给上传，也不要让用户白传一次。
 */
const visionEnabled = ref(false)

/**
 * 当前 Agent 是否已绑定可用的语音识别模型。
 * false 时「说话」按钮置灰并说明原因；听写禁止回退浏览器识别，宁可不给用。
 */
const asrEnabled = ref(false)

/**
 * 当前 Agent 是否已绑定可用的语音合成模型。
 * false 不等于不能朗读：对话区会降级浏览器 speechSynthesis，这里只用于提示与请求路径。
 */
const ttsEnabled = ref(false)

/** 已取消时说明原因；历史 SUCCESS 不挡发送。 */
const blockedHint = computed(() =>
  session.value && session.value.status === 'CANCELLED' ? '会话已取消' : '请先新建会话或从左侧选择'
)

/**
 * 左栏展示：当前若是临时「新对话」，钉在最前（今日组）；库内历史不改。
 *
 * 还需兜住两类「服务端列表里看不到、但必须有行」的会话：
 * - 当前会话：列表接口会因「未提问空壳」判据过滤掉它（后端整轮结束才回写轮次/预览）；
 * - 本地仍在执行的会话：切走后不能凭空消失，否则用户看不到转圈、也点不回去。
 * 两者都从 {@link knownSessions} 补行，保证「切走再切回」列表项始终在。
 */
const historyGroups = computed(() => {
  const current = session.value
  // 分页追加与「第 1 页合并」都可能让同一 id 出现两次：按 id 去重，保留先出现（更新 / 更靠前）的一条
  const seen = new Set<number>()
  const rows = history.value.filter((row) => {
    if (isTempSession(row) || seen.has(row.id)) {
      return false
    }
    seen.add(row.id)
    return true
  })
  const have = new Set(rows.map((row) => row.id))
  const extra: TrialSession[] = []
  if (current) {
    // 临时草稿用负 id，永远钉最前
    if (isTempSession(current) || !have.has(current.id)) {
      extra.push(current)
      have.add(current.id)
    }
  }
  // 本地登记过、仍在执行的会话：不在服务端结果里也要显示，否则切走就丢
  for (const [id, row] of knownSessions.value) {
    if (!have.has(id) && isTurnRunning(id)) {
      extra.push(row)
      have.add(id)
    }
  }
  if (!extra.length) {
    return groupSessionsByDay(rows)
  }
  return groupSessionsByDay([...extra, ...rows])
})

/**
 * 该行是否显示「执行中」转圈。
 * 依据模块级 running 集合（关面板、切会话都不丢）。
 * 不单凭服务端 status：试跑会话多轮期间 status 一直是 RUNNING，拿它判断会让所有历史行都在转。
 * 终态再挡一层：重启收口后的取消会话不再转。
 * @param item 左栏会话
 */
function isRowRunning(item: TrialSession) {
  return rowShowsSpinner(item.status, isTurnRunning(item.id), isTempSession(item))
}

/**
 * 记下本地会话，供「服务端列表看不到」时补行。
 * @param item 会话；临时草稿不登记
 */
function rememberKnown(item?: TrialSession | null) {
  if (!item || isTempSession(item) || item.id < 0) {
    return
  }
  const next = new Map(knownSessions.value)
  next.set(item.id, item)
  knownSessions.value = next
}

/**
 * 更新本地会话的展示元数据（标题 / 轮次）。
 * 与服务端合并同一套规则：新值优先，但空标题不覆盖已有标题。
 * @param id     会话主键
 * @param patch  要覆盖的字段
 */
function patchKnown(id: number, patch: Partial<TrialSession>) {
  const existing = knownSessions.value.get(id)
  if (!existing) {
    return
  }
  const next = new Map(knownSessions.value)
  next.set(id, {
    ...existing,
    ...patch,
    lastMsgPreview: (patch.lastMsgPreview || '').trim() || existing.lastMsgPreview
  })
  knownSessions.value = next
}

watch(
  () => props.agentId,
  (id) => {
    if (props.variant !== 'page' || !id || pickedId.value === id) {
      return
    }
    pickedId.value = id
  },
  { immediate: true }
)

// 切 Agent / 切方案都要重来一轮：两条入口的会话空间互不相通
watch(ownerId, (id, prev) => {
  if (restoring) {
    restoring = false
    return
  }
  if (id === prev) {
    return
  }
  if (prev !== undefined) {
    resetConversation()
  }
  // 切 Agent 必须重新判定模型能力：上一个 Agent 绑了 VISION / ASR / TTS，不代表这个也绑了
  void loadCapabilities(id)
  loadHistory(true)
})

onMounted(async () => {
  // 整页能力判定要复用下拉列表里的标记，所以先等 Agent 列表；抽屉 / MA 这里是空操作
  await loadAgents()
  // 能力与历史列表互不依赖：并行发起。历史列表返回后再按记忆或最近一条打开会话
  await Promise.all([loadCapabilities(ownerId.value), loadHistory(true)])
})

onBeforeUnmount(() => {
  // 关面板不再 abort SSE：本轮的响应式时间线登记在模块级 trialStream，
  // 读流与增量累积继续，重开直接接上同一份数据 —— 这是「渐进显示」的前提。
  // 中间过程只走 SSE、不落库，断了就只能等整轮跑完才看到内容。
  // 组件内只收拾自己的轮询；SSE 由 trialStream 的登记项持有，直到收尾并落库接管。
  stopResume()
  stopTitleRefresh()
  // 关面板即作废在途的列表请求：令牌一变，迟到的响应不再回写已卸载的列表
  historyToken += 1
})

/** 下拉只含启用 Agent。抽屉不请求这份列表。 */
async function loadAgents() {
  if (props.variant !== 'page') {
    return
  }
  try {
    const { data } = await listTrialAgents()
    agents.value = data.data || []
  } catch {
    pageError.value = 'Agent 列表加载失败'
  }
}

/**
 * 判定当前 Agent 的模型能力：视觉（上传图片）、语音识别（听写）、语音合成（朗读）。
 *
 * 整页模式优先复用下拉里已带回来的标记（列表接口顺带算好了）；
 * 抽屉模式没有下拉，单独请求一次能力接口。
 * 取不到时全部按「不可用」处理——除朗读外，前端会明确禁用并提示去绑模型，
 * 而不是让用户传完图 / 说完话才被后端拒。朗读即使 tts=false 仍可用（降级浏览器）。
 *
 * @param agentId 当前 Agent；为空表示还没选
 */
async function loadCapabilities(agentId?: number) {
  // 虚拟根没有 Agent，也就没有模型槽；MA 三栏页不提供图片与语音，同样直接关掉
  if (maMode.value || props.variant === 'ma' || !agentId) {
    visionEnabled.value = false
    asrEnabled.value = false
    ttsEnabled.value = false
    return
  }
  if (props.variant === 'page') {
    const found = agents.value.find((item) => item.id === agentId)
    if (found) {
      visionEnabled.value = found.visionEnabled === true
      asrEnabled.value = found.asrEnabled === true
      ttsEnabled.value = found.ttsEnabled === true
      return
    }
  }
  try {
    const { data } = await getTrialCapability(agentId)
    // 请求期间可能已切到别的 Agent，迟到的响应直接丢弃
    if (activeId.value !== agentId) {
      return
    }
    visionEnabled.value = data.data?.visionEnabled === true
    asrEnabled.value = data.data?.asrEnabled === true
    ttsEnabled.value = data.data?.ttsEnabled === true
  } catch {
    visionEnabled.value = false
    asrEnabled.value = false
    ttsEnabled.value = false
  }
}

/**
 * 当前归属下的会话分页参数。
 *
 * <p>agentId / maId 互斥：虚拟根按方案，绑根按 Agent；后端也会拒绝同时携带。
 *
 * @param owner   会话归属键（Agent id 或方案 id）
 * @param current 页码，从 1 开始
 * @return 直接传给列表接口的参数
 */
function historyPageParams(owner: number, current: number) {
  return maMode.value
    ? { current, size: HISTORY_PAGE_SIZE, maId: owner }
    : { current, size: HISTORY_PAGE_SIZE, agentId: owner }
}

/**
 * 首屏 / 切归属时拉第 1 页，重置列表与分页状态；未提问的空壳不展示并在后台清掉。
 *
 * <p>只在这一条路径做「整表替换 + 空壳清理」：追加页绝不替换、绝不清理，
 * 否则用户已加载的第 2..N 页会被冲掉。
 *
 * @param selectLatest 首次挂载时选中上次会话或最近一条，方便续聊
 */
async function loadHistory(selectLatest = false) {
  const owner = ownerId.value
  // 每次首屏都换令牌：在途的下一页请求与旧归属的响应都会因令牌不符被丢弃
  const token = ++historyToken
  if (!canList.value || !owner) {
    history.value = []
    historyTotal.value = 0
    historyLoadedRows.value = 0
    historyCurrent.value = 1
    return
  }
  // 上次看的会话（重进 / 刷新后用来回到本轮，而不是落到空白草稿）
  const resumedId = recallTrialSession(owner, maMode.value ? 'ma' : 'agent')
  // 首次挂载且已有记忆：立刻并行拉 events、不等列表接口，右栏不留空屏。
  // 列表接口稍后只用来补左栏标题与分组，不参与「先渲染谁」。
  const eager = selectLatest && !!resumedId && !session.value && !draftReady.value
  const eagerTask = eager ? openHistory(resumedId as number) : undefined
  historyLoading.value = true
  historyLoadingMore.value = false
  try {
    const { data } = await pageTrialSessions(historyPageParams(owner, 1))
    // 请求期间已切 Agent / 已重新首屏：这次结果属于旧归属，直接丢，避免串列表
    if (token !== historyToken) {
      return
    }
    const page = data.data
    const records = page?.records || []
    historyCurrent.value = 1
    historyTotal.value = page?.total ?? records.length
    historyLoadedRows.value = records.length
    const kept: TrialSession[] = []
    const empties: TrialSession[] = []
    const currentId = session.value?.id
    for (const item of records) {
      if (isUnaskedSession(item)) {
        // 正在执行的会话在列表里也长得像空壳（后端整轮结束才回写轮次/预览），绝不能当空壳清掉：
        // 它可能正由本页 SSE 消费、正被续订，或只是本页刚发出去还没回写
        if (item.id !== currentId && item.id !== resumedId && !isTurnRunning(item.id) && !isPossiblyInFlight(item)) {
          empties.push(item)
        }
      } else {
        kept.push(item)
      }
    }
    history.value = kept
    // 服务端结果同步进本地登记表，两边保持一致
    for (const item of kept) {
      rememberKnown(item)
    }
    // 列表是服务端结果。把当前条换成这份，避免创建接口留下的 0 轮次把已聊会话再判成空壳。
    // 但本轮还在跑时服务端仍是 0 轮次/空标题：已按事件补齐的本地值不能被它冲掉
    if (currentId != null) {
      const fresh = records.find((item) => item.id === currentId)
      if (fresh) {
        session.value = mergeSessionMeta(fresh, session.value)
      }
    }
    // 其它历史空壳静默删掉，避免反复点「新会话」堆未提问记录。已有预览或轮次的不进 empties。
    // 只在第 1 页做：追加页只负责展示，不做删除，避免翻页变成批量清理。
    void purgeUnaskedSessions(empties)
    if (eagerTask) {
      // 等即时打开完成（失败也不挡后续兜底）
      await eagerTask
    }
    if (token !== historyToken) {
      return
    }
    if (selectLatest && !session.value && !draftReady.value) {
      // 上次看的会话仍在列表里就回它；本轮刚发出时它还是空壳，也在 records 中，照样能重进
      const remembered = resumedId != null ? records.find((item) => item.id === resumedId) : undefined
      if (resumedId != null && !remembered) {
        // 记忆里的会话已删除或不属于当前 Agent，清掉记忆再退回最近一条
        forgetTrialSession(resumedId)
      }
      if (remembered) {
        await openHistory(remembered.id)
      } else if (kept.length) {
        await openHistory(kept[0].id)
      } else if (canRun.value) {
        // 无历史：左侧顶插临时「新对话」，首问才落库
        beginLocalDraft()
      }
    }
  } catch {
    // 只有本次首屏仍然有效时才清空；旧请求失败不能把新归属的列表清掉
    if (token === historyToken) {
      history.value = []
      historyTotal.value = 0
      historyLoadedRows.value = 0
      historyCurrent.value = 1
    }
  } finally {
    if (token === historyToken) {
      historyLoading.value = false
    }
  }
}

/**
 * 追加下一页（触底 / 点「加载更多」）。
 *
 * <p>只追加、不替换：不清空现有行、不做空壳清理、不重置选中会话；
 * 切 Agent 后在途响应靠 {@link historyToken} 丢弃。失败静默（保留已加载内容，
 * 用户可再次触底重试），不打断正在进行的对话。
 */
async function loadMoreHistory() {
  const owner = ownerId.value
  // 四道闸门：没归属 / 首屏未完成 / 已在追加 / 已到底，一律不发请求
  if (!canList.value || !owner || historyLoading.value || historyLoadingMore.value || !historyHasMore.value) {
    return
  }
  const token = historyToken
  const next = historyCurrent.value + 1
  historyLoadingMore.value = true
  try {
    const { data } = await pageTrialSessions(historyPageParams(owner, next))
    if (token !== historyToken) {
      return
    }
    const page = data.data
    const records = page?.records || []
    historyTotal.value = page?.total ?? historyTotal.value
    historyCurrent.value = next
    historyLoadedRows.value += records.length
    // 空页但仍声称有下一页：把已加载量对齐 total，避免触底无限重试
    if (!records.length) {
      historyLoadedRows.value = historyTotal.value
    }
    const have = new Set(history.value.map((row) => row.id))
    const appended: TrialSession[] = []
    for (const item of records) {
      if (have.has(item.id) || isTempSession(item)) {
        continue
      }
      have.add(item.id)
      // 追加页只跳过「确定是空壳且不在执行」的行；正在跑的空壳照样展示（要能看到转圈）
      if (isUnaskedSession(item) && !isTurnRunning(item.id) && !isPossiblyInFlight(item)) {
        continue
      }
      appended.push(item)
    }
    if (appended.length) {
      // 追加而不是替换；historyGroups 会按 id 去重后再分组，不会出现重复行
      history.value = [...history.value, ...appended]
      for (const item of appended) {
        rememberKnown(item)
      }
    }
  } catch {
    // 追加失败不清空已加载内容；保留页码，用户可再次触底重试
  } finally {
    if (token === historyToken) {
      historyLoadingMore.value = false
    }
  }
}

/**
 * 只刷新第 1 页并按 id 合并，不重置已加载的后续页。
 *
 * <p>用途：首轮标题落库晚于 SSE 结束，需要再按列表补拉一次兜底。
 * 不能走 {@link loadHistory} 的整表替换，否则用户已加载的第 2..N 页会被冲掉。
 */
async function refreshHistoryHead() {
  const owner = ownerId.value
  if (!canList.value || !owner) {
    return
  }
  const token = historyToken
  try {
    const { data } = await pageTrialSessions(historyPageParams(owner, 1))
    if (token !== historyToken) {
      return
    }
    const page = data.data
    const records = page?.records || []
    historyTotal.value = page?.total ?? historyTotal.value
    const fresh = new Map(records.map((item) => [item.id, item]))
    // 已在列表里的行按 id 合并元数据；本地多出来的行（已加载的后续页）原样保留
    const merged = history.value.map((row) => {
      const hit = fresh.get(row.id)
      return hit ? mergeSessionMeta(hit, row) : row
    })
    // 第 1 页里本地还没有的行（例如别处新建）补到最前；空壳不补，交给首屏清理
    const have = new Set(merged.map((row) => row.id))
    const extra = records.filter(
      (item) => !have.has(item.id) && !isTempSession(item) && !isUnaskedSession(item)
    )
    history.value = [...extra, ...merged]
    for (const item of extra) {
      rememberKnown(item)
    }
  } catch {
    // 标题补拉是锦上添花，失败静默，不打断当前列表
  }
}

/**
 * 首轮结束后把服务端刚写入的标题补进左栏（只改这一行的标题列）。
 *
 * <p>为什么不用 loadHistory：那会整表替换左栏，接口抖一下就被清空；
 * 标题只涉及某一行的两列，按会话单查更稳，也不触发空壳清理之类的副作用。
 * 失败静默：标题是锦上添花，不能因为补标题把本轮成功的结果弄成报错。
 *
 * @param id 会话主键
 * @returns true 表示确实拿到了标题并已写回左栏
 */
async function refreshSessionTitle(id: number) {
  try {
    const { data } = await getTrialSession(id)
    const fresh = data.data
    const title = (fresh?.sessionTitle || '').trim()
    if (!title) {
      return false
    }
    const row = history.value.find((item) => item.id === id)
    if (row) {
      row.sessionTitle = title
      row.titleSource = fresh.titleSource
    }
    if (session.value?.id === id) {
      session.value = { ...session.value, sessionTitle: title, titleSource: fresh.titleSource }
    }
    return true
  } catch {
    return false
  }
}

/**
 * 首轮结束后按 [3s, 8s] 补拉左栏标题。
 *
 * <p>标题由后端异步生成：done 后已单查一次；这里再延迟补拉，等摘要写入。
 * 命中即停，不做常驻轮询。失败时保持「新对话」，不另造展示规则。
 *
 * <p>为什么只补首轮：标题只由首轮生成，后续轮次不会再变，补拉纯属浪费一次请求。
 *
 * @param id 会话主键
 */
function scheduleTitleRefresh(id: number) {
  stopTitleRefresh()
  const row = history.value.find((item) => item.id === id)
  // 已有标题就不必等：后端不会再改它（手改 MANUAL 也不会被异步覆盖）
  if (row && (row.sessionTitle || '').trim()) {
    return
  }
  pendingTitleSessionId = id
  const delays = [...TITLE_REFRESH_DELAYS]
  const tick = () => {
    titleTimer = window.setTimeout(async () => {
      // 抽屉已关上：这一拍作废，再打开由 resumeTitleRefresh 重新排
      if (hostPageHidden()) {
        return
      }
      // 只合并刷新第 1 页：整表替换会把已加载的第 2..N 页冲掉
      await refreshHistoryHead()
      // 请求期间关上抽屉：不再排下一拍，再打开由 resumeTitleRefresh 接着补
      if (hostPageHidden()) {
        return
      }
      const fresh = history.value.find((item) => item.id === id)
      // 标题已有值、或会话已不在列表（被删/切 Agent）时收手
      if (!fresh || (fresh.sessionTitle || '').trim()) {
        pendingTitleSessionId = undefined
        return
      }
      if (delays.length) {
        tick()
      } else {
        pendingTitleSessionId = undefined
      }
    }, delays.shift() ?? 0)
  }
  tick()
}

/** 只清标题补拉定时器，保留尚未完成的会话 id，供抽屉再打开后续上。 */
function pauseTitleRefresh() {
  if (titleTimer) {
    window.clearTimeout(titleTimer)
    titleTimer = undefined
  }
}

/** 抽屉再打开：标题还没补上就按原延迟重新排，不重拉整段会话。 */
function resumeTitleRefresh() {
  const id = pendingTitleSessionId
  if (id == null || hostPageHidden()) {
    return
  }
  scheduleTitleRefresh(id)
}

/** 停掉标题补拉。切会话、卸载、重新发送时都要调，避免旧会话的补拉盖掉新状态。 */
function stopTitleRefresh() {
  pauseTitleRefresh()
  pendingTitleSessionId = undefined
}

/**
 * 给最后一轮助手卡挂上「编排调度卡」前端标记（ROUTER_TRACE）。
 *
 * 只在 ROUTER 试跑里挂：ReAct / 计划执行没有编排泳道，多出一张卡只会误导。
 * 标记仅存在于本地时间线与刷新快照，不写库、不参与事件回放。
 *
 * @param list 时间线（就地修改）
 * @return 同一个数组，便于链式赋值
 */
function attachRouterTrace(list: ChatTurn[]) {
  if (shown.value.runMode !== 'ROUTER') {
    return list
  }
  for (let i = list.length - 1; i >= 0; i -= 1) {
    if (list[i].role === 'assistant') {
      markRouterTrace(list[i])
      break
    }
  }
  return list
}

function resetConversation() {
  // 切 Agent / 删当前条：停掉续订并清掉右栏，避免把上一会话的进行态带过去
  stopResume()
  stopTitleRefresh()
  session.value = undefined
  turns.value = []
  pageError.value = ''
  draftReady.value = false
  approveWatermark.clear()
}

/**
 * 新会话：只清右栏 + 左栏顶插一条前端临时「新对话」（选中）。
 * 不调创建接口、不落库；旧历史一律保留。再点新建则替换当前临时条。
 */
/**
 * 新会话：只清右栏 + 左栏顶插一条前端临时「新对话」（选中）。
 * 不调创建接口、不落库；旧历史一律保留。再点新建则替换当前临时条。
 * 「新建后不提问就刷新」不会留下任何记录：临时条只有负 id，从不写记忆、从不入库。
 */
async function createSession() {
  if (!ownerId.value || !canRun.value || sending.value || resuming.value) {
    return
  }
  pageError.value = ''
  // 若当前是历史误点留下的落库空壳才清；临时条无库记录
  await discardUnaskedCurrent()
  beginLocalDraft()
}

/**
 * 造一个只用于左栏展示的会话壳。
 * 两处在用：前端临时「新对话」（负 id），以及关面板重开后「服务端列表当空壳过滤、
 * 但本轮仍在跑」的会话——后者没有它就没有 session 值，左栏不出行、也不会被选中。
 * @param id          会话主键；临时草稿传 {@link TEMP_SESSION_ID}
 * @param startTimeMs 开始时间毫秒，决定它落在「今日」组
 * @return 左栏可直接渲染的会话
 */
function sessionStub(id: number, startTimeMs: number): TrialSession {
  const stamp = formatLocalStamp(new Date(startTimeMs || Date.now()))
  return {
    id,
    agentId: activeId.value ?? null,
    maId: maMode.value ? props.maId : undefined,
    runMode: shown.value.runMode || '',
    userId: 0,
    status: 'RUNNING',
    messageCount: 0,
    // 草稿还没有标题：左栏先显示「新对话」，首轮结束后由后端异步补上
    sessionTitle: '',
    lastMsgPreview: '',
    startTime: stamp,
    updateTime: stamp
  }
}

/** 挂上仅前端的临时会话；右栏可输入，左栏由 historyGroups 钉在最前。 */
function beginLocalDraft() {
  if (!ownerId.value) {
    return
  }
  // 新草稿不再代表上次那个落库会话，停掉续订免得把旧会话的进行态写进来
  stopResume()
  session.value = sessionStub(TEMP_SESSION_ID, Date.now())
  turns.value = []
  // 草稿是全新一轮：上一个会话遗留的子计划待批卡片不能带过来
  childPending.value = null
  draftReady.value = true
}

/** 前端临时条（负 id），未发首问、无库行。 */
function isTempSession(item?: TrialSession | null) {
  return !!item && item.id === TEMP_SESSION_ID
}

/** 当前会话未解除的同名冲突组；产物卡消费，MA 调试页与对话页共用同一份接口。 */
const conflictGroups = ref<WorkspaceConflictGroupView[]>([])
/** 已「各自更名」的文件映射：产物行据此把旧短名刷新成新正式名。 */
const conflictRenames = ref<WorkspaceConflictRenameView[]>([])
/**
 * 改名映射的按轮快照：作出改名选择的那一轮 → 当时的映射。
 *
 * <p>旧短名在后续轮次重新落盘后，接口不再返回旧映射；快照让作出选择的那一轮
 * 仍显示正式名，而新轮次的产物行不会套用上一轮的改名。
 */
const conflictRoundRenames = ref<Record<string, WorkspaceConflictRenameView[]>>({})
/** 指定正本请求进行中，卡片按钮防连点。 */
const conflictResolving = ref(false)
/** 已选结果回执：冲突组签名 → 回执（含作出选择的轮次）；选完后选项卡就地收成这一行。 */
const conflictReceipts = ref<WorkspaceConflictReceipts>({})
/** 冲突列表请求令牌：切会话 / 连点刷新时，旧响应不得回写到新会话 */
let conflictToken = 0

/**
 * 当前会话是否已有可查工作区的真实主键。
 *
 * <p>草稿条（{@link TEMP_SESSION_ID}）与尚未落库的空会话不做工作区查询：
 * 后端 `TrialAccess.requireWorkspace` 会回「会话不存在」，那句错误不该出现在页顶。
 *
 * @param id 会话主键
 * @return true 表示可以查询工作区冲突
 */
function canLoadWorkspaceConflicts(id: number | undefined): id is number {
  return typeof id === 'number' && Number.isFinite(id) && id > 0 && !isTempSession(session.value)
}

/**
 * 拉取当前会话冲突组。
 *
 * <p>辅助信息：失败清空不弹错，不阻塞对话与下载主路径。
 * 冲突组在统一 `Result` 包的 `data.data` 上；拆不开时按空表处理，
 * 绝不让整包 Result 流进产物卡（那会在渲染期抛错，把产物行一起带走）。
 */
async function loadWorkspaceConflicts() {
  const token = ++conflictToken
  const id = session.value?.id
  if (!canLoadWorkspaceConflicts(id)) {
    conflictGroups.value = []
    conflictRenames.value = []
    return
  }
  // 失活只停后续刷新，不清已展示的冲突组；切回再按会话补拉
  if (props.pageActive === false) {
    return
  }
  // 两组辅助信息分开静默取：改名映射失败不能把已经在显示的另一组一起清掉
  try {
    const { data } = await listWorkspaceConflicts(id, true)
    // 期间切了会话：这次响应作废，不能污染当前会话的产物行
    if (token !== conflictToken) {
      return
    }
    conflictGroups.value = conflictGroupsOf(data?.data)
  } catch {
    // 未就绪 / 多实例读不到 / 权限外：产物行照常展示，只是不带冲突标记
    if (token === conflictToken) {
      conflictGroups.value = []
    }
  }
  if (token !== conflictToken) {
    return
  }
  try {
    const { data } = await listWorkspaceRenames(id, true)
    if (token === conflictToken) {
      // 历史产物行据此刷新展示名；取不到就保持当时的短名，不影响行本身
      conflictRenames.value = conflictRenamesOf(data?.data)
    }
  } catch {
    if (token === conflictToken) {
      conflictRenames.value = []
    }
  }
}

/**
 * 指定冲突候选为正本，再刷新冲突列表。
 *
 * @param group       冲突组（取展示路径与签名）
 * @param candidateId 候选项清单主键
 * @param receipt     选完后展示的回执文案
 * @param turnKey     作出选择的那一轮助手消息 key；回执据此留在原轮
 */
async function applyWorkspaceConflict(
  group: WorkspaceConflictGroupView,
  candidateId: number,
  receipt: string,
  turnKey: string
) {
  const id = session.value?.id
  if (!canLoadWorkspaceConflicts(id) || conflictResolving.value) {
    return
  }
  conflictResolving.value = true
  try {
    const { data } = await resolveWorkspaceConflict(id, group.logicalPath, candidateId)
    // 后端已把同一份回执写进会话正本；这里只用它即时收起选项卡，不再手拼文案
    const applied = workspaceConflictReceiptOf(data?.data, id)
    const signature = applied?.signature || conflictSignatureOf(group)
    conflictReceipts.value = {
      ...conflictReceipts.value,
      [signature]: { path: group.logicalPath, text: applied?.receipt || receipt, turnKey }
    }
    await loadWorkspaceConflicts()
  } finally {
    conflictResolving.value = false
  }
}

/**
 * 两份都保留、分别改名，再刷新冲突列表。
 *
 * @param group   冲突组（取展示路径与签名）
 * @param receipt 选完后展示的回执文案
 * @param turnKey 作出选择的那一轮助手消息 key；回执与改名快照都锚在这一轮
 */
async function applyWorkspaceKeepBoth(
  group: WorkspaceConflictGroupView,
  receipt: string,
  turnKey: string
) {
  const id = session.value?.id
  if (!canLoadWorkspaceConflicts(id) || conflictResolving.value) {
    return
  }
  conflictResolving.value = true
  try {
    const { data } = await renameWorkspaceConflicts(id, group.logicalPath)
    // 真正落盘的新名以接口返回为准：撞名追加版本号时，点击前预演的名字会与磁盘不一致
    const applied = workspaceConflictReceiptOf(data?.data, id)
    const signature = applied?.signature || conflictSignatureOf(group)
    conflictReceipts.value = {
      ...conflictReceipts.value,
      [signature]: { path: group.logicalPath, text: applied?.receipt || receipt, turnKey }
    }
    /*
     * 当轮改名快照也以接口返回为准；旧短名在后续轮次重新落盘后「当前改名」接口会清空，
     * 刷新 / 回放时再由会话正本里的同一份映射接管。
     */
    const appliedRenames = applied?.renames || []
    await loadWorkspaceConflicts()
    const snapshot = appliedRenames.length ? appliedRenames : conflictRenamesOf(conflictRenames.value)
    if (snapshot.length) {
      conflictRoundRenames.value = { ...conflictRoundRenames.value, [turnKey]: snapshot }
    }
  } finally {
    conflictResolving.value = false
  }
}

// 会话切换或本轮结束后刷新；冲突只在收口后才能出现
watch(
  [() => session.value?.id, () => sending.value, () => props.pageActive],
  ([currentId], [previousId]) => {
    // 换了会话：上一会话的回执、改名映射与按轮快照不能落到新会话
    if (currentId !== previousId) {
      conflictReceipts.value = {}
      conflictRenames.value = []
      conflictRoundRenames.value = {}
    }
    if (!sending.value && props.pageActive !== false) {
      void loadWorkspaceConflicts()
    }
  },
  { immediate: true }
)

/*
 * 多智能体运行页 KeepAlive 失活、或运行抽屉关闭：只停续订表，不清对话、不断 SSE。
 * 不使用 immediate：挂载时本来就在前台，不该当成「刚切回来」。
 * 整页不传失活，这条 watch 不会把整页续订停掉。
 */
watch(
  () => props.pageActive,
  (active) => {
    if (props.variant !== 'ma' && props.variant !== 'drawer') {
      return
    }
    if (!active) {
      if (pollTimer) {
        window.clearTimeout(pollTimer)
        pollTimer = undefined
      }
      // 抽屉关闭期间标题补拉和批准快照轮询也停表；多智能体页切走行为保持原样
      if (props.variant === 'drawer') {
        pauseTitleRefresh()
        approveWatcher?.pause()
      }
      return
    }
    void catchUpHostResume()
    if (props.variant === 'drawer') {
      resumeTitleRefresh()
      approveWatcher?.resume()
    }
  }
)

provide(WORKSPACE_CONFLICT_KEY, {
  groups: conflictGroups,
  renames: conflictRenames,
  roundRenames: conflictRoundRenames,
  resolving: conflictResolving,
  receipts: conflictReceipts,
  resolve: applyWorkspaceConflict,
  keepBoth: applyWorkspaceKeepBoth
})

/** 本地展示用时间戳，与列表相对时间解析兼容。 */
function formatLocalStamp(date: Date) {
  const pad = (n: number) => (n < 10 ? `0${n}` : `${n}`)
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

/** 从未发过消息、也没有标题/预览的空壳（历史误点新建留下的落库行）。临时条不算。 */
function isUnaskedSession(item: TrialSession) {
  if (isTempSession(item)) {
    return false
  }
  // 标题也算「有内容」：用户可能先改名再提问，这种行不能被当成空壳清掉
  return (item.messageCount ?? 0) <= 0 && !(item.lastMsgPreview || '').trim() && !(item.sessionTitle || '').trim()
}

/**
 * 可能是「本轮正在执行」的会话。后端等整轮结束才回写 message_count 和预览，
 * 所以进行中的会话在列表里长得和空壳完全一样：不能删、不能隐藏，也不能判定为已结束。
 * @param item 会话
 * @return true 表示创建/更新得足够新，按进行中处理
 */
function isPossiblyInFlight(item: TrialSession) {
  const stamp = parseSessionTime(item.updateTime || item.startTime)
  return stamp > 0 && Date.now() - stamp <= RESUME_FRESH_MS
}

/**
 * 丢掉当前未提问的落库空壳，避免空壳进历史。
 * 临时条只清本地引用（由调用方 beginLocalDraft / openHistory 覆盖）。
 * 本地已有用户气泡、左栏已有该条、服务端已有轮次/预览、或本轮仍在跑 → 一律不删。
 */
async function discardUnaskedCurrent() {
  const current = session.value
  if (!current || isTempSession(current)) {
    return
  }
  // 仍在执行（本页 SSE 在跑，或重进后正在续订）：服务端会拒删，也绝不能删
  if (isTurnRunning(current.id) || resuming.value) {
    return
  }
  // 刚聊过但本地对象仍可能是创建时的 0 轮次；有用户气泡就证明已提问
  if (turns.value.some((turn) => turn.role === 'user')) {
    return
  }
  if (!isUnaskedSession(current)) {
    return
  }
  if (history.value.some((row) => row.id === current.id)) {
    return
  }
  try {
    await deleteTrialSession(current.id)
  } catch {
    // 删失败也不挡开新会话
  }
  forgetTrialSession(current.id)
  clearSnapshot(current.id)
  dropLive(current.id)
  history.value = history.value.filter((row) => row.id !== current.id)
}

/** 批量清历史空壳；失败忽略。 */
async function purgeUnaskedSessions(items: TrialSession[]) {
  for (const item of items) {
    try {
      await deleteTrialSession(item.id)
    } catch {
      // 忽略单条失败
    }
  }
}

/**
 * 主标题：只认 session_title（首轮后异步摘要，或用户手改）。
 *
 * <p>为什么不用 lastMsgPreview 兜底：那是用户第一句话的截断，直接当标题会让左栏变成
 * 一长串问句，和真标题混在一起分不清。没有标题就固定显示「新对话」，
 * 等后端写入后自然替换；预览一律交给副标题展示。
 *
 * @param item 会话
 */
function sessionTitle(item: TrialSession) {
  const title = (item.sessionTitle || '').trim()
  return title || '新对话'
}

/**
 * 副标题：预览与相对时间，用「 · 」连起来；预览为空（尚未提问）时只显示时间。
 * @param item 会话
 */
function sessionSubtitle(item: TrialSession) {
  const preview = (item.lastMsgPreview || '').trim()
  const time = formatRelativeTime(item.updateTime || item.startTime)
  if (!preview) {
    return time
  }
  return `${preview} · ${time}`
}

/**
 * 行悬停提示：标题 + 完整预览。
 * 主标题已经不再兜底预览，行内两行又被省略号截断，悬停时才有地方看全。
 * @param item 会话
 */
function sessionTooltip(item: TrialSession) {
  const preview = (item.lastMsgPreview || '').trim()
  const title = sessionTitle(item)
  // 本轮沙箱形态放悬浮提示里，MA 运行页不另加头部标签、不动三栏布局
  const isolation =
    item.sandboxMode === 'CONTAINER' ? '容器隔离' : item.sandboxMode === 'DIRECTORY' ? '目录隔离' : ''
  const head = isolation ? `${title}（${isolation}）` : title
  return preview ? `${head}\n${preview}` : head
}

/**
 * 三点菜单：重命名 / 删除。
 *
 * @param command 菜单项
 * @param item 目标会话
 */
function onSessionCommand(command: string, item: TrialSession) {
  if (command === 'rename') {
    rename(item)
    return
  }
  if (command === 'remove') {
    remove(item)
  }
}

/** 清空事件和进程内记忆，不把会话标成已取消。 */
async function clearCurrent() {
  if (!session.value || sending.value) {
    return
  }
  try {
    await ElMessageBox.confirm('清空当前会话的对话记录？会话会保留，可以继续发送。', '清空当前', { type: 'warning' })
  } catch {
    return
  }
  try {
    const { data } = await clearTrialSession(session.value.id)
    session.value = data.data
    turns.value = []
    pageError.value = ''
    // 清空后端同时拒绝了待批子计划，本地卡片一并收起
    childPending.value = null
    await refreshHistoryHead()
    ElMessage.success('已清空当前会话')
  } catch {
    pageError.value = '清空失败'
  }
}

/** 悬停后的改名。取消输入不提示；接口失败才写错误。 */
async function rename(item: TrialSession) {
  if (sending.value) {
    return
  }
  let title = ''
  try {
    const answered = await ElMessageBox.prompt('请输入会话名称', '重命名', {
      // 用库里真实的标题预填，而不是渲染兜底的「新对话」——否则用户得一键清空才能改名
      inputValue: (item.sessionTitle || '').trim(),
      inputPattern: /\S+/,
      inputErrorMessage: '名称不能为空'
    })
    title = answered.value.trim()
  } catch {
    return
  }
  try {
    const { data } = await renameTrialSession(item.id, title)
    if (data.data) {
      const index = history.value.findIndex((row) => row.id === item.id)
      if (index >= 0) {
        history.value[index] = data.data
      }
      if (session.value?.id === item.id) {
        session.value = data.data
      }
    }
  } catch {
    pageError.value = '重命名失败'
  }
}

/** 逻辑删除。删的是当前条时清空右侧。 */
async function remove(item: TrialSession) {
  if (sending.value) {
    return
  }
  try {
    await ElMessageBox.confirm('删除后无法恢复，确定删除该会话？', '删除会话', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      confirmButtonClass: 'el-button--danger'
    })
  } catch {
    return
  }
  try {
    await deleteTrialSession(item.id)
    forgetTrialSession(item.id)
    // 本地先摘行：已加载的后续页不会因为只刷新第 1 页而把这一行留在列表里
    history.value = history.value.filter((row) => row.id !== item.id)
    historyLoadedRows.value = Math.max(0, historyLoadedRows.value - 1)
    historyTotal.value = Math.max(0, historyTotal.value - 1)
    if (session.value?.id === item.id) {
      resetConversation()
    }
    await refreshHistoryHead()
  } catch {
    pageError.value = '删除失败'
  }
}

/**
 * 点左栏载入事件时间线，之后发送仍打这个 session。
 * 点临时条：已是当前草稿则不动。点其它历史：丢掉未发言临时（无接口）。
 *
 * 三种来源按优先级：
 * 1. 本页仍在消费的流（关面板再开 / 切走再切回）：直接接上模块级那份响应式时间线，
 *    不再拉 events 覆盖 —— 否则会把正在增长的内容拍回「整轮落库前」的旧状态。
 * 2. 刷新前留下的快照：先立刻铺开，让首屏不是空白，再轮询 events 等落库接管。
 * 3. 都没有：拉 events 回放；末尾未收尾则续订。
 *
 * 不拦发送中的点击：切会话只做视图换绑，模块级流继续跑，切回能接上同一条 live。
 * 发送中的那一路 SSE 回调写的是模块级数组，不依赖当前是否正在显示它。
 * @param force 发送刚结束时 sending 仍为 true，需要强制刷新落库结果
 */
async function openHistory(id: number, force = false) {
  pageError.value = ''
  // 临时条无事件可拉；再点自己等于保持草稿
  if (id === TEMP_SESSION_ID) {
    if (!isTempSession(session.value)) {
      beginLocalDraft()
    }
    return
  }
  // 切走：落库空壳才删；临时条随 session 被覆盖即消失
  if (session.value?.id !== id) {
    await discardUnaskedCurrent()
  }
  // 换会话先停旧续订，避免上一个会话的轮询结果写进新的右栏
  stopResume()
  draftReady.value = false
  /*
   * 「已点停止」只属于上一次点它的那条会话。带到别的会话会让那一轮的停止按钮
   * 一进来就置灰、点了也不发取消（运行明明还在跑）。切到别的会话即复位。
   */
  if (haltedSessionId !== id) {
    userHalted.value = false
    haltedSessionId = undefined
  }
  const token = ++openToken
  // 会话行先切过去：右栏渲染用的就是 session，先挂上标题/时间，不必等 events 回来。
  // 依次查：服务端列表 → 本地登记表 → 本页仍在消费的流（关面板重开后 knownSessions 已随
  // 旧组件销毁，只有模块级 live 还在）→ 最后兜一个壳，保证左栏有行且被选中。
  const live = liveOf(id)
  const found =
    history.value.find((item) => item.id === id) ??
    knownSessions.value.get(id) ??
    (live ? sessionStub(id, live.startTime) : undefined)
  if (found) {
    if (props.variant === 'page' && found.agentId != null && pickedId.value !== found.agentId) {
      restoring = true
      pickedId.value = found.agentId
    }
    session.value = mergeSessionMeta(found, session.value)
  }
  // 先登记，后面 syncSessionFromEvents 才能把补齐后的标题写回这一行
  rememberKnown(session.value)
  rememberTrialSession(ownerId.value as number, id, maMode.value ? 'ma' : 'agent')
  // 刷新后可能正停在「子计划待批准」：SSE 已断，按钮只能靠专用接口恢复；不阻塞主时间线加载
  childPending.value = null
  void refreshChildPending(id)

  // 1) 本页还在消费这一轮：直接接上，内容已在增长，禁止再用 events 拍平。
  //    已收尾的登记项不再回放（内容停在收尾那一刻），交给下面的 events 走权威路径。
  if (live && !live.finished) {
    turns.value = live.turns
    // 左栏标题与轮次从已收到的时间线反推，避免刚发出时这一行还显示「新对话」
    syncSessionFromTurns(id, live.turns)
    // 仍在跑：转圈由 trialStream 的 running 集合驱动；「已等待」由对话区自己的秒表叶子计时
    return
  }

  // 2) 刷新前留下的快照：先铺开，避免空白
  const snapshot = loadSnapshot(id)
  if (snapshot) {
    turns.value = snapshot
  }

  try {
    // 先读内存增量：刷新后 SSE 已断，这里是能立刻看到过程内容的唯一来源。
    // 没有增量时拿到的是落库事件，走原来的回放/续订判定。
    const fetched = await fetchResumeEvents(id)
    // 连点两个会话时，迟到的响应直接丢弃
    if (token !== openToken) {
      return
    }
    const events = fetched.events
    if (!found && session.value?.id !== id) {
      // 列表里还没这条（本轮刚发、尚未回写预览）：单独取元数据，别让右栏挂在不存在的会话上
      await attachSessionMeta(id)
      if (token !== openToken) {
        return
      }
    }
    // 用已取到的事件补齐标题/轮次，避免续订期间左栏仍是「新对话」且被当成空壳
    syncSessionFromEvents(events)
    // 有内存增量 = 这一轮确实在跑且能看到过程：直接进续订，第一拍就是最新内容。
    // 终态不再续，避免重启收口后的旧会话一直显示进行中
    if (fetched.live && events.length && sessionStillRunning(progressStatus(id))) {
      // 增量比刷新前的快照新，必须用它首发，不能保留旧快照
      beginResume(id, events, false, true)
      return
    }
    // 末尾不是助手正文/失败说明，说明这一轮仍在执行：续订并保留进行中卡。
    // 过旧的「进行中」是历史僵尸行，只回放已落库内容、不自动轮询，避免每次重进都白转一圈
    if (shouldResume(id, events)) {
      // 有快照说明刷新前已收到过更多内容：首次渲染保留快照，避免先闪一下空回放
      beginResume(id, events, !!snapshot, fetched.live)
      return
    }
    // 本轮已落库收尾：以服务端事件为准，快照完成使命
    turns.value = attachRouterTrace(foldNextMessageContentTurns(turnsFromEvents(events)))
    clearSnapshot(id)
    dropLive(id)
    // 计划停在待批准时不会再有后续事件，按钮只能靠专用接口恢复
    await restorePendingPlan(id, token)
  } catch {
    if (token === openToken) {
      pageError.value = '会话事件加载失败'
    }
  }
}

/**
 * 有事件但末尾收在「待批准计划」时补一次待批准查询。
 * 事件里只有 plan(PENDING)，拿不到「这份计划是否还能批准」（可能已过期或已被消费），
 * 所以按钮的显隐必须以专用接口为准，不能只看事件。
 *
 * @param id    会话主键
 * @param token 打开令牌；响应回来时已切了会话就丢弃
 */
async function restorePendingPlan(id: number, token: number) {
  const pending = await fetchPendingPlanSafe(id)
  if (token !== openToken) {
    return
  }
  applyPendingPlan(id, pending)
}

/**
 * 读待批准计划；失败返回 null，不影响已渲染的时间线。
 * @param id 会话主键
 */
async function fetchPendingPlanSafe(id: number) {
  try {
    const { data } = await getPendingTrialPlan(id)
    return data.data || null
  } catch {
    return null
  }
}

/**
 * 读编排根下当前待批的子计划；失败返回 null，不影响已渲染的时间线。
 *
 * @param id 会话主键
 */
async function fetchChildPendingSafe(id: number) {
  try {
    const { data } = await getPendingChildPlan(id)
    return data.data || null
  } catch {
    return null
  }
}

/**
 * 刷新「子计划待批准」卡片。刷新页面后 SSE 已断，按钮只能靠这条接口恢复。
 *
 * @param id 会话主键
 */
async function refreshChildPending(id: number) {
  const pending = await fetchChildPendingSafe(id)
  // 响应回来时已切了会话就丢弃，避免把上一个会话的待批卡片画到新会话上
  if (session.value?.id !== id) {
    return
  }
  childPending.value = pending
}

/**
 * 批准 / 拒绝编排根下的子专家计划。
 *
 * <p>批准接口只负责唤醒等待中的子线程，不代替根跑完整轮，因此这里不需要轮询进度：
 * 根 SSE 仍在连接上，子继续执行后的 PLAN / STEP / 终答都会照常推送。
 *
 * @param approved true＝批准，false＝拒绝
 */
async function decideChildPlan(approved: boolean) {
  const target = childPending.value
  const id = session.value?.id
  if (!target || id == null || childDeciding.value) {
    return
  }
  childDeciding.value = true
  pageError.value = ''
  try {
    if (approved) {
      await approveTrialPlan(id, target.routeKey)
    } else {
      await rejectTrialPlan(id, target.routeKey)
    }
    // 先本地收起卡片：接口成功后同一 route_key 已不可再批
    childPending.value = null
    if (!approved) {
      ElMessage.info('已拒绝该子计划，该子会记为失败，其它子继续')
    }
  } catch (error) {
    pageError.value = error instanceof Error ? error.message : approved ? '批准子计划失败' : '拒绝子计划失败'
    // 失败时按服务端真实状态回填（可能已超时/已被处理），别让前端硬留一张过期卡片
    await refreshChildPending(id)
  } finally {
    childDeciding.value = false
  }
}

/**
 * 把待批准状态写回时间线：只有服务端确认仍待批准的那一轮才显示按钮。
 * 计划已失效（过期 / 已消费）时清掉标记，避免点出「没有待批准的计划」错误。
 *
 * @param id      会话主键
 * @param pending 待批准计划；null 表示没有
 */
function applyPendingPlan(id: number, pending: TrialPlanView | null) {
  if (session.value?.id !== id) {
    return
  }
  for (const turn of turns.value) {
    if (turn.role !== 'assistant') {
      continue
    }
    turn.planPending = !!pending && turn.planId === pending.planId
  }
}

/** 会话元数据兜底：事件接口可用但列表还没回写时，用它补齐状态与标题。 */
async function attachSessionMeta(id: number) {
  try {
    const { data } = await getTrialSession(id)
    if (data.data) {
      session.value = data.data
    }
  } catch {
    // 取不到元数据不影响展示已落库的事件
  }
}

/**
 * 续订判定用的状态。列表行优先，避免本地壳还停在 RUNNING 时盖掉服务端终态。
 * @param id 会话主键
 */
function progressStatus(id: number): string | undefined {
  const listed = history.value.find((item) => item.id === id)
  if (listed?.status) {
    return listed.status
  }
  if (session.value?.id === id) {
    return session.value.status
  }
  return undefined
}

/**
 * 重进后是否要续订。终态不续。其余两种情况仍要：
 * 1. 已有事件且末尾不是助手正文/失败说明 —— 本轮还在跑；
 * 2. 事件为空但会话是刚建的 —— USER 事件可能还没入库，属于本轮刚开始的极短窗口。
 * 历史僵尸 RUNNING（末尾事件很久以前）不续订，避免每次重进都白转一圈。
 * @param id     会话主键
 * @param events 刚拉到的事件
 */
function shouldResume(id: number, events: TrialEvent[]) {
  const current = session.value
  const same = !!current && current.id === id
  return shouldResumeTurn({
    status: progressStatus(id),
    open: hasOpenTurn(events),
    stale: openTurnStale(events, RESUME_FRESH_MS),
    hasEvents: events.length > 0,
    pendingMs: PENDING_FIRST_EVENT_MS,
    sessionStamp: same ? parseSessionTime(current?.startTime || current?.updateTime) : 0,
    sameSession: same
  })
}

/**
 * 重进续订：本页没有 SSE 时（整页刷新 / 从列表点开），靠轮询把这一轮「续」出来。
 *
 * 优先读 `/live-events`（服务端内存镜像）：那里有思考、工具、正文的实时增量，
 * 因此刷新后也能边跑边看，不必等整轮落库。
 * 该接口在整轮结束后立即为空（多实例部署时读不到本实例的轮次也一样），
 * 此时回退到 `/events`：它才是权威数据，末尾收尾即本轮结束。
 * 两者都拿不到内容时如实标成断线，不假装还在思考。
 * @param id          会话主键
 * @param first       刚拉到的事件，作为首次渲染与等待起点依据
 * @param keepCurrent true 表示右栏已有更完整的内容（刷新前快照），首次渲染不要用它拍平
 * @param liveMode    true 表示 first 里含内存增量，本轮仍在跑，末尾卡要标成 streaming
 */
function beginResume(id: number, first: TrialEvent[], keepCurrent = false, liveMode = false) {
  const token = ++pollToken
  const startTime = Date.now()
  resumeStartedAt = startTime
  resumingId = id
  // 重进时确认仍在执行：登记到模块级 running，左栏该行显示转圈直到收尾
  markTurnRunning(id, true)
  // 有内存增量说明确实在跑且能看到过程，不算断线
  detached.value = !liveMode && !hasLiveStream(id)
  /*
   * 内存增量比刷新前快照新：必须首发用它。
   * 快照可能停在推理 / 工具还没到达的那一拍，继续保留会让「已经出现过的过程」消失；
   * 只在拿不到内存增量的纯落库回放里才保留快照，避免先闪一版不完整的历史。
   */
  const keepSnapshot = keepCurrent && !liveMode
  resumeSignature = keepSnapshot ? signOf(first) : ''
  if (!keepSnapshot) {
    applyResumeEvents(id, first, liveMode)
  }
  scheduleResume(id, token, startTime)
}

/**
 * 拉这一轮的最新可见内容，并与已落库的历史合并。
 *
 * 为什么必须合并：`/live-events` 只有**当前这一轮**（会话可能已经聊过多轮），
 * 直接用它渲染会把之前的对话全弄丢。落库事件按 seq 与 live 事件天然衔接
 * （live 的用户事件用的是真实 nextSeq），所以按 seq 去重合并即可。
 *
 * 顺序：先读内存快照（有增量就渐进），再读落库事件补历史；
 * 整轮结束后快照为空，落库事件成为唯一来源。
 * @param id 会话主键
 * @return live 为 true 表示这一轮仍在跑且有实时增量；events 为合并后的事件
 */
async function fetchResumeEvents(id: number): Promise<{ live: boolean; events: TrialEvent[] }> {
  // 两个接口并行：先出首屏比省一次请求更重要；live 失败也不影响落库事件
  const [persisted, liveResp] = await Promise.all([listTrialEvents(id), fetchLiveSafe(id)])
  const stored = persisted.data.data || []
  const live = liveResp
  if (live.length) {
    return { live: true, events: mergeBySeq(stored, live) }
  }
  return { live: false, events: stored }
}

/**
 * 读内存快照，失败时返回空数组。
 * 老后端没有这个接口、或多实例读不到本进程的轮次，都属于正常情况，不该让整次续订失败。
 * @param id 会话主键
 */
async function fetchLiveSafe(id: number): Promise<TrialEvent[]> {
  try {
    const { data } = await listTrialLiveEvents(id)
    return data.data || []
  } catch {
    return []
  }
}

/**
 * 按 seq 合并两份事件，后者覆盖同序号的旧值，结果按 seq 升序。
 * 同一轮里 live 的事件比落库的更新（落库要等整轮结束），所以 live 优先。
 * @param stored 已落库事件
 * @param live   内存快照事件
 * @return 合并后的事件列表
 */
function mergeBySeq(stored: TrialEvent[], live: TrialEvent[]): TrialEvent[] {
  const bySeq = new Map<number, TrialEvent>()
  for (const item of stored) {
    bySeq.set(item.seq ?? 0, item)
  }
  for (const item of live) {
    bySeq.set(item.seq ?? 0, item)
  }
  return [...bySeq.values()].sort((a, b) => (a.seq ?? 0) - (b.seq ?? 0))
}

/**
 * 当前宿主是否不在前台。整页不传失活，始终视为在前台。
 *
 * @return true 表示多智能体页已切走或运行抽屉已关闭，续订只停表
 */
function hostPageHidden(): boolean {
  if (props.variant !== 'ma' && props.variant !== 'drawer') {
    return false
  }
  return props.pageActive === false
}

/**
 * 执行一拍续订拉取。会话已切走 / 组件销毁时令牌失配，直接退出。
 * 多智能体页失活或运行抽屉关闭时不重放、不续订，已有对话留在缓存里。
 *
 * @param id        会话主键
 * @param token     本轮续订令牌
 * @param startTime 本轮续订起始时刻，用于超时判断
 */
async function tickResume(id: number, token: number, startTime: number) {
  if (token !== pollToken) {
    return
  }
  // 隐藏页不拉：切回来再补一拍，避免后台每 2 秒重放
  if (hostPageHidden()) {
    return
  }
  // 超过硬顶就停：库里僵尸 RUNNING 不该让前端一直转
  if (Date.now() - startTime > RESUME_MAX_MS) {
    finishResume()
    pageError.value = '本轮等待超时，请稍后重新打开会话查看结果'
    return
  }
  try {
    const { live, events } = await fetchResumeEvents(id)
    if (token !== pollToken) {
      return
    }
    // 请求期间切走：丢弃这一拍，切回再补拉，不把隐藏页刷一遍
    if (hostPageHidden()) {
      return
    }
    // 拿到内存增量 = 真在跑且能看到过程，不再标断线
    if (live) {
      detached.value = false
      applyResumeEvents(id, events, true)
      scheduleResume(id, token, startTime)
      return
    }
    // 没有增量：要么本轮已结束（events 收尾），要么只能等落库
    detached.value = true
    applyResumeEvents(id, events)
    // 事件一直为空说明这一轮其实没起来（发问被拒等）：短等后静默停止，不空转满整轮上限
    if (!events.length && Date.now() - startTime > RESUME_EMPTY_MS) {
      finishResume()
      return
    }
    // 内存快照已空 = 这一轮结束了。此时 events 是权威数据，末尾收尾即收工。
    // 不能拿 live 增量来判收尾：live 的 assistant 是流式中间态，会被误判成已结束。
    if (events.length && !hasOpenTurn(events)) {
      // 本轮已落库收尾：以服务端事件为准，快照与流式登记完成使命
      clearSnapshot(id)
      dropLive(id)
      finishResume()
      // 刷新左栏取最新预览/轮次
      await refreshHistoryHead()
      return
    }
    scheduleResume(id, token, startTime)
  } catch {
    if (token !== pollToken) {
      return
    }
    if (hostPageHidden()) {
      return
    }
    // 单次失败不放弃，下一拍继续；连续失败由超时兜底
    scheduleResume(id, token, startTime)
  }
}

/** 排下一次轮询。会话已切走 / 组件销毁 / 宿主失活时不挂表。 */
function scheduleResume(id: number, token: number, startTime: number) {
  // 失活只停表：保留 resumingId 与已有对话，切回再补拉
  if (hostPageHidden()) {
    return
  }
  pollTimer = window.setTimeout(() => {
    void tickResume(id, token, startTime)
  }, RESUME_POLL_MS)
}

/**
 * 宿主回到前台：本轮仍在续订时先补拉一次，再恢复轮询。
 * 直播 SSE 仍在时 resumingId 为空，这里直接返回，不另起一套续订，也不改模块级直播的消费方式。
 */
async function catchUpHostResume() {
  if ((props.variant !== 'ma' && props.variant !== 'drawer') || props.pageActive === false) {
    return
  }
  const id = resumingId
  if (id == null || session.value?.id !== id) {
    return
  }
  await tickResume(id, pollToken, resumeStartedAt)
}

/**
 * 把轮询到的全量事件重放成时间线；仍进行中则把末尾卡标成 streaming。
 * 事件为空（USER 尚未入库）时也要挂一张进行中的卡片，让粘性状态条有落点。
 * @param id     会话主键
 * @param events 已合并的事件
 * @param live   true 表示这一轮仍在跑（来自内存快照），末尾卡一律标成 streaming。
 *               false 时按落库事件结尾推断，避免把已结束的历史轮次画成进行中。
 */
function applyResumeEvents(id: number, events: TrialEvent[], live = false) {
  // 签名不变说明这一拍没有新内容：不重放，省掉整表重渲和强制滚动
  const signature = signOf(events)
  if (signature === resumeSignature) {
    return
  }
  resumeSignature = signature
  if (!events.length) {
    const placeholder = assistantTurn('live-tail', 'streaming')
    placeholder.phase = 'planning'
    turns.value = attachRouterTrace([placeholder])
    bindLiveTurns(id, turns.value)
    return
  }
  turns.value = attachRouterTrace(foldNextMessageContentTurns(turnsFromEvents(events)))
  // live 的 assistant 是流式中间态，hasOpenTurn 会误判成已收尾，故用显式标志
  if (!userHalted.value && (live || hasOpenTurn(events))) {
    turns.value = attachRouterTrace(markLiveTail(turns.value, events))
  }
  // 用户已经点了停止：轮询不能把末尾再标回进行中
  if (userHalted.value) {
    markHaltedTail()
  }
  // 续订期间数组会被整体替换；同步回模块级登记项，
  // 否则「切走再切回」拿到的还是旧的、已废弃的数组
  bindLiveTurns(id, turns.value)
  syncSessionFromEvents(events)
}

/**
 * 事件集合的指纹，用于判断这一拍有没有新内容。
 *
 * 不能只看「条数 + 末尾 seq」：内存增量是向同一条事件续写（seq 与条数都不变），
 * 那样算出来的指纹恒定，界面就会卡住不动、直到整轮结束才一次刷出 —— 正是要修的现象。
 * 因此把末尾正文长度也算进去。
 * @param events 事件列表（按 seq 升序）
 */
function signOf(events: TrialEvent[]) {
  if (!events.length) {
    return '0'
  }
  const last = events[events.length - 1]
  const text = last.contentText || last.summary || ''
  return `${events.length}:${last.seq ?? 0}:${text.length}`
}

/**
 * 用本页已收到的时间线补当前会话的标题与轮次。
 * `openHistory` 接上模块级 live 时手里没有 events（events 要等整轮落库才有），
 * 若不从 turns 反推，「关面板再开」后左栏这一行会一直是「新对话」。
 * @param id    会话主键
 * @param turns 本轮时间线
 */
function syncSessionFromTurns(id: number, turns: ChatTurn[]) {
  const current = session.value
  if (!current || current.id !== id || isTempSession(current)) {
    return
  }
  const asked = turns.filter((turn) => turn.role === 'user').length
  const firstUser = turns.find((turn) => turn.role === 'user')
  const text = (firstUser?.text || '').trim()
  const hasTitle = (current.lastMsgPreview || '').trim().length > 0
  const count = current.messageCount ?? 0
  if (asked <= count && (hasTitle || !text)) {
    return
  }
  session.value = {
    ...current,
    messageCount: Math.max(count, asked),
    lastMsgPreview: hasTitle ? current.lastMsgPreview : text.slice(0, 80)
  }
  patchKnown(id, {
    messageCount: session.value.messageCount,
    lastMsgPreview: session.value.lastMsgPreview
  })
}

/**
 * 后端要等整轮结束才回写 message_count / last_msg_preview，续订期间列表接口里的当前条还是 0 轮次；
 * 本地先按事件补齐，左栏才不会一直显示「新对话」，也不会被当成未提问空壳。
 */
function syncSessionFromEvents(events: TrialEvent[]) {
  const current = session.value
  if (!current || isTempSession(current)) {
    return
  }
  const asked = events.filter((item) => item.eventType === 'user').length
  const preview = events.find((item) => item.eventType === 'user')
  const text = (preview?.contentText || preview?.summary || '').trim()
  const hasTitle = (current.lastMsgPreview || '').trim().length > 0
  const count = current.messageCount ?? 0
  if (asked <= count && (hasTitle || !text)) {
    return
  }
  session.value = {
    ...current,
    messageCount: Math.max(count, asked),
    lastMsgPreview: hasTitle ? current.lastMsgPreview : text.slice(0, 80)
  }
  // 同步进本地登记表：切走之后左栏补行要用这份已补齐的标题
  patchKnown(current.id, {
    messageCount: session.value.messageCount,
    lastMsgPreview: session.value.lastMsgPreview
  })
}

/**
 * 服务端会话行与本地已补齐的值合并。
 * 服务端是权威，但「本轮执行中」这两列还没回写（0 轮次 + 空标题），
 * 直接用会把已按事件补齐的标题清空、并让当前条再次被判成未提问空壳。
 * @param fresh  列表接口返回的该会话
 * @param local  本地当前对象（可能已按事件补齐）
 * @return 合并后的会话
 */
function mergeSessionMeta(fresh: TrialSession, local?: TrialSession): TrialSession {
  if (!local || local.id !== fresh.id) {
    return fresh
  }
  return {
    ...fresh,
    messageCount: Math.max(fresh.messageCount ?? 0, local.messageCount ?? 0),
    lastMsgPreview: (fresh.lastMsgPreview || '').trim() || local.lastMsgPreview,
    // 标题可能已由异步任务写入：「服务端有值就覆盖，没值不要清掉本地已显示的那条」
    sessionTitle: (fresh.sessionTitle || '').trim() || local.sessionTitle,
    titleSource: (fresh.sessionTitle || '').trim() ? fresh.titleSource : local.titleSource
  }
}

/** 结束续订：停轮询并摘掉转圈。内容保留在 turns 里，不闪白。 */
function finishResume() {
  const id = resumingId
  stopPolling()
  // 只清本次续订的会话；别的行若有状态各自负责
  if (id != null) {
    finishLive(id)
  }
  // 等待落库的提示随续订一起结束
  detached.value = false
}

/**
 * 只停轮询，不动左栏转圈。用于发送接管展示：这一轮马上由 SSE 驱动，转圈应继续。
 */
function stopPolling() {
  if (pollTimer) {
    window.clearTimeout(pollTimer)
    pollTimer = undefined
  }
  pollToken += 1
  resumingId = undefined
  resumeStartedAt = 0
  resumeSignature = ''
}

/**
 * 主动中断续订（打开别的会话、切 Agent、关窗）。
 * 只停本组件的轮询；**不动 running 状态**——那一轮可能还在服务端跑，
 * 也可能正由模块级 SSE 消费。转圈该由 trialStream 的登记项决定，不由「是否切走」决定，
 * 否则「切走再切回」就会看到转圈凭空消失、再凭空出现。
 */
function stopResume() {
  stopPolling()
  // 断线提示只对这一路续订有效，切走/关窗即失效
  detached.value = false
}

/**
 * 把当前助手轮收成「已中断」。顶部的「工具执行中」只认 streaming，这里改掉状态它就会消失。
 */
function markHaltedTail() {
  for (let i = turns.value.length - 1; i >= 0; i -= 1) {
    const turn = turns.value[i]
    if (!turn || turn.role !== 'assistant') {
      continue
    }
    haltedPhase = turn.phase || 'tool'
    turn.status = 'error'
    turn.phase = 'error'
    appendError(turn, '已中断')
    return
  }
}

/**
 * 停掉正在执行的这一轮。复用会话取消接口：后端在执行中改为中断，不把会话收成不可再发。
 */
async function stopRun() {
  const current = session.value
  if (!current || isTempSession(current) || userHalted.value) {
    return
  }
  userHalted.value = true
  haltedSessionId = current.id
  markHaltedTail()
  try {
    await cancelTrialSession(current.id)
  } catch (error) {
    // 接口没接上：撤回本地的「已中断」，让进行中的这一轮继续显示
    userHalted.value = false
    haltedSessionId = undefined
    undoHaltedTail()
    pageError.value = error instanceof Error ? error.message : '停止失败'
  }
}

/** 停止请求被拒绝时，去掉刚加上的「已中断」，把末尾助手轮放回进行中。 */
function undoHaltedTail() {
  for (let i = turns.value.length - 1; i >= 0; i -= 1) {
    const turn = turns.value[i]
    if (!turn || turn.role !== 'assistant') {
      continue
    }
    turn.blocks = turn.blocks.filter((block) => !(block.kind === 'error' && block.text === '已中断'))
    turn.status = 'streaming'
    turn.phase = haltedPhase === 'error' ? 'tool' : haltedPhase
    return
  }
}

/**
 * 方案中栏的输入发送：停等期间用户手打答复也要回到等待中的那一轮。
 *
 * <p>与点选选项卡同一语义：后端不会为「对询问的回复」写 USER 事件，前端若另起一轮，
 * 直播里计划卡会出现第二张。带附件时后端按新问题处理，这里也不合并。
 *
 * @param content 用户输入
 * @param images  图片 data URI
 * @param files   非图片文件
 * @param order   图文混排顺序
 */
function onMaSend(
  content: string,
  images?: string[],
  files?: { name: string; size: number; dataUrl: string }[],
  order?: Array<'image' | 'file'>
) {
  const last = maGroups.value[maGroups.value.length - 1]
  const waitingTurn = last?.choice?.waiting === true ? last.assistant : undefined
  const hasAttachments = !!(images?.length || files?.length)
  if (waitingTurn && !hasAttachments) {
    void sendReplyInTurn(content, waitingTurn.key)
    return
  }
  void send(content, images, files, order)
}

/**
 * 试跑页点选专家给出的可点选项。
 *
 * <p>方案运行页（variant=ma）与主页保持同一交互：点选是「回复询问」，不是新开一轮提问，
 * 因此不插用户气泡、不新起助手轮，SSE 增量继续长在等待中的那一轮；否则计划卡会出现第二张、
 * 路由也会看起来像又派发了一次。
 *
 * <p>单 Agent 试跑（drawer / page）没有停等续跑语义，仍按原来的「发一句话」处理。
 *
 * @param from          方案页是所属助手轮 key；单 Agent 页是 option id
 * @param second        方案页是 option id；单 Agent 页是选项文案
 * @param label         方案页的选项文案；单 Agent 页不传
 * @param choiceEventId 被点选项卡的 CHOICE 事件主键；可空
 */
function onChatChoiceSelected(optionId: string, label: string, choiceEventId?: number) {
  /*
   * 聊天面板（单 Agent / 非 ma 方案）只有「选项 + 文案」两段语义；
   * 第三个参数是主键，不能当成方案页的 label，否则会把主键当文案发出去。
   */
  onChoiceSelected(optionId, label, undefined, choiceEventId)
}

/**
 * 统一入口：MaRunFlow 走四段参数，ChatPanel 先经 {@link onChatChoiceSelected} 归一。
 */
function onChoiceSelected(from: string, second: string, label?: string, choiceEventId?: number) {
  const schemeTurnKey = label == null ? '' : from
  const optionId = label == null ? '' : second
  const text = label == null ? second : label
  if (!text || sending.value) {
    return
  }
  // 方案停等：只认本会话里仍存在的等待轮，找不到就退回普通发送，避免把回复写丢
  if (schemeTurnKey && turns.value.some((turn) => turn.key === schemeTurnKey && turn.role === 'assistant')) {
    /*
     * 方案页点选走 /choice：带上被点卡的主键，后端只续这一次等待。
     * 不能当普通消息再发一遍——旧卡选项 id 相同时，普通发送会命中会话里更新的另一条等待。
     */
    if (optionId) {
      void sendChoiceInTurn(optionId, text, schemeTurnKey, choiceEventId)
      return
    }
    void sendReplyInTurn(text, schemeTurnKey)
    return
  }
  void send(text)
}

/**
 * 发送一条试跑消息并推进流式事件。
 *
 * @param content 用户输入正文
 * @param images  待发送图片（dataUrl）
 * @param files   待发送附件
 * @param order   图文混排顺序
 */
async function send(
  content: string,
  images?: string[],
  files?: { name: string; size: number; dataUrl: string }[],
  order?: Array<'image' | 'file'>
) {
  await runSend(content, images, files, order)
}

/**
 * 方案停等续跑：把选项文案当作回复，增量继续写进等待中的那一轮。
 *
 * <p>与 {@link send} 分开是为了不改 `@send` 的既有签名（工作台还会传 customAnswer）；
 * 这里只在试跑页的 MA 中栏使用。
 *
 * @param content 选项的服务端权威文案
 * @param turnKey 等待中的助手轮 key
 */
async function sendReplyInTurn(content: string, turnKey: string) {
  await runSend(content, undefined, undefined, undefined, turnKey)
}

/**
 * 方案停等点选：走 `/choice` 续作，并带上被点选项卡的落库主键。
 *
 * <p>与 {@link sendReplyInTurn} 的区别：普通发送只带文案，后端无法判断点的是哪一张；
 * 同一选项 id 出现在多张卡上时会命中会话里最新的等待。这里把主键与 optionId 一起
 * 交给后端，旧卡 / 失效卡不会续到另一条等待。
 *
 * @param optionId      被点选项标识
 * @param label         选项展示文案（本地回执用）
 * @param turnKey       选项所在助手轮
 * @param choiceEventId 被点选项卡的 CHOICE 事件主键
 */
async function sendChoiceInTurn(optionId: string, label: string, turnKey: string, choiceEventId?: number) {
  if (choiceEventId != null) {
    // 已答复：卡上已有「您的选择」，不再发请求；已失效：明确提示，不续别的等待
    const clicked = choiceBlockByEventId(turns.value, choiceEventId)
    if (clicked?.choice?.reply) {
      return
    }
    if (!isCurrentWaitingChoice(turns.value, choiceEventId)) {
      ElMessage.warning('这张选项卡已失效，请选择当前等待的选项')
      return
    }
  }
  await runSend(label, undefined, undefined, undefined, turnKey, { optionId, choiceEventId })
}

/**
 * 发送一条试跑消息并推进流式事件（内部实现）。
 *
 * @param content 用户输入正文
 * @param images  待发送图片（dataUrl）
 * @param files   待发送附件
 * @param order   图文混排顺序
 * @param replyTurnKey 停等续跑时等待中的助手轮 key；传了就不插用户气泡、不新起助手轮
 * @param choice       方案停等点选：选项 id + 被点卡主键；传了走 /choice 而不是普通消息
 */
async function runSend(
  content: string,
  images?: string[],
  files?: { name: string; size: number; dataUrl: string }[],
  order?: Array<'image' | 'file'>,
  replyTurnKey?: string,
  choice?: { optionId: string; choiceEventId?: number }
) {
  if (sending.value || (!session.value && !draftReady.value)) {
    return
  }
  if ((!session.value || isTempSession(session.value)) && !ownerId.value) {
    return
  }
  sending.value = true
  userHalted.value = false
  haltedSessionId = undefined
  pageError.value = ''
  // 本轮业务幂等键：一次点击生成一次。网络重试 / 浏览器重放同一个请求时复用该键，
  // 服务端据此保证「只插一条用户消息、只跑一轮模型、只记一条流水」。
  const idempotencyKey = newTrialIdempotencyKey()
  // 新一轮开始：上一轮遗留的子计划待批卡片必须清掉，避免误导
  childPending.value = null
  // 手动发问接管展示：只停轮询，保留本会话的转圈（这一轮改由 SSE 驱动）。
  // 续订期间发送按钮是禁用的（服务端也会拒「该会话正在执行」），正常不会走到这里
  stopPolling()
  /*
   * 停等续跑（方案页点选项）：复用等待中的那一轮，不插用户气泡、不新起助手轮。
   * 服务端本来就不会为「对询问的回复」写 USER 事件；前端若另起一轮，计划卡会出现第二张，
   * 刷新后才合并，直播中会与主页表现不一致。
   */
  const replyTurn = replyTurnKey
    ? turns.value.find((turn) => turn.key === replyTurnKey && turn.role === 'assistant')
    : undefined
  let live: ChatTurn
  if (replyTurn) {
    /*
     * 停等续跑：先把等待中的选项收成「已答复」，再开流。
     * 只有被点的就是当前等待时才当场收口；旧卡不能因为选项 id 相同被假写成「您的选择」。
     * 后端的 replied CHOICE 会随直播帧推回来，刷新后也是同一张卡的状态。
     */
    if (isCurrentWaitingChoice(turns.value, choice?.choiceEventId)) {
      /*
       * 回执已写下、仍在等下一条：这一句是补上的内容，不能改写第一句回执。
       * 普通停等答复仍把选择写进询问卡。
       */
      if (turnAwaitingBroughtContent(replyTurn)) {
        attachBroughtContent(replyTurn, content)
      } else {
        markWaitingChoiceReplied(replyTurn, content, choice?.choiceEventId)
      }
    }
    replyTurn.status = 'streaming'
    replyTurn.phase = 'planning'
    replyTurn.startTime = Date.now()
    live = replyTurn
  } else {
    turns.value = [
      ...turns.value,
      {
        key: `local-u-${Date.now()}`,
        role: 'user',
        text: content,
        images: images?.length ? [...images] : undefined,
        attachments: pendingAttachments(images, files, order),
        blocks: [],
        phase: 'done',
        status: 'done',
        startTime: 0
      }
    ]
    // 取数组里的响应式代理再改，裸对象上的增量不会驱动思考/终答边收边渲
    turns.value = [...turns.value, assistantTurn(`local-a-${Date.now()}`, 'streaming')]
    live = turns.value[turns.value.length - 1]
  }
  // 不再 abort：关面板后读流与增量累积继续，重开直接接上这份响应式数据。
  // 这是「渐进显示」的前提——中间过程只走 SSE、不落库，断了就只能等整轮落库。
  // controller 仍要传：页面卸载时浏览器会自行中断连接，这里只提供句柄便于将来显式中断。
  const controller = new AbortController()
  let persisted = false
  /*
   * MA 调试页中栏的身份游标：与对话页（useWorkbenchChat）同一套口径——begin 建块、
   * 终态收口、归属切换后把思考 / 工具 / 正文记在当前参与者名下。
   * 只在 variant=ma 打开：单 Agent 试跑与工作台走各自的投影，块上身份口径不能跟着变。
   */
  const trackIdentity = props.variant === 'ma'
  const speaker = {
    id: '',
    name: '',
    kind: '',
    depth: undefined as number | undefined
  }
  // 本次发问实际打到哪个会话，收尾时按它摘转圈、落快照，避免中途 session 被换掉而清错对象
  let sessionId: number | undefined
  // 增量回调里用来节流写快照的会话 id（闭包里 sessionId 可能还没赋值）
  const touchSnapshot = () => {
    if (sessionId != null) {
      saveSnapshot(sessionId)
    }
  }
  try {
    sessionId = session.value && !isTempSession(session.value) ? session.value.id : undefined
    // 临时条 / 纯草稿：首问才落库；失败仍留临时态可再发
    if (sessionId == null) {
      try {
        // 入口决定建会话的接口：虚拟根走方案，绑根仍按 agentId
        const { data } = maMode.value
          ? await createMaTrialSession(ownerId.value as number)
          : await createTrialSession(ownerId.value as number)
        const created = data.data
        const preview = content.trim().slice(0, 80)
        session.value = {
          ...created,
          messageCount: 1,
          lastMsgPreview: (created.lastMsgPreview || '').trim() || preview
        }
        sessionId = created.id
        draftReady.value = false
        // 立刻记住：这之后关掉面板 / 刷新，重进也要能回到本轮（此时库里还没有预览和轮次）
        rememberTrialSession(ownerId.value as number, created.id, maMode.value ? 'ma' : 'agent')
        // 临时转正：立刻出现在左栏（loadHistory 稍后对齐服务端）
        history.value = [session.value, ...history.value.filter((row) => row.id !== created.id && !isTempSession(row))]
        rememberKnown(session.value)
      } catch {
        live.status = 'error'
        live.phase = 'error'
        pageError.value = '新建会话失败'
        return
      }
    }
    // 登记到模块级：关面板后读流继续、转圈不丢、重开能直接接上这份时间线
    beginLive(sessionId, turns.value)
    /*
     * 方案点选走 /choice（带被点卡主键），普通发送仍走 /messages。
     * 两者共用下面同一份 handlers：帧协议完全一致，只换端点与载荷。
     */
    const sendStream = replyTurn && choice
      ? (handlers: Parameters<typeof streamTrialChoice>[2]) =>
        streamTrialChoice(sessionId as number, choice.optionId, handlers,
          controller.signal, choice.choiceEventId)
      : (handlers: Parameters<typeof streamTrialMessage>[2]) =>
        streamTrialMessage(sessionId as number, content, handlers,
          controller.signal, images, idempotencyKey, files, order)
    await sendStream({
      onPhase: (phase) => {
        if (userHalted.value) {
          return
        }
        live.phase = phase
      },
      onParticipant: (participant) => {
        // 身份帧先建占位卡（kind 也落块上）：回放 / 中栏据此把方案外壳和真专家区分开
        appendParticipantBegin(live, participant)
        /*
         * 入口身份与名字落到轮上：虚拟根试跑里本轮方案自己就是入口，方案身份块不会出现，
         * 中栏协调人卡片标题只能靠这一帧兜底（回放同一字段由 turnsFromEvents 写入）。
         * 入口帧在 SSE 上先于计划帧到达，标题从第一张协调人卡片起就是本名，不会先空一截。
         */
        if (participant.kind === 'gateway') {
          const entryId = (participant.id || '').trim()
          if (entryId) {
            live.entryParticipantId = entryId
          }
          const entryName = (participant.name || '').trim()
          if (entryName) {
            live.entryParticipantName = entryName
          }
        }
        if (trackIdentity && participant.state) {
          // 终态帧（begin=false + state）：这一步已经跑完，逐卡收口，不陪整轮一起转圈
          appendParticipantEnd(live, participant)
        }
        if (trackIdentity) {
          // 归属切换：后续增量记在这位名下；kind / depth 只在这一帧真带了才更新
          const nextId = (participant.id || '').trim()
          const samePerson = !!nextId && nextId === speaker.id
          speaker.id = nextId
          speaker.name = (participant.name || '').trim() || (samePerson ? speaker.name : '')
          const nextKind = (participant.kind || '').trim()
          if (nextKind) {
            speaker.kind = nextKind
          } else if (!samePerson) {
            speaker.kind = ''
          }
          if (typeof participant.depth === 'number') {
            speaker.depth = participant.depth
          } else if (!samePerson) {
            speaker.depth = undefined
          }
        }
        touchSnapshot()
      },
      onRoute: (summary) => {
        // judge 首个路由事件到达：先插编排调度卡（前端态），再记路由正文
        markRouterTrace(live)
        if (trackIdentity) {
          // 路由行带上身份：中栏据此把成员卡与正文归到同一人，回放也是同一份
          appendRoute(live, summary, speaker.id, speaker.name, undefined, {
            participantKind: speaker.kind,
            participantDepth: speaker.depth
          })
        } else {
          appendRoute(live, summary)
        }
        touchSnapshot()
      },
      onReasoning: (text) => {
        if (trackIdentity) {
          // 思考也带身份帧：主纠错的判定思考回放后要能挂回那条短交接
          appendText(live, 'reasoning', text, speaker.id, speaker.name, undefined, {
            participantKind: speaker.kind,
            participantDepth: speaker.depth
          })
        } else {
          appendText(live, 'reasoning', text)
        }
        touchSnapshot()
      },
      onVision: (text) => {
        // 识别结果是本轮素材：紧跟用户气泡出现，先于任何思考与终答
        live.phase = 'vision'
        appendVision(live, text)
        touchSnapshot()
      },
      onPreprocess: (view) => {
        live.phase = view.status === 'running'
          ? (view.hint && view.hint.includes('转写') ? 'speech' : 'preprocess')
          : 'preprocess'
        appendPreprocess(live, view)
        touchSnapshot()
      },
      onTool: (tool) => {
        // 已点停止后不再把状态条拉回「工具执行中」，但这条工具结果仍留在过程里
        if (!userHalted.value) {
          live.phase = 'tool'
        }
        if (trackIdentity) {
          appendTool(live, tool.line, tool.result, speaker.id, speaker.name, tool.sandbox)
        } else {
          appendTool(live, tool.line, tool.result, undefined, undefined, tool.sandbox)
        }
        touchSnapshot()
      },
      onPlan: (plan) => {
        // 结构化计划直接进计划卡；状态推进沿用同一 planId，不新插卡
        upsertPlan(live, {
          planId: plan.planId,
          state: plan.state,
          summary: plan.summary,
          steps: (plan.steps || []).map((step) => ({
            seq: step.seq,
            title: step.title,
            detail: step.detail || ''
          })),
          version: plan.version,
          members: plan.members,
          gates: plan.gates,
          join: plan.join,
          // 直播帧也带依赖派工标记：缺了它计划卡与中栏会退回单列，刷新后才变成多路
          dependencyDispatch: plan.dependencyDispatch,
          // 补人展示与回放同一份字段：丢了这两个，直播当下少「重排后的路线」且第一轮规划条混进新人
          replannedRoute: plan.replannedRoute,
          addedKeys: plan.addedKeys,
          cursor: plan.cursor
        })
        touchSnapshot()
      },
      onStep: (step) => {
        live.phase = 'tool'
        upsertStep(live, {
          seq: step.seq,
          title: step.title,
          state: step.state,
          text: step.text || '',
          line: step.line,
          planId: step.planId,
          memberKey: step.memberKey,
          round: step.round,
          dispatchId: step.dispatchId,
          dependsOn: step.dependsOn
        })
        touchSnapshot()
      },
      onChoice: (choice) => {
        /*
         * 停等选项直接进当前助手轮：chips 与服务端 CHOICE 事件同形，
         * 刷新后由回放再补一次身份，原位覆盖，不堆第二块。
         *
         * <p>归属取「最近一条带身份的成员 / 方案主路由」：动态补人的确认卡就挂在方案主的
         * 提议短句（准备补谁 + 这一版名单）下面，新人确认前还没上场，不能把它挂到上一位
         * 交卷成员卡里。刷新与回放按同一份参与者 id 落回同一条短句。
         *
         * <p>但「短句下面已经有一张选项卡」时退回成员归属：那是用户拒绝补人后重新挂回的
         * 到顶询问，它问的是被停住的那位成员，既不能顶掉确认卡的回执，位置也与现网一致。
         */
        const asMember = () => [...live.blocks].reverse().find(
          (block) => block.kind === 'route' && block.participantId && block.participantKind === 'agent'
        )
        const tail = live.blocks[live.blocks.length - 1]
        const owner = tail?.kind === 'choice'
          ? asMember()
          : [...live.blocks].reverse().find(
            (block) => block.kind === 'route' && block.participantId
              && (block.participantKind === 'agent' || block.participantKind === 'scheme-main')
          )
        appendChoice(
          live,
          {
            question: choice.question,
            options: choice.options,
            reply: choice.reply,
            waiting: choice.waiting,
            ...(choice.eventId != null ? { eventId: choice.eventId } : {})
          },
          owner?.participantId,
          owner?.participantName
        )
        touchSnapshot()
      },
      onChoiceRetract: () => {
        // 动态补人成功：停等没发生，撤回到顶卡
        retractWaitingChoice(live)
        touchSnapshot()
      },
      onChildPlanPending: (pending) => {
        // 子专家计划待批准：后端单批准槽保证同时只有一条，这里直接覆盖本地
        childPending.value = pending
      },
      onFileGenerated: (file) => {
        // 产物是结果而不是过程：不改 phase，避免状态条从「回答生成中」退回「工具执行中」。
        // 身份随帧下发时一并带上；单专家轮次没有身份，留空即可。
        appendFile(
          live,
          {
            fileName: file.fileName,
            size: file.size,
            downloadUrl: file.downloadUrl
          },
          file.participantId,
          file.participantName
        )
        touchSnapshot()
      },
      onAssistant: (text) => {
        if (userHalted.value) {
          return
        }
        if (live.phase !== 'done') {
          live.phase = 'answering'
        }
        if (trackIdentity) {
          // 正文带上身份：多成员计划里中栏按它把正文拆回各自的卡，不会混成一段
          appendText(live, 'assistant', text, speaker.id, speaker.name)
        } else {
          appendText(live, 'assistant', text)
        }
        touchSnapshot()
      },
      /**
       * 撤回刚流出去的中途说明：只摘正文，不在这里补思考。
       *
       * <p>后端紧接着会下发同一段 reasoning，补两次会重影；身份口径与 onAssistant 一致。
       */
      onAssistantRetract: (text) => {
        if (userHalted.value) {
          return
        }
        if (trackIdentity) {
          retractAssistantText(live, text, speaker.id, speaker.name)
        } else {
          retractAssistantText(live, text)
        }
        touchSnapshot()
      },
      onDone: (payload) => {
        persisted = true
        if (userHalted.value || payload.errorSummary === '已中断') {
          live.status = 'error'
          live.phase = 'error'
          appendError(live, '已中断')
        } else {
          live.status = payload.status === 'FAILED' ? 'error' : 'done'
          live.phase = payload.status === 'FAILED' ? 'error' : 'done'
        }
        // 停在待批准：不是失败，也不该显示「思考中」，等用户点批准或取消
        if (payload.planPending) {
          live.planPending = true
          live.status = 'done'
          live.phase = 'done'
        }
        // 根本轮已出终答（或整轮失败）：子计划不可能还在待批，本地卡片必须收起
        childPending.value = null
      },
      onError: (message) => {
        if (userHalted.value) {
          live.status = 'error'
          live.phase = 'error'
          appendError(live, '已中断')
          childPending.value = null
          return
        }
        live.status = 'error'
        live.phase = 'error'
        pageError.value = message
        // 连接断了就再也收不到批准结果，留着按钮只会点出「已失效」
        childPending.value = null
      }
    })
    // 落库成功后再用事件覆盖，避免把未入库的失败卡片刷掉。
    // done 到达时服务端已经写了轮次；先改掉创建接口带回的 0，防止紧接着的「新会话」把本条当空壳删掉
    if (persisted && session.value && session.value.id === sessionId) {
      const asked = session.value.messageCount ?? 0
      session.value = {
        ...session.value,
        messageCount: asked > 0 ? asked : 1,
        lastMsgPreview: (session.value.lastMsgPreview || '').trim() || content
      }
    }
    if (persisted) {
      // 落库完成：改用服务端事件重放，本轮流式登记与快照都完成使命
      finishLive(sessionId)
      // 只有用户还停在这个会话时才重放；发送中切到别处的话不能硬拉回来
      if (session.value?.id === sessionId) {
        await openHistory(sessionId, true)
      } else {
        dropLive(sessionId)
      }
      // 首轮标题由后端异步生成：先单查一次，再按 [3s, 8s] 补拉；空标题保持「新对话」
      if ((session.value?.messageCount ?? 0) <= 1) {
        await refreshSessionTitle(sessionId)
        scheduleTitleRefresh(sessionId)
      }
    } else if (live.status === 'streaming') {
      live.status = 'error'
      live.phase = 'error'
      if (!pageError.value) {
        pageError.value = '连接已结束'
      }
    }
    await refreshHistoryHead()
  } catch (error) {
    live.status = 'error'
    live.phase = 'error'
    pageError.value = error instanceof Error ? error.message : '发送失败'
  } finally {
    // 本轮结束（含失败 / 中断 / 连接断开）：转圈必须停，不能靠下一次拉列表才清。
    // 登记项保留内容，重开还能看到已收到的部分；下次打开时若已落库由 openHistory 丢弃。
    if (sessionId != null) {
      finishLive(sessionId)
    }
    sending.value = false
  }
}

/**
 * 批准待执行计划。后端接着跑剩余步骤，返回本轮事件；
 * 成功后按落库事件重放，让「待批准」那张计划卡换成执行中/已完成。
 *
 * <p>关键点：批准接口要跑完整轮才返回（可能几十秒到几分钟）。
 * 若等响应再更新，计划卡会一直停在「待批准」、按钮只原地转圈，界面与真实状态矛盾。
 * 因此这里做两件事：
 * 1. 发请求**之前**就把本地卡切到「执行中」并挂上进行态；
 * 2. 期间轮询内存快照，把「第 N 步进行中 → 完成」逐步补进时间线，而不是干等。
 * 服务端事件回来后仍以整段时间线为准（openHistory 重放会再对齐一次）。
 *
 * @param planId 该轮计划标识。仅用于本地定位，服务端按会话消费登记项
 */
async function approvePlan(planId?: string) {
  if (!session.value || isTempSession(session.value) || approving.value) {
    return
  }
  const id = session.value.id
  approving.value = true
  pageError.value = ''
  markTurnRunning(id, true)
  beginApprovedRun(planId)
  // 批准执行时的进展只能从内存快照拿到：先开一路轮询，让步骤边跑边出现
  const watcher = watchApproveProgress(id, planId)
  approveWatcher = watcher
  try {
    const { data } = await approveTrialPlan(id)
    const resp = data.data
    if (resp && resp.status === 'FAILED') {
      pageError.value = resp.errorSummary || '计划执行失败'
      advancePlanStateFor(planId, 'FAILED')
    }
    clearPendingPlanFlag(planId)
    // 接口只回本轮新增事件；必须重拉整段时间线，否则前面的用户气泡和「待批准」计划会丢。
    // 先丢掉本轮的本地流与快照，否则 openHistory 会去接那份即将过期的本地数组而不是服务端事件
    dropLive(id)
    finishLive(id)
    await openHistory(id, true)
    await refreshHistoryHead()
  } catch (error) {
    pageError.value = error instanceof Error ? error.message : '批准失败'
    // 失败时先收回本地进行态，再让服务端事件重新决定卡态：
    // 若计划其实还在待批准（网络抖动等），待批准查询会把按钮放回来；
    // 若已失效，卡片就停在实际状态上，不能由前端硬掰成「待批准」骗用户再点一次。
    endApprovedRun(planId)
    await openHistory(id, true)
  } finally {
    watcher.stop()
    if (approveWatcher === watcher) {
      approveWatcher = undefined
    }
    approving.value = false
    finishLive(id)
  }
}

/**
 * 批准执行期间增量轮询内存快照，把计划/步骤状态补进当前时间线。
 *
 * 与 {@link beginResume} 的区别：那条路径会整体替换 turns（历史 + 本轮全量），
 * 这里只做「就地合并」——把新到的 plan/step/思考/工具块按 upsert 规则并进最后一轮，
 * 因此不会打断已经在屏幕上的用户气泡与计划卡，也不会把终答插到计划之前。
 *
 * 轮询在调用方 `finally` 里停，且每次回调都核对当前会话是否仍是被批准的那个。
 * 抽屉关闭时 pause 只停表，批准请求继续；再打开 resume 先补一拍。
 *
 * @param id     被批准的会话主键
 * @param planId 该轮计划标识
 * @return 句柄，调用方负责 stop()；pause / resume 只给抽屉关闭期间用
 */
function watchApproveProgress(id: number, planId?: string) {
  let timer: number | undefined
  let stopped = false
  /** 抽屉关闭时为 true：停表但不把批准轮询整段作废 */
  let paused = false
  const tick = async () => {
    if (stopped || paused) {
      return
    }
    // 关闭期间不拉快照；再打开由 resume 补一拍
    if (hostPageHidden()) {
      paused = true
      return
    }
    try {
      const { data } = await listTrialLiveEvents(id)
      const events = data.data || []
      if (session.value?.id === id) {
        mergeApproveEvents(events, planId)
      }
    } catch {
      // 单次失败不打断：批准接口本身才是权威，这里只是让过程早点可见
    }
    if (!stopped && !paused && !hostPageHidden()) {
      timer = window.setTimeout(tick, APPROVE_POLL_MS)
    }
  }
  timer = window.setTimeout(tick, APPROVE_POLL_MS)
  return {
    stop() {
      stopped = true
      paused = false
      if (timer) {
        window.clearTimeout(timer)
        timer = undefined
      }
    },
    /** 抽屉关闭：停表，批准请求继续在后台跑 */
    pause() {
      paused = true
      if (timer) {
        window.clearTimeout(timer)
        timer = undefined
      }
    },
    /** 抽屉再打开：批准还没结束就先补一拍，再恢复间隔轮询 */
    resume() {
      if (stopped || !paused) {
        return
      }
      paused = false
      void tick()
    }
  }
}

/**
 * 批准执行期间已并入时间线的增量水位：键为「轮 key : seq : 类型」，值为已追加的字符数。
 *
 * 为什么需要它：内存快照里同一条 reasoning / assistant 事件是「续写」而非新增
 * （seq 不变、正文变长）。若每拍都把整段正文再 appendText 一次，
 * 思考与终答会被复制成好几份。这里只补新出现的那段后缀。
 */
const approveWatermark = new Map<string, number>()

/**
 * 把快照事件就地并入当前时间线。
 *
 * 只取计划类与中间过程事件（plan / step / reasoning / tool / assistant），
 * 忽略 user：批准不是新的用户输入，重复落一条用户气泡会与历史重复。
 * 续写型事件（reasoning / assistant）按 {@link approveWatermark} 只追加新增后缀。
 *
 * @param events 内存快照事件，按 seq 升序
 * @param planId 目标计划标识
 */
function mergeApproveEvents(events: TrialEvent[], planId?: string) {
  const turn = findPlanTurn(planId)
  if (!turn || !events.length) {
    return
  }
  for (const item of events) {
    if (item.eventType === 'plan') {
      // 计划卡已存在时按 planId 原位推进状态，不回退步骤列表
      const plan = parsePlan(item.contentText)
      if (plan) {
        upsertPlan(turn, plan)
      }
      continue
    }
    if (item.eventType === 'step') {
      const step = parseStep(item.contentText)
      if (step) {
        upsertStep(turn, step)
      }
      continue
    }
    if (item.eventType === 'reasoning') {
      appendApproveDelta(turn, item, 'reasoning', displayEventText(item))
      continue
    }
    if (item.eventType === 'tool') {
      // 工具是一条调用一条事件，不会续写；按下标只处理一次
      const key = `${turn.key}:${item.seq}:tool`
      if (approveWatermark.has(key)) {
        continue
      }
      approveWatermark.set(key, 0)
      const raw = displayEventText(item)
      const split = raw.indexOf('\n\n')
      if (split < 0) {
        appendTool(turn, raw)
      } else {
        appendTool(turn, raw.slice(0, split).trim(), raw.slice(split + 2).trim())
      }
      continue
    }
    if (item.eventType === 'assistant') {
      appendApproveDelta(turn, item, 'assistant', displayEventText(item))
      continue
    }
    if (item.eventType === 'file') {
      // 批准执行期间生成的文件也要出现在时间线上；按文件名覆盖，与实时推送同口径
      const file = parseFile(item.contentText, item.sessionId)
      if (file) {
        appendFile(turn, file)
      }
    }
  }
}

/**
 * 续写型事件只追加新增后缀。
 *
 * @param turn 目标轮
 * @param item 快照事件
 * @param kind 思考或终答
 * @param full 服务端给出的事件全文
 */
function appendApproveDelta(turn: ChatTurn, item: TrialEvent, kind: 'reasoning' | 'assistant', full: string) {
  const key = `${turn.key}:${item.seq}:${kind}`
  const applied = approveWatermark.get(key) ?? 0
  if (full.length <= applied) {
    return
  }
  approveWatermark.set(key, full.length)
  appendText(turn, kind, full.slice(applied))
}

/**
 * 事件展示正文：优先 content_text，旧数据退回 summary。
 * @param item 事件
 */
function displayEventText(item: TrialEvent) {
  return (item.contentText || item.summary || '').trim()
}

/**
 * 批准发出后立刻把本地时间线推成「执行中」：
 * 1. 计划卡状态改 EXECUTING，批准/取消按钮立即消失；
 * 2. 该轮改成 streaming，让顶部粘性状态条显示进行态并开始计时。
 *
 * 只动本地态，不改任何服务端数据；服务端事件回来后由 openHistory 整体覆盖对齐。
 *
 * @param planId 目标计划标识
 */
function beginApprovedRun(planId?: string) {
  // 新一轮的增量水位从零开始：上一轮的水位键不会命中，留着只会无谓增长
  approveWatermark.clear()
  const turn = findPlanTurn(planId)
  if (!turn) {
    return
  }
  advancePlanState(turn, planId, 'EXECUTING')
  turn.status = 'streaming'
  turn.phase = 'tool'
  turn.startTime = Date.now()
}

/**
 * 批准请求失败时收回本地进行态：状态条必须停，否则界面会一直转，与真实状态矛盾。
 * @param planId 目标计划标识
 */
function endApprovedRun(planId?: string) {
  const turn = findPlanTurn(planId)
  if (!turn) {
    return
  }
  turn.status = 'done'
  turn.phase = 'done'
}

/**
 * 只把计划卡状态改到目标值，不碰进行态。
 * 用于「批准接口回报失败」与「用户取消」两条路径。
 * @param planId 目标计划标识
 * @param state  目标状态
 */
function advancePlanStateFor(planId: string | undefined, state: string) {
  const turn = findPlanTurn(planId)
  if (turn) {
    advancePlanState(turn, planId, state)
  }
}

/**
 * 定位计划所属的那一轮助手卡。
 *
 * 优先按 planId 精确命中；planId 缺失时退到「最后一个带计划块的轮次」——
 * 不能退到 planPending，因为批准的一瞬间本地就已把待批准标记清掉了，
 * 再用它定位会找不到目标、后续状态推进全部落空。
 *
 * @param planId 计划标识，可空
 * @return 命中轮次；找不到时为 undefined
 */
function findPlanTurn(planId?: string) {
  for (let i = turns.value.length - 1; i >= 0; i -= 1) {
    const turn = turns.value[i]
    if (turn.role !== 'assistant') {
      continue
    }
    if (!planId) {
      if (turn.blocks.some((block) => block.kind === 'plan')) {
        return turn
      }
      continue
    }
    if (turn.planId === planId) {
      return turn
    }
  }
  return undefined
}

/**
 * 取消待执行计划：后端只落一条「计划已取消」，不执行任何步骤。
 *
 * @param planId 该轮计划标识
 */
async function rejectPlan(planId?: string) {
  if (!session.value || isTempSession(session.value) || approving.value) {
    return
  }
  try {
    await ElMessageBox.confirm('取消后不会执行任何步骤，确定取消这份计划？', '取消计划', {
      type: 'warning',
      confirmButtonText: '取消计划',
      cancelButtonText: '返回'
    })
  } catch {
    return
  }
  const id = session.value.id
  approving.value = true
  pageError.value = ''
  try {
    await rejectTrialPlan(id)
    advancePlanStateFor(planId, 'REJECTED')
    clearPendingPlanFlag(planId)
    // 同上：以服务端整段事件为准，不用局部响应拼时间线
    dropLive(id)
    finishLive(id)
    await openHistory(id, true)
    await refreshHistoryHead()
  } catch (error) {
    pageError.value = error instanceof Error ? error.message : '取消失败'
  } finally {
    approving.value = false
  }
}

/**
 * 清掉本地「待批准」标记。批准或取消后按钮必须立即消失，
 * 否则用户还能对一份已消费的计划再点一次（服务端会拒，但界面不该给这个机会）。
 *
 * @param planId 该轮计划标识；为空时清掉所有待批准轮次
 */
function clearPendingPlanFlag(planId?: string) {
  for (const turn of turns.value) {
    if (turn.planPending && (!planId || turn.planId === planId)) {
      turn.planPending = false
    }
  }
}

</script>

<style scoped>
/* 三种宿主（抽屉 / 独立页 / MA 运行页）都要撑满父容器，否则下方 split 的 flex:1 失效 */
.trial.drawer,
.trial.page,
.trial.ma {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.picker-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
}

.agent-select {
  width: 320px;
}

.split {
  display: flex;
  flex: 1;
  min-height: 0;
  gap: 12px;
}

/* 左栏容器布局：子组件根元素继承本组件的 scope，故宽度/分隔线留在这里；内部元素样式已迁至 TrialSessionList.vue */
.sessions {
  display: flex;
  flex: none;
  flex-direction: column;
  width: 240px;
  min-height: 0;
  padding-right: 10px;
  border-right: 1px solid var(--ah-border);
}

.chat-col {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

/* MA 运行页三栏：中栏主宽、右栏固定约 460px 且不可折叠 */
.ma-center {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

/* 右栏固定 460 时，左栏让出一点宽度，避免把中栏协作流挤得过窄 */
.split--ma .sessions {
  width: 200px;
}

.ma-chain-col {
  display: flex;
  flex: 0 0 460px;
  width: 460px;
  max-width: 460px;
  min-width: 0;
  min-height: 0;
  overflow: hidden;
  /* 整页统一白底：右栏只留一条分隔线，不再铺灰面板 */
  background: #fff;
  border-left: 1px solid var(--ah-border);
}

/* 窄屏仍保留右栏，只收窄一点；不做折叠，避免「点了才出现」的第二套交互 */
@media (max-width: 1200px) {
  .ma-chain-col {
    flex-basis: 400px;
    width: 400px;
    max-width: 400px;
  }
}

.block-alert {
  margin-bottom: 8px;
}

</style>