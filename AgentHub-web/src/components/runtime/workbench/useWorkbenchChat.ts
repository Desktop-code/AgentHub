/**
 * 工作台对话逻辑。所属域：runtime（前端）。
 *
 * <p>职责：把「左栏会话 + 右侧对话」所需的全部状态与动作收在一处，页面组件只负责排版。
 * 与调试面板（TrialPanel）分开的原因：工作台没有 Agent / 方案归属，也不允许前端指定路由目标，
 * 会话一律由后端默认接待方案创建，因此列表、创建、SSE 都走 `/api/runtime/workbench/**`。
 *
 * <p>关键约束：
 * <ul>
 *   <li><b>草稿不落库</b>：「+ 新会话」只在内存里清空右栏并把 id 记为 {@link TEMP_SESSION_ID}，
 *       首条消息发送时才调创建接口；未发言就刷新不会留下任何记录。</li>
 *   <li><b>列表隔离</b>：只读工作台接口，服务端已按 {@code entry_channel=WORKBENCH} 过滤；
 *       不请求、也不复用 `/api/runtime/trial/**` 的列表。</li>
 *   <li><b>就绪优先</b>：{@code ready=false} 时禁发（输入禁用），历史仍可查看。</li>
 *   <li><b>@ 换线</b>：候选只读本会话快照方案启用项；选定走 PUT sticky + 一次性 force；
 *       未 @ 仍自动匹配；草稿首条 create→PUT→发，不先建空会话。</li>
 *   <li>续订与快照复用 trialStream / trialMessages 的既有能力，不另写一套时间线解析。</li>
 *   <li><b>页签失活</b>：KeepAlive 不卸载本树。`pageActive=false` 时停续订并 abort 本轮 SSE，
 *       不当成发送失败，也不清消息。再次激活且本轮未结束才续订。</li>
 * </ul>
 */
import { computed, onBeforeUnmount, ref, watch, type Ref } from 'vue'
import { pendingAttachments } from '@/components/runtime/userMessageImages'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  approveWorkbenchPlan,
  cancelWorkbenchSession,
  clearWorkbenchSession,
  createWorkbenchSession,
  deleteWorkbenchSession,
  getPendingWorkbenchChildPlan,
  getPendingWorkbenchPlan,
  getWorkbenchConfig,
  getWorkbenchRoutes,
  getWorkbenchSession,
  listWorkbenchEvents,
  listWorkbenchLiveEvents,
  pageWorkbenchSessions,
  rejectWorkbenchPlan,
  renameWorkbenchSession,
  streamWorkbenchChoice,
  streamWorkbenchMessage,
  switchWorkbenchRoute,
  cancelWorkbenchRoute
} from '@/api/workbench'
import {
  newTrialIdempotencyKey,
  type TrialChildPlanPendingChunk,
  type TrialStreamHandlers
} from '@/api/runtime'
import {
  advancePlanState,
  appendChoice,
  appendError,
  appendFile,
  appendParticipantBegin,
  appendParticipantEnd,
  appendRoute,
  appendText,
  appendTool,
  appendToolStart,
  appendWorkflow,
  absorbWaitingWorkflowCards,
  choiceBlockByEventId,
  completeTool,
  appendPreprocess,
  appendVision,
  assistantTurn,
  formatRelativeTime,
  hasOpenTurn,
  isCurrentWaitingChoice,
  lastAssistantCardRunning,
  markLiveTail,
  markWaitingChoiceReplied,
  retractWaitingChoice,
  openTurnStale,
  parseFile,
  parsePlan,
  parseStep,
  resumeTurnOpen,
  retractAssistantText,
  stoppedClosure,
  turnProgressing,
  turnAwaitingBroughtContent,
  turnStillWaitingChoice,
  turnsFromEvents,
  upsertPlan,
  upsertStep,
  workflowStillWaitingForReply
} from '@/components/runtime/trialMessages'
import { alignTurnsAfterRun, mergeTurnsAfterRun } from '@/components/runtime/trialMerge'
import { attachBroughtContent, foldNextMessageContentTurns } from '@/components/runtime/nextMessageContentTurns'
import { routeWorkbenchAnswer } from '@/components/runtime/workbench/chat/workbenchAnswerText'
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
import { groupSessionsForWorkbench, parseSessionTime, sortSessionsByActivity } from '@/components/runtime/trial/sessionGroup'
import {
  canStopRun as canStopRunOf,
  rowShowsSpinner,
  runStoppable as runStoppableOf,
  sessionStillRunning,
  shouldResumeTurn
} from '@/components/runtime/sessionProgress'
import { friendlyWorkbenchError } from '@/utils/workbenchFriendlyError'
import { isStreamAbort, shouldResumeAfterReturn } from '@/components/runtime/workbench/workbenchLeave'
import type { SessionGroup } from '@/components/runtime/trial/sessionGroup'
import type { ChatTurn, TrialEvent, TrialPlanView, TrialSession } from '@/types/runtime'
import type { WorkbenchConfig, WorkbenchRouteOption, WorkbenchRouteOptions } from '@/types/workbench'

/** 仅前端的临时草稿 id：禁止拿去调删除/清空/事件接口。 */
const TEMP_SESSION_ID = -1
/** 工作台没有归属主键：trialResume 用它拼固定存储键 `workbench`。 */
const WORKBENCH_OWNER = 1
/** 左栏页大小：与服务端上限一致，超出靠触底追加。 */
const PAGE_SIZE = 50
/** 续订轮询间隔：后端整轮结束才落库，只能短轮询等收尾。 */
const RESUME_POLL_MS = 2000
/**
 * 已答复、卡上节点已全部停下时的轮询间隔：运行其实跑完了，只在等终态卡落库。
 * 放慢是为了不让页面在收尾窗口里每 2 秒空转一次请求。
 */
const RESUME_POLL_SLOW_MS = 10_000
/** 续订硬顶：对齐后端 limits.timeout-ms 硬顶（20 分钟）再留缓冲。 */
const RESUME_MAX_MS = 1_260_000
/**
 * 自动续订的静默上限。末尾事件超过这个时间还没更新，就认为不是本轮（历史僵尸 RUNNING），
 * 只渲染已落库内容、不自动轮询。
 *
 * <p>必须大于平台整轮墙钟硬顶（20 分钟）：单次工具或长思考可能长时间不落新事件，
 * 仍按旧 300 秒口径会把真在跑的长轮误判成僵尸。
 */
const RESUME_FRESH_MS = 21 * 60_000
/** 「刚建会话、USER 事件还没落库」的极短窗口，期内 events 为空也按进行中处理。 */
const PENDING_FIRST_EVENT_MS = 2 * 60_000
/** 续订期间事件一直为空时的等待上限，避免这一轮没起来还空转满整轮。 */
const RESUME_EMPTY_MS = 45_000
/** 首轮标题补拉的延迟点（毫秒）；命中即停，不做常驻轮询。 */
const TITLE_REFRESH_DELAYS = [3000, 8000] as const

/**
 * 工作台对话的完整状态与动作。
 *
 * @param pageActive 页签是否在前台。false 时停续订并中断 SSE；true 且本轮未结束再续上。
 *                   空闲已结束时调用方只会把值拨回 true，本函数不会清消息。
 */
export function useWorkbenchChat(pageActive: Ref<boolean>) {
  const config = ref<WorkbenchConfig>()
  const configLoading = ref(false)
  const session = ref<TrialSession>()
  const turns = ref<ChatTurn[]>([])
  const history = ref<TrialSession[]>([])
  /**
   * 左栏「把当前行滚进视野」的信号。
   *
   * <p>为什么不用 activeId 变化触发：清空一条旧会话时 activeId 不变，
   * 变的是它被重排到「今天」首条；父级只在确实需要跟随位置时自增这个令牌，
   * 子组件据此滚到选中行，不把普通切会话也变成一次强制滚动。
   */
  const historyRevealToken = ref(0)
  /**
   * 左栏滚回顶部的信号。新建对话、追问后当前条会排到最上面，
   * 列表若停在下面就看不到它；父级自增后由列表容器把 scrollTop 置 0。
   */
  const historyTopToken = ref(0)
  /**
   * 本地已知会话（id → 会话）。服务端列表取不到当前行时用它补行：
   * 本轮进行中时后端还没回写轮次/预览，列表接口看起来像空壳。
   */
  const knownSessions = ref<Map<number, TrialSession>>(new Map())
  const pageError = ref('')
  const sending = ref(false)
  /**
   * 本次在途轮是否已被用户停止。
   * true 时后续 SSE 帧不再追加过程/正文，避免「已中断」之后还在长出新内容。
   */
  const halted = ref(false)
  /** 停止请求进行中：防止连点发出多次 cancel，成功后由 halted 接管 */
  const stopping = ref(false)
  const historyLoading = ref(false)
  /**
   * 已落库会话的正文是否仍在取（点开历史 / 首屏恢复）。
   *
   * <p>与 historyLoading 分开：后者是左栏列表，这个是右栏正文。
   * 主列据此在加载期间不出空态标题，输入条也不提示「请先新建会话」。
   */
  const sessionLoading = ref(false)
  /** 已加载到的页码；首屏重置为 1，追加成功才前进。 */
  const historyCurrent = ref(1)
  /** 服务端全量条数（COUNT），用于判断还有没有下一页。 */
  const historyTotal = ref(0)
  /** 已从服务端取回的原始行数（含被前端筛掉的行）。 */
  const historyLoadedRows = ref(0)
  const historyLoadingMore = ref(false)
  /** 是否还有下一页。 */
  const historyHasMore = computed(() => historyLoadedRows.value < historyTotal.value)
  /** 前端临时「新对话」：未发首问前可输入；不占库。 */
  const draftReady = ref(false)
  /**
   * 草稿代次：每点一次「+ 新建对话」自增。
   *
   * <p>临时会话 id 恒为 -1，单靠 id 无法区分两次新建；输入草稿与事件回放都靠这个
   * 代次隔离，避免把上一份未发送内容带进新的草稿会话。
   */
  const draftToken = ref(0)
  /** 计划批准 / 取消请求进行中。避免连点消费同一份计划。 */
  const approving = ref(false)
  /** 编排根下当前待批的子专家计划；同一根同时只允许一个。 */
  const childPending = ref<TrialChildPlanPendingChunk | null>(null)
  /** 子计划批准 / 拒绝请求进行中。 */
  const childDeciding = ref(false)
  /** 当前会话「连接已断、只能等落库」：如实提示，不假装还在思考。 */
  const detached = ref(false)

  /** 列表请求令牌：首屏 / 重新加载时作废在途请求，避免串列表。 */
  let historyToken = 0
  /** 打开会话的令牌：连点两个会话时丢弃迟到响应。 */
  let openToken = 0
  /** 续订轮询定时器。 */
  let pollTimer: number | undefined
  /** 标题补拉定时器。 */
  let titleTimer: number | undefined
  /** 续订令牌：每次开/停都自增，迟到的异步结果直接丢弃。 */
  let pollToken = 0
  /** 当前正在续订的会话 id。 */
  let resumingId: number | undefined
  /** 上一拍已渲染的事件签名（条数 + 末尾 seq + 末尾正文长度）。 */
  let resumeSignature = ''
  /**
   * 本轮序号。每发一次（发送 / 续作）自增，用于识别「这一轮的收尾已被新一轮接管」：
   * 输入框在 done 就已放开（P0-C2），用户可能在上一轮的历史对齐还没跑完时又发一句，
   * 此时旧收尾绝不能再回写 turns、也不能把自己那轮的流式状态当成新一轮的清掉。
   */
  let runSeq = 0
  /** 当前在途 SSE。失活时 abort；没有在途流时为空。 */
  let streamAbort: AbortController | undefined

  /** 就绪：只有 ready=true 才允许新建与发送。 */
  const ready = computed(() => config.value?.ready === true)
  /** 未就绪原因；就绪时为空串。 */
  const reason = computed(() => (config.value?.reason || '').trim())
  /** 默认接待方案名，仅用于页头条展示。 */
  const schemeName = computed(() => (config.value?.schemeName || '').trim())

  /** 当前会话是否正在续订（只绑当前会话）。 */
  const resuming = computed(() => {
    const id = session.value && !isTempSession(session.value) ? session.value.id : undefined
    return id != null && resumingId === id && isTurnRunning(id)
  })

  /** 可发送：就绪，且当前是草稿或未取消的会话。 */
  const canSend = computed(
    () => ready.value && (draftReady.value || (!!session.value && session.value.status !== 'CANCELLED'))
  )

  /**
   * 本会话当前是否有工作流停在「等待用户回复」。
   *
   * <p>为什么从时间线推、不另调接口：等待状态已经落在最后一条助手轮的工作流卡上
   * （SSE `workflow` 帧 / 落库 WORKFLOW 事件同形），前端按它就能决定「下一句送到哪」——
   * 有等待时输入框那句回复会由后端送回同一条运行，停止按钮也要能停掉挂起的运行。
   *
   * <p>只认最后一条助手轮：更早轮次里已经续过的等待不应再影响输入区。
   *
   * @param turns 当前会话时间线
   * @return true 表示最后一条助手轮里有工作流卡停在等待回复
   */
  function detectWaitingReply(turns: ChatTurn[]): boolean {
    for (let i = turns.length - 1; i >= 0; i -= 1) {
      const turn = turns[i]
      if (turn?.role !== 'assistant') {
        continue
      }
      const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
      /*
       * 判等待不能只看卡片头：直播里节点先落 WAITING_REPLY、卡片收口稍后才到，
       * 这一拍卡片头仍是 RUNNING。只要任一节点在等待，就必须按「回复」发送，
       * 否则输入框会走普通一轮的入口判路由。
       */
      // 方案停等：只在「这一轮真的还在等」时成立；收口的失败轮不接回复
      if (turnStillWaitingChoice(turn)) {
        return true
      }
      // 收口（失败 / 中断）的轮不再接任何回复，工作流卡的等待标记同样是历史残留
      const closed = turn.status === 'error' || turn.phase === 'error'
      const found = blocks.some((block) => {
        if (block?.kind !== 'workflow') {
          return false
        }
        /*
         * 不能只看卡片头：刀 B 校准后的骨架会保留那一刻的 WAITING_REPLY（历史语义），
         * 节点却已全部走过询问、choice 也已清掉——这一拍是「已答复、正在续跑」。
         * 仍按等待处理的话，下一句会被当答复发出去，后端已无等待中的 run，
         * 可能又开一条新运行。统一用 {@link workflowStillWaitingForReply} 判定。
         */
        return workflowStillWaitingForReply(block.workflow)
      })
      // 只看最近一条助手轮：它没有等待就说明这一轮已收口
      return !closed && found
    }
    return false
  }

  /** 输入区是否处于「有挂起运行等你回复」：发送即回复，停止可中断这条运行 */
  const waitingReply = computed(() => detectWaitingReply(turns.value))

  /**
   * 最后一张执行卡是否看起来还在跑（工作流 / MA / 单 Agent 同一套闸，本页是否接管都能看）。
   *
   * <p>为什么要单独一路信号：刷新那一刻本页对上一轮的接管必然归零
   * （{@code sending} / {@code resuming} 都是假），若续订没命中，右上角会写「已完成」、
   * 输入区只剩发送，而卡片本身仍在按自己的状态转圈。这一位直接读时间线，
   * 让按钮与卡片用同一份事实。
   *
   * <p>取值在 {@code trialMessages.lastAssistantCardRunning}：带工作流卡走
   * {@code workflowCardRunning}，MA / 单 Agent 走与卡片动画同源的 {@code turn.status==='streaming'}。
   *
   * <p>反向闸：本轮已收口（{@code status==='error'}，含用户停止补的「已中断」）、
   * 卡片头已是终态、或在等用户回复时它为假；续订另有 {@code RESUME_MAX_MS} 硬顶，
   * 本信号不参与那条计时。
   */
  const cardRunning = computed(() => lastAssistantCardRunning(turns.value))

  /**
   * 这一轮是否还有可中断的执行中对象：本页在途流、真正的等待回复、刷新后的续订中，
   * 或「刷新丢了接管但卡片仍在跑」。
   *
   * <p>为什么不复用 {@link waitingReply}：那一条同时承担「下一句算答复」的语义，
   * 刀 C 之后它只认「确实还在等用户答」；而停止按钮要覆盖「已答复但仍在跑」的续订，
   * 以及续订没命中的那一拍。
   *
   * <p>判定收在 {@code sessionProgress.runStoppable}：MA 运行页与这里共用同一条，
   * 不再各写一套「什么时候该显示停止」。
   */
  const runStoppable = computed(() =>
    runStoppableOf({
      sending: sending.value,
      waitingReply: waitingReply.value,
      resuming: resuming.value,
      cardRunning: cardRunning.value
    })
  )

  /**
   * 工作台运行中是否可停止。
   *
   * <p>必须已经有真实会话 id（草稿还没创建会话时后端没有可中断的对象）；
   * 已经成功停止后置灰，避免对同一轮重复发停止请求。
   *
   * <p>判据用 {@link runStoppable}：刷新落在工作流续跑中途时，卡片不再算「等待回复」
   * （已答复），但这一轮确实还在跑，停止按钮必须仍然可用。
   */
  const canStopRun = computed(() =>
    canStopRunOf(
      {
        sending: sending.value,
        waitingReply: waitingReply.value,
        resuming: resuming.value,
        cardRunning: cardRunning.value
      },
      halted.value,
      stopping.value,
      !!session.value && !isTempSession(session.value)
    )
  )

  /**
   * 方案停等的那条助手轮：最后一条助手轮里有 waiting 的选项块时返回它。
   *
   * <p>工作流等待没有这种选项块（它走卡片头 / 节点 WAITING_REPLY），因此不会被误认。
   * 有值时，回复要在这一轮的同一张子专家卡上继续，不再另起助手轮。
   *
   * @param turns 当前会话时间线
   * @return 等待中的助手轮；没有时 undefined
   */
  function waitingChoiceTurn(turns: ChatTurn[]): ChatTurn | undefined {
    for (let i = turns.length - 1; i >= 0; i -= 1) {
      const turn = turns[i]
      if (turn?.role !== 'assistant') {
        continue
      }
      /*
       * 只看「这一轮真的还在等」：失败 / 中断收口的轮上可能残留 waiting 的旧选项，
       * 若仍按等待处理，下一句提问会被当答复发出去——不插用户气泡、正文落进旧卡，
       * 表现就是「发出后中栏没有用户气泡，只有右上角标题」。判定收在
       * {@link turnStillWaitingChoice} 里，与「下一句是答复还是新问题」同一口径。
       */
      return turnStillWaitingChoice(turn) ? turn : undefined
    }
    return undefined
  }

  /**
   * 最后一条助手轮是否还挂着「可以点的单 Agent 选项」。
   *
   * <p>与 {@link waitingChoiceTurn} 的分工：那一条只认方案停等（{@code waiting=true}），
   * 本方法只服务「其它 / 自填」的提交去处——单 Agent 的选项块不标 waiting，
   * 但用户点「其它」后写下的话同样必须回到这位专家，而不是重新判路由。
   *
   * <p>已答复的块（{@code reply} 非空）不再可点，不算；工作流 / 方案等待由
   * {@code waitingReply} 抢先判定，本方法不必区分。
   *
   * @param turns 当前会话时间线
   * @return true 表示最后一条助手轮有可点的选项块
   */
  function lastAssistantChoiceOpen(turns: ChatTurn[]): boolean {
    for (let i = turns.length - 1; i >= 0; i -= 1) {
      const turn = turns[i]
      if (turn?.role !== 'assistant') {
        continue
      }
      const blocks = Array.isArray(turn.blocks) ? turn.blocks : []
      return blocks.some((block) => {
        if (block?.kind !== 'choice' || !block.choice) {
          return false
        }
        if (block.choice.reply) {
          return false
        }
        return Array.isArray(block.choice.options) && block.choice.options.length > 0
      })
    }
    return false
  }

  /**
   * 把最后一条助手轮里等待卡上的可点选项摘掉。
   *
   * <p>为什么在发送 / 点选的当下就摘：续跑要等后端推来第一帧工作流快照才会把旧卡收走，
   * 这中间可能隔几百毫秒；旧选项若还留着，用户会以为「刚才那下没点中」而重复点。
   * 只摘选项、不动卡片与问句——问句属于已经流出的内容，不能清空重来。
   */
  function clearWaitingChoice() {
    for (let i = turns.value.length - 1; i >= 0; i -= 1) {
      const turn = turns.value[i]
      if (turn?.role !== 'assistant') {
        continue
      }
      let cleared = false
      for (const block of Array.isArray(turn.blocks) ? turn.blocks : []) {
        // 方案停等的询问：摘掉 chips、保留问句，等后端回复事件把选择写回卡内
        if (block?.kind === 'choice' && block.choice?.waiting === true) {
          block.choice = {
            question: block.choice.question || '',
            options: [],
            waiting: false
          }
          cleared = true
          continue
        }
        const view = block?.kind === 'workflow' ? block.workflow : undefined
        if (!view || !view.choice) {
          continue
        }
        // 与 detectWaitingReply 同口径：卡片头或任一节点仍等待，才说明这组选项还有效
        const waiting = (view.status || '').toUpperCase() === 'WAITING_REPLY'
          || (Array.isArray(view.nodes) ? view.nodes : [])
            .some((node) => (node?.status || '').toUpperCase() === 'WAITING_REPLY')
        if (waiting) {
          view.choice = undefined
          cleared = true
        }
      }
      if (cleared) {
        /*
         * 摘选项也是一次「块被就地改写」：已结算轮的签名被缓存过，不换代次就仍命中旧签名，
         * chips 会一直留在页面上。代次加一，签名必变，投影立即重算。
         */
        turn.revision = (turn.revision ?? 0) + 1
        break
      }
      // 只看最后一条助手轮：更早轮次里已经续过的等待不该再影响输入区
      return
    }
  }

  /** 不能发送时的说明。未就绪优先于「会话已取消」。 */
  const blockedHint = computed(() => {
    if (!ready.value) {
      return reason.value || '默认接待尚未就绪，暂时不能开始对话'
    }
    if (session.value && session.value.status === 'CANCELLED') {
      return '会话已取消，请新建会话'
    }
    return ''
  })

  /**
   * 右栏正文是否仍在加载。
   *
   * <p>三种来源：就绪配置还没回来（还判断不出该落到哪条会话）、首屏还在拉历史列表、
   * 已落库会话正在取事件。主列据此先不出空态、输入条先不提示「请先新建会话」；
   * 等状态落定后再决定显示什么。
   * 草稿（draftReady）与已经拿到快照 / 在途流的会话都不算加载：正文马上就有。
   */
  const threadLoading = computed(
    () =>
      sessionLoading.value ||
      ((configLoading.value || historyLoading.value) && !session.value && !draftReady.value)
  )

  /**
   * 主列页标题（`<h1>` 文本）。
   *
   * <p>口径：已落库会话直接用现成会话名（与左栏行同一个 {@link sessionTitle}，
   * 首轮标题未生成时也同为「新对话」，两边永远一致）；还没有会话、或正在新建草稿时
   * 用朴素页标题「对话」——不编展示名，也不另写口号。
   *
   * <p>改名接口回写 `session` 后本 computed 随之失效，主列标题与左栏行同一帧更新。
   */
  const title = computed(() => {
    const current = session.value
    if (!current || isTempSession(current)) {
      return '对话'
    }
    return sessionTitle(current)
  })

  /** 左栏分组：临时草稿钉最前，仍在执行的本地会话补行，其余按日期分组。 */
  const historyGroups = computed<SessionGroup[]>(() => {
    const current = session.value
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
      if (isTempSession(current) || !have.has(current.id)) {
        extra.push(current)
        have.add(current.id)
      }
    }
    // 本地登记过、仍在执行但服务端列表还没回写的会话：切走再切回也不能丢行
    for (const [id, row] of knownSessions.value) {
      if (!have.has(id) && isTurnRunning(id)) {
        extra.push(row)
        have.add(id)
      }
    }
    const combined = extra.length ? [...extra, ...rows] : rows
    // 草稿钉最前；其余一律按更新时间倒序，分组和组内顺序都跟这条规则走
    const temps = combined.filter((row) => isTempSession(row))
    const rest = sortSessionsByActivity(combined.filter((row) => !isTempSession(row)))
    return groupSessionsForWorkbench([...temps, ...rest])
  })

  /**
   * 是否有可查看的执行明细：已落库会话且用户有 Trace 权限。
   * 权限判定由 useRouterLane 在页面侧再兜一层（无权限时整卡不渲染）。
   */
  const traceSessionId = computed(() => {
    const current = session.value
    return current && !isTempSession(current) && current.id > 0 ? current.id : null
  })

  /** 当前会话的可选线路；空表示尚未取到（或不是可换线的方案） */
  const routes = ref<WorkbenchRouteOptions>()
  /** 换线请求进行中：期间禁用选取，避免连点写两次强制标记 */
  const routeSwitching = ref(false)
  /**
   * 输入框 @ 选定的下一轮强制线路（展示片）。
   * 已落库会话：选定即 PUT 换线；草稿：仅本地记住，首条发出时 create→PUT→发消息，不先建空会话。
   */
  const pendingForceRoute = ref<WorkbenchRouteOption | null>(null)
  /** 线路请求令牌：切会话时作废在途响应 */
  let routesToken = 0
  /** 本次请求对应的会话 id；迟到的响应不能改到别的会话上 */
  let routesSessionId: number | undefined

  /** 可换线的候选（服务端已过滤停用 / 删除）；已落库会话用 */
  const routeCandidates = computed(() => routes.value?.candidates ?? [])

  /**
   * @ 面板候选：已落库会话用 routes；草稿用默认接待配置里的启用项（同范围，不扩全平台）。
   *
   * <p>为什么不能在「切到已落库会话」的瞬间直接读 routes：`loadRoutes` 是异步的，
   * 刚建会话 / 刚点开历史的那一刻 `routes.value` 可能还是 undefined。若这时返回空数组，
   * 消息流拿到的候选池会从「有」突变成「空」，本轮已画出的块会被重新分类、
   * 表现就是「发送瞬间先闪一下、再闪一下重新出现」。因此 routes 还没到时回落配置候选，
   * 保证候选池在这段时间里不抖。
   */
  const atRouteCandidates = computed<WorkbenchRouteOption[]>(() => {
    const fromRoutes = routeCandidates.value
    if (fromRoutes.length) {
      return fromRoutes
    }
    return (config.value?.candidates ?? [])
      .filter((item) => !!(item.routeKey && item.routeKey.trim()))
      .map((item) => ({
        routeKey: String(item.routeKey).trim(),
        targetType: item.targetType,
        agentId: item.agentId,
        maDefId: item.maDefId,
        workflowDefId: item.workflowDefId,
        agentName: item.agentName,
        intentDesc: item.intentDesc,
        sortNo: item.sortNo
      }))
  })

  /**
   * 当前线路是否已失效：有沿用键，但候选里已找不到它。
   *
   * <p>服务端换线列表只含启用候选，所以命中不到就等于「已停用 / 已删除」。
   */
  const routeInvalid = computed(() => {
    const key = (routes.value?.currentRouteKey || '').trim()
    return !!key && !routeCandidates.value.some((item) => item.routeKey === key)
  })

  /** 思考折叠行 / 状态条用的线路展示名：只出展示名，不暴露 route_key */
  const routeName = computed(() => {
    if (pendingForceRoute.value?.agentName?.trim()) {
      return pendingForceRoute.value.agentName.trim()
    }
    if (routeInvalid.value) {
      return '线路已失效'
    }
    const name = (routes.value?.currentRouteName || '').trim()
    if (name) {
      return name
    }
    return routes.value?.currentRouteKey ? '当前线路' : ''
  })

  /** 当前沿用的 route_key；只用于 @ 列表标记选中项，不渲染成文本 */
  const currentRouteKey = computed(() => (routes.value?.currentRouteKey || '').trim())

  // 底部输入区不再展示「自动匹配专家」徽标：每轮真实路由改由 ChatPanel 顶部的常驻路由行露出。

  /** 是否允许打开 @ 面板：就绪、不在发送中、有候选 */
  const canPickRoute = computed(
    () =>
      ready.value &&
      !routeSwitching.value &&
      !sending.value &&
      !resuming.value &&
      atRouteCandidates.value.length > 0
  )

  /** @deprecated 顶栏已收掉；保留给旧调用方时恒为 false */
  const showRouteChip = computed(() => false)

  /** 已落库会话上的即时换线（@ 选定后立刻 PUT） */
  const canSwitchRoute = computed(
    () =>
      ready.value &&
      !routeSwitching.value &&
      !sending.value &&
      !resuming.value &&
      routeCandidates.value.length > 0 &&
      !!session.value &&
      !isTempSession(session.value)
  )

  /**
   * 读当前会话的可选线路。
   *
   * @param id 会话主键；不传则取当前会话（草稿直接清空）
   */
  async function loadRoutes(id?: number) {
    const target = id ?? (session.value && !isTempSession(session.value) ? session.value.id : undefined)
    if (target == null) {
      routesSessionId = undefined
      routes.value = undefined
      return
    }
    const token = ++routesToken
    routesSessionId = target
    try {
      const { data } = await getWorkbenchRoutes(target)
      // 令牌 + 会话双校验：连点两个会话时迟到的响应不能盖掉当前会话的线路
      if (token !== routesToken || routesSessionId !== target) {
        return
      }
      routes.value = data.data
    } catch {
      // 线路是辅助信息：取不到只隐藏 chip，不影响主对话
      if (token === routesToken && routesSessionId === target) {
        routes.value = undefined
      }
    }
  }

  /**
   * 对已落库会话执行换线 PUT（与顶栏下拉同语义）。
   *
   * @param sessionId 会话主键
   * @param routeKey  目标 route_key
   * @param target    候选展示信息（用于本地立刻更新）
   * @return 是否成功
   */
  async function applyRouteSwitch(
    sessionId: number,
    routeKey: string,
    target: WorkbenchRouteOption
  ): Promise<boolean> {
    routeSwitching.value = true
    try {
      const { data } = await switchWorkbenchRoute(sessionId, routeKey)
      if (data.data) {
        session.value = mergeSessionMeta(data.data, session.value)
        rememberKnown(session.value)
      }
      routes.value = {
        currentRouteKey: routeKey,
        currentRouteName: target.agentName || '',
        candidates: routes.value?.candidates?.length ? routes.value.candidates : atRouteCandidates.value
      }
      return true
    } catch (error) {
      // 400：目标已停用等 —— 不改 sticky，重读对齐
      const text = messageOf(error, '换线失败')
      ElMessage.error(text)
      void loadRoutes(sessionId)
      return false
    } finally {
      routeSwitching.value = false
    }
  }

  /**
   * 手动换线（只作用于工作台）。已落库会话立即 PUT；成功后写 sticky + 一次性 force。
   *
   * @param routeKey 目标候选的 route_key
   */
  async function switchRoute(routeKey: string) {
    const current = session.value
    if (!current || isTempSession(current) || routeSwitching.value) {
      return
    }
    const target =
      routeCandidates.value.find((item) => item.routeKey === routeKey) ||
      atRouteCandidates.value.find((item) => item.routeKey === routeKey)
    if (!target) {
      ElMessage.warning('该线路已不在可选范围内，请刷新后重试')
      return
    }
    await applyRouteSwitch(current.id, routeKey, target)
  }

  /**
   * 输入框 @ 选定线路。
   * <ul>
   *   <li>已落库：立刻 PUT 换线，提及片保留到发送后清除；</li>
   *   <li>草稿：只记 pending，首条发出时再 create→PUT→发消息，不建空会话。</li>
   * </ul>
   * 成功不弹 Toast（提及片 / 只读状态已反馈）；失败仍提示。
   *
   * @param routeKey 目标 route_key
   */
  async function pickRoute(routeKey: string) {
    const target = atRouteCandidates.value.find((item) => item.routeKey === routeKey)
    if (!target) {
      ElMessage.warning('该线路已不在可选范围内，请刷新后重试')
      return
    }
    // 草稿：只记片；已落库：先记片再 PUT，失败则撤回片（不改 sticky）
    pendingForceRoute.value = target
    if (session.value && !isTempSession(session.value)) {
      const current = session.value
      const ok = await applyRouteSwitch(current.id, routeKey, target)
      if (!ok) {
        pendingForceRoute.value = null
      }
    }
  }

  /**
   * 清除 @ 提及片（发送成功后 / 用户手动关掉）。
   *
   * <p>手动取消时还要撤销服务端那把「下一轮强制走这条线」的一次性标记：
   * 选定 @ 的瞬间已经 PUT 过并登记了标记，只清前端的话下一句新问题仍会被钉给那位专家。
   * 这里**不动**沿用线路（sticky），也不改任何消息与事件——取消只是让下一句回到入口判定。
   *
   * <p>撤销失败只静默忽略、不回滚片：本地已经取消，服务端标记会在下一轮被消费掉（最多影响一句），
   * 不该因为一次撤销失败把取消这件事本身做成「没生效」。
   */
  async function clearPendingRoute() {
    const hadPick = !!pendingForceRoute.value
    pendingForceRoute.value = null
    const current = session.value
    if (!hadPick || !current || isTempSession(current)) {
      return
    }
    try {
      await cancelWorkbenchRoute(current.id)
    } catch {
      // 撤销失败不打断用户：标记至多作用一轮，且下一句仍按入口判定展示
    }
  }

  /** 读就绪状态；失败时保持未就绪（宁可不给发，也不假装可用）。 */
  async function loadConfig() {
    configLoading.value = true
    try {
      const { data } = await getWorkbenchConfig()
      config.value = data.data
    } catch (error) {
      // 403 与「配置读不到」要分开说：前者是账号权限问题，重试也不会变好
      const status = (error as { response?: { status?: number } })?.response?.status
      config.value = {
        ready: false,
        reason:
          status === 403
            ? '当前账号没有对话权限，请联系管理员开通'
            : '无法读取默认接待配置，请稍后重试'
      }
    } finally {
      configLoading.value = false
    }
  }

  /**
   * 首屏：先取就绪状态，再拉历史并恢复到上次会话（没有历史则直接给草稿）。
   * 未就绪时不建草稿：输入禁用，但历史照常列出可点开查看。
   */
  async function init() {
    await loadConfig()
    await loadHistory(true)
  }

  /**
   * 首屏 / 重新加载第 1 页。
   *
   * @param selectLatest 首次挂载时恢复上次会话或最近一条；无历史则直接出草稿
   */
  async function loadHistory(selectLatest = false) {
    const token = ++historyToken
    historyLoading.value = true
    historyLoadingMore.value = false
    try {
      const { data } = await pageWorkbenchSessions({ current: 1, size: PAGE_SIZE })
      if (token !== historyToken) {
        return
      }
      const page = data.data
      const records = page?.records || []
      history.value = sortSessionsByActivity(records)
      historyCurrent.value = 1
      historyTotal.value = page?.total ?? records.length
      historyLoadedRows.value = records.length
      for (const item of records) {
        rememberKnown(item)
      }
      // 服务端结果同步当前行的元数据，但不冲掉本轮已按事件补齐的值
      const currentId = session.value?.id
      if (currentId != null) {
        const fresh = records.find((item) => item.id === currentId)
        if (fresh) {
          session.value = mergeSessionMeta(fresh, session.value)
        }
      }
      if (selectLatest && !session.value && !draftReady.value) {
        const resumedId = recallTrialSession(WORKBENCH_OWNER, 'workbench')
        const remembered = resumedId != null ? records.find((item) => item.id === resumedId) : undefined
        if (resumedId != null && !remembered) {
          forgetTrialSession(resumedId)
        }
        // 上次会话仍在列表就回去；否则落到最近一条；都没有就直接出草稿，无需先选 Agent
        if (remembered) {
          await openHistory(remembered.id)
        } else if (records.length) {
          await openHistory(records[0].id)
        } else {
          startDraft()
        }
      }
    } catch {
      if (token === historyToken) {
        history.value = []
        historyTotal.value = 0
        historyLoadedRows.value = 0
        historyCurrent.value = 1
        // 列表失败不影响「打开就能说」：就绪时直接给草稿，发送失败另有提示
        if (ready.value && !session.value && !draftReady.value) {
          startDraft()
        }
      }
    } finally {
      if (token === historyToken) {
        historyLoading.value = false
      }
    }
  }

  /** 追加下一页：只追加、不替换，不重置选中会话。 */
  async function loadMoreHistory() {
    if (historyLoading.value || historyLoadingMore.value || !historyHasMore.value) {
      return
    }
    const token = historyToken
    const next = historyCurrent.value + 1
    historyLoadingMore.value = true
    try {
      const { data } = await pageWorkbenchSessions({ current: next, size: PAGE_SIZE })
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
        appended.push(item)
        rememberKnown(item)
      }
      if (appended.length) {
        history.value = sortSessionsByActivity([...history.value, ...appended])
      }
    } catch {
      // 追加失败保留已加载内容，用户可再次触底重试
    } finally {
      if (token === historyToken) {
        historyLoadingMore.value = false
      }
    }
  }

  /**
   * 只刷新第 1 页并按 id 合并，不重置已加载的后续页。
   * 用途：首轮标题落库晚于 SSE 结束，按列表补拉一次兜底。
   */
  async function refreshHistoryHead() {
    const token = historyToken
    try {
      const { data } = await pageWorkbenchSessions({ current: 1, size: PAGE_SIZE })
      if (token !== historyToken) {
        return
      }
      const page = data.data
      const records = page?.records || []
      historyTotal.value = page?.total ?? historyTotal.value
      const fresh = new Map(records.map((item) => [item.id, item]))
      const merged = history.value.map((row) => {
        const hit = fresh.get(row.id)
        return hit ? mergeSessionMeta(hit, row) : row
      })
      const have = new Set(merged.map((row) => row.id))
      const extra = records.filter((item) => !have.has(item.id) && !isTempSession(item))
      if (extra.length) {
        // 第 1 页新出现的行补进来后仍按更新时间排，避免合并后停在旧位置
        history.value = sortSessionsByActivity([...extra, ...merged])
        for (const item of extra) {
          rememberKnown(item)
        }
      } else {
        history.value = sortSessionsByActivity(merged)
      }
    } catch {
      // 标题补拉是锦上添花，失败静默
    }
  }

  /** 新会话：只清右栏 + 左栏顶插临时条；不调创建接口、不落库。 */
  async function newSession() {
    if (!ready.value || sending.value || resuming.value) {
      return
    }
    pageError.value = ''
    await discardUnaskedCurrent()
    startDraft()
    // 草稿钉在列表最上面；列表若已拉到下面，滚回顶部才能看见新建的那条
    historyTopToken.value += 1
  }

  /** 把 right panel 切成一张仅前端的草稿。 */
  function startDraft() {
    if (!ready.value) {
      return
    }
    stopResume()
    // 草稿没有要取的正文：立刻离开加载态，空态就是它的正常样子
    sessionLoading.value = false
    // 每次新建都是一份新草稿：代次自增，输入槽与事件回放都不会串到上一份
    draftToken.value += 1
    session.value = sessionStub(TEMP_SESSION_ID, Date.now())
    turns.value = []
    childPending.value = null
    draftReady.value = true
    pendingForceRoute.value = null
    // 草稿没有主键：清掉上一条会话的候选，避免 @ 列表张冠李戴；草稿候选改走 config
    routesToken += 1
    routesSessionId = undefined
    routes.value = undefined
  }

  /**
   * 点左栏会话：载入事件时间线，之后发送仍打这个会话。
   *
   * <p>三种来源按优先级：本页仍在消费的流 → 刷新前快照 → 已落库事件。
   *
   * @param id        会话主键；{@link TEMP_SESSION_ID} 表示草稿
   * @param mergeKeys 收尾对齐时是否沿用本地轮次 key / 块 id（本轮流式刚结束时传 true，
   *                  避免终答落地后整行卸载重建；点历史会话时传 false）
   */
  async function openHistory(id: number, mergeKeys = false) {
    pageError.value = ''
    pendingForceRoute.value = null
    if (id === TEMP_SESSION_ID) {
      // 草稿没有要取的正文：立刻离开加载态，空态就是它的正常样子
      sessionLoading.value = false
      if (!isTempSession(session.value)) {
        startDraft()
      }
      return
    }
    stopResume()
    draftReady.value = false
    const token = ++openToken
    /*
     * 进来时的轮次序号。收尾对齐是异步的（读事件 + 补元数据），
     * 期间输入框可能已经放开、用户又发了下一句；那一句的轮次不在这次回放里，
     * 一旦继续回写就会把新气泡冲掉。序号变了就放弃这次对齐，交给新一轮自己收尾。
     */
    const runAtEntry = runSeq
    const live = liveOf(id)
    const found =
      history.value.find((item) => item.id === id) ??
      knownSessions.value.get(id) ??
      (live ? sessionStub(id, live.startTime) : undefined)
    if (found) {
      session.value = mergeSessionMeta(found, session.value)
    } else if (session.value?.id !== id) {
      // 列表里还没这条（本轮刚发、尚未回写预览）：先留空，下面按事件补元数据
      session.value = undefined
    }
    rememberKnown(session.value)
    rememberTrialSession(WORKBENCH_OWNER, id, 'workbench')
    // 刷新后 SSE 已断：子计划待批只能靠专用接口恢复
    childPending.value = null
    void refreshChildPending(id)
    // 线路 chip 与事件并行取：这条只决定页头展示，不阻塞正文加载
    void loadRoutes(id)

    // 1) 本页还在消费这一轮：直接接上，禁止再用 events 拍平
    if (live && !live.finished) {
      // 正文已在内存里，不亮加载态，也不该先闪空态
      sessionLoading.value = false
      turns.value = live.turns
      syncSessionFromTurns(id, live.turns)
      return
    }

    // 2) 刷新前留下的快照：先铺开，避免空白
    const snapshot = loadSnapshot(id)
    if (snapshot) {
      turns.value = snapshot
    }
    // 没快照就要等事件接口：这期间主列 / 输入条都先按「加载中」处理
    sessionLoading.value = !snapshot

    try {
      const fetched = await fetchResumeEvents(id)
      if (token !== openToken) {
        return
      }
      const events = fetched.events
      if (!found && (!session.value || session.value.id !== id)) {
        await attachSessionMeta(id)
        if (token !== openToken) {
          return
        }
      }
      // 期间用户已发下一句：这次回放不含那一轮，任何回写都会冲掉新气泡，直接放弃
      if (runAtEntry !== runSeq) {
        return
      }
      syncSessionFromEvents(events)
      // 有内存增量 = 本轮确实在跑且能看到过程：直接进续订。
      // 会话已被收成终态、或本轮已留下「已中断」闭环时不再续：
      // 停止后刷新不能把最后一张 RUNNING 快照当成还在跑，必须落到中断终态。
      if (fetched.live && events.length && sessionStillRunning(progressStatus(id)) && !stoppedClosure(events)) {
        beginResume(id, events, false, true)
        return
      }
      if (shouldResume(id, events, fetched.live)) {
        beginResume(id, events, !!snapshot, fetched.live)
        return
      }
      /*
       * 收尾对齐：本轮刚跑完时沿用本地轮次 key 与块 id（P0-C1）。
       * 整表替换会让每行的 v-for key 从 `wb-a-*` 变成 `e-*`，Vue 只能卸载整行重建，
       * 表现就是终答落地后「整块闪一下」。点历史会话时不合并（那是另一份时间线）。
       *
       * 回放里的用户提问比本地少（本地多一句在落库前失败、库里没有 USER 事件的提问）
       * 同样在这里对齐，不再整份跳过：回放才是真源，刷新画不出来的本地气泡不保留，
       * 块、先后、正文、归属都取回放；第一轮规划条与补人后的新规划同理。
       * 这种局面下角色序列对不上，{@link alignTurnsAfterRun} 内部的合并会整表取回放。
       */
      const fresh = foldNextMessageContentTurns(turnsFromEvents(events))
      turns.value = alignTurnsAfterRun(turns.value, fresh, mergeKeys)
      clearSnapshot(id)
      dropLive(id)
      await restorePendingPlan(id, token)
    } catch {
      if (token === openToken) {
        pageError.value = '会话事件加载失败'
      }
    } finally {
      // 只有仍是最后一次打开时才收加载态：连点两条会话时，旧请求不能替新请求收尾
      if (token === openToken) {
        sessionLoading.value = false
      }
    }
  }

  /**
   * 把当前在途轮标成「已中断」，保留已收到的过程与正文。
   *
   * <p>只处理仍在流式的助手轮：已经 done / error 的轮不再补标记；
   * 错误块走 {@link appendError}，同一句不会重复插。
   */
  function markHaltedTurn() {
    for (let i = turns.value.length - 1; i >= 0; i -= 1) {
      const turn = turns.value[i]
      if (turn.role !== 'assistant') {
        continue
      }
      if (turn.status !== 'streaming') {
        return
      }
      turn.status = 'error'
      turn.phase = 'error'
      appendError(turn, '已中断')
      // 触发整列重算：状态条 / 停止按钮 / 重试入口都看这一轮
      turns.value = [...turns.value]
      return
    }
  }

  /**
   * 停止正在运行的这一轮：调用与服务端一致的取消接口，由后端中断模型/工具。
   *
   * <p>为什么不在前端 abort SSE 冒充停止：abort 只断开接收，后端还在跑；
   * 再把页签当成失活续订，反而会把这一轮重新接回来。这里只发 cancel。
   *
   * <p>成功：保留已收到的过程与正文，本轮末尾标「已中断」；
   * 失败：不动时间线、不假装停掉，说明原因后仍可再次点停止。
   */
  async function stopRun() {
    const current = session.value
    /*
     * 等待回复时没有在途流（sending=false），刷新后的续订中也没有：
     * 三者任一都说明还有可中断的对象，不能只用 sending 当门槛。
     */
    if (!runStoppable.value || stopping.value || !current || isTempSession(current)) {
      return
    }
    const id = current.id
    stopping.value = true
    try {
      await cancelWorkbenchSession(id)
      // 等待回复的停止：这一轮不在流式中，按现网「中断」收口即可，不补 markHaltedTurn
      if (!sending.value) {
        // 重读一次事件，把库里补写的「已中断」卡片与闭环取回页面
        await openHistory(id, true)
        return
      }
      halted.value = true
      pageError.value = ''
      markHaltedTurn()
      // 把已收口的中断态写进刷新前快照：下次首屏先按「已停」画，不等事件接口回来再改口。
      // 停止是低频操作，强制同步写一次，避免用户立刻刷新时还读到旧的 streaming 快照
      saveSnapshot(id, true)
    } catch (error) {
      // 失败时不假装已经停掉：按钮仍可点，说明失败原因
      const raw = error instanceof Error && error.message ? error.message.trim() : ''
      pageError.value = raw ? `停止失败：${raw}` : '停止失败，请稍后重试'
    } finally {
      stopping.value = false
    }
  }

  /**
   * 发送一轮。草稿状态先创建会话（不传 agentId / maId），再走工作台 SSE。
   *
   * <p>用户是点「其它 / 自填」进来的（{@code customAnswer=true}）且最后一条助手轮
   * 还挂着单 Agent 选项时，这一句是对选项的答复：改走 {@code /choice} 的 {@code text} 通道，
   * 回到同一位专家，而不是让入口重新判路由。
   *
   * @param content 用户输入
   * @param images  图片 data URI 数组，可空
   * @param files   非图片文件，可空。与管理端对话共用输入框时一并带上，不另改工作台其它逻辑
   * @param order   图和文件的添加顺序，可空
   * @param customAnswer true 表示这句是从「其它 / 自填」输入条发出来的答复；
   *                其余入口不传，行为与改前一致
   */
  async function send(
    content: string,
    images?: string[],
    files?: { name: string; size: number; dataUrl: string }[],
    order?: Array<'image' | 'file'>,
    customAnswer?: boolean
  ) {
    if (sending.value || !canSend.value) {
      return
    }
    /*
     * 本会话有等待中的运行时，这一句是「回复」而不是新问题：
     * 后端会把它写进同一条运行（方案：当前子专家；工作流：input.reply）。
     * 方案停等还要回到**同一张子专家卡**，所以先定位那条助手轮。
     * 带附件时后端按普通新问题处理（附件不能被静默丢掉），这里也不当成回复，
     * 且不改动等待中的那张卡——这条运行仍然在等。
     */
    const hasAttachments = !!((images?.length) || (files?.length))
    const waitingTurn = waitingChoiceTurn(turns.value)
    const maContinuing = !!waitingTurn && !hasAttachments
    const workflowContinuing = !waitingTurn && waitingReply.value
    const continuingWaiting = maContinuing || workflowContinuing
    /*
     * 单 Agent 的「其它 / 自填」：这句是本次选项的答复，不是新问题。
     * 走 /choice 的 text 通道由同一位专家接着跑；走 /messages 会被入口重新判路由，
     * 正是本刀要修的现象。工作流 / 方案等待仍优先走普通发送（它们已有成熟的续跑路径）。
     */
    const answerRoute = routeWorkbenchAnswer({
      customAnswer: customAnswer === true,
      waitingReply: continuingWaiting,
      agentChoiceOpen: lastAssistantChoiceOpen(turns.value),
      hasAttachments
    })
    if (answerRoute === 'agent-choice') {
      // 纯文本续作由 continueChoice 自己管单飞、气泡与收尾，这里直接交接
      await answerChoiceText(content)
      return
    }
    if (maContinuing && waitingTurn) {
      /*
       * 回执已写下、仍在等下一条：这一句是补上的内容，不能改写第一句回执。
       * 普通停等答复仍把选择写进询问卡。
       */
      if (turnAwaitingBroughtContent(waitingTurn)) {
        attachBroughtContent(waitingTurn, content, images, pendingAttachments(images, files, order))
      } else {
        markWaitingChoiceReplied(waitingTurn, content)
      }
    } else if (workflowContinuing) {
      // 工作流等待：先把旧选项摘掉，避免用户以为没点中而重复选
      clearWaitingChoice()
    }
    const runId = ++runSeq
    sending.value = true
    halted.value = false
    pageError.value = ''
    // 一次点击生成一次幂等键：网络重试 / 浏览器重放同一请求只真正跑一轮
    const idempotencyKey = newTrialIdempotencyKey()
    childPending.value = null
    // 手动发问接管展示：只停轮询，本轮改由 SSE 驱动
    stopPolling()
    /*
     * 等待回复时的输入是「对询问的回复」而不是新一轮提问：不插用户气泡，
     * 只续接一条助手轮把同一张执行卡往下推。后端同样不落 USER 事件，回放也不会多出气泡。
     */
    if (!continuingWaiting) {
      turns.value = [
        ...turns.value,
        {
          key: `wb-u-${Date.now()}`,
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
    }
    /*
     * 方案停等的回复不再新起助手轮：问句、已答正文与后续增量必须落在同一张子专家卡上，
     * 另起一轮会变成「旧的还在问 + 下面又长出一张同专家的卡」。
     * 工作流 / 普通轮仍按现网新起一轮（工作流的续跑卡自带完整节点表）。
     */
    let live: ChatTurn
    if (maContinuing && waitingTurn) {
      live = waitingTurn
      live.status = 'streaming'
      live.phase = 'planning'
      // 计时从这次回复重新起算：等待时长不该计入「本轮用时」
      live.startTime = Date.now()
      live.revision = (live.revision ?? 0) + 1
    } else {
      const nextAssistant = assistantTurn(`wb-a-${Date.now()}`, 'streaming')
      if (continuingWaiting) {
        // 续作轮没有入口判定：投影层据此不再等入口身份，也不会造出网关卡
        nextAssistant.continuation = true
      }
      turns.value = [...turns.value, nextAssistant]
      live = turns.value[turns.value.length - 1]
    }
    const controller = new AbortController()
    streamAbort = controller
    /** 失活 abort 不当失败；finally 里据此跳过 finishLive，保留气泡。 */
    let pausedByLeave = false
    let sessionId: number | undefined
    const touchSnapshot = () => {
      if (sessionId != null) {
        saveSnapshot(sessionId)
      }
    }
    try {
      sessionId = session.value && !isTempSession(session.value) ? session.value.id : undefined
      /** 草稿首条若带了 @：create 后立刻 PUT，再发消息；不把 @ 文案写入 query */
      const forceRoute = pendingForceRoute.value
      if (sessionId == null) {
        try {
          const { data } = await createWorkbenchSession()
          const created = data.data
          if (!created) {
            throw new Error('新建会话失败')
          }
          const preview = content.trim().slice(0, 80)
          session.value = {
            ...created,
            messageCount: 1,
            lastMsgPreview: (created.lastMsgPreview || '').trim() || preview
          }
          sessionId = created.id
          draftReady.value = false
          // 立刻记住：这之后刷新也要能回到本轮（此时库里还没有预览和轮次）
          rememberTrialSession(WORKBENCH_OWNER, created.id, 'workbench')
          history.value = [
            session.value,
            ...history.value.filter((row) => row.id !== created.id && !isTempSession(row))
          ]
          historyLoadedRows.value += 1
          historyTotal.value += 1
          rememberKnown(session.value)
          // 新建落库后更新时间就是创建时间，排到最上面并把列表滚回顶部
          touchSessionActivity(created.id)
          // 首条 @：建会话后立刻换线，再 SSE；换线失败则删掉刚建的空会话并回草稿态，保留本轮气泡错误提示
          if (forceRoute) {
            const switched = await applyRouteSwitch(created.id, forceRoute.routeKey, forceRoute)
            if (!switched) {
              try {
                await deleteWorkbenchSession(created.id)
              } catch {
                // 删除失败不挡回草稿：避免用户卡在「有 id 但未发言」的空会话
              }
              history.value = history.value.filter((row) => row.id !== created.id)
              historyLoadedRows.value = Math.max(0, historyLoadedRows.value - 1)
              historyTotal.value = Math.max(0, historyTotal.value - 1)
              session.value = sessionStub(TEMP_SESSION_ID, Date.now())
              draftReady.value = true
              pendingForceRoute.value = null
              routesToken += 1
              routesSessionId = undefined
              routes.value = undefined
              live.status = 'error'
              live.phase = 'error'
              // 失败落在本轮助手块里（同一轮只在一处完整说明），不再另起顶部横幅
              appendError(live, '指定线路失败，请 @ 重选或直接发送由系统匹配')
              return
            }
          } else {
            void loadRoutes(created.id)
          }
        } catch (error) {
          live.status = 'error'
          live.phase = 'error'
          // 建会话失败也落在本轮：保留原话（模型 / 路由类可行动提示），并提供重试
          appendError(live, messageOf(error, '新建会话失败'))
          // 新建失败常见原因是默认接待被停用：重读一次就绪状态，让横幅与输入禁用及时生效
          void loadConfig()
          return
        }
      }
      // 发送即清提及片：已落库会话在 @ 选定时已 PUT；草稿在上面 create→PUT。query 仍是纯正文
      pendingForceRoute.value = null
      // 追问会更新这条对话：立刻按更新时间排到最上面，列表回到顶部。每一轮都走同一条规则
      if (sessionId != null) {
        touchSessionActivity(sessionId)
      }
      // 登记到模块级：切走再回来能接上同一份时间线
      beginLive(sessionId, turns.value)
      const stream = createRunHandlers(live, touchSnapshot, sessionId)
      await streamWorkbenchMessage(
        sessionId,
        content,
        stream.handlers,
        controller.signal,
        images,
        idempotencyKey,
        files,
        order
      )
      const persisted = stream.state.persisted
      /*
       * 收尾已被新一轮接管（用户在上一条刚 done 时又发了一句）：
       * 不能再回写 turns / 不能 finishLive（会误伤新一轮的流式登记），收尾交给新一轮。
       */
      const superseded = runId !== runSeq
      // 落库后再用事件覆盖，避免把未入库的失败卡片刷掉
      if (!superseded && persisted && session.value && session.value.id === sessionId) {
        const asked = session.value.messageCount ?? 0
        session.value = {
          ...session.value,
          messageCount: asked > 0 ? asked : 1,
          lastMsgPreview: (session.value.lastMsgPreview || '').trim() || content
        }
      }
      if (superseded) {
        // 什么都不做：新一轮会自己对齐历史
      } else if (persisted) {
        finishLive(sessionId)
        if (session.value?.id === sessionId) {
          // mergeKeys=true：沿用本轮 key / 块 id，终答落地时整行不重建
          await openHistory(sessionId, true)
        } else {
          dropLive(sessionId)
        }
        // 首轮标题由后端异步生成：先单查一次，再按 [3s, 8s] 补拉；空标题保持「新对话」
        if ((session.value?.messageCount ?? 0) <= 1) {
          await refreshSessionTitle(sessionId)
          scheduleTitleRefresh(sessionId)
        }
      } else if (live.status === 'streaming' && !halted.value) {
        live.status = 'error'
        live.phase = 'error'
        if (!live.blocks.some((block) => block.kind === 'error')) {
          appendError(live, '连接已结束')
        }
      }
      if (!superseded) {
        await refreshHistoryHead()
      }
    } catch (error) {
      if (isStreamAbort(error)) {
        // 页签失活中断本轮 SSE：不当成发送失败，时间线留在原处，回来再续
        pausedByLeave = true
        return
      }
      live.status = 'error'
      live.phase = 'error'
      if (!halted.value && !live.blocks.some((block) => block.kind === 'error')) {
        appendError(live, messageOf(error, '发送失败'))
      }
    } finally {
      if (streamAbort === controller) {
        streamAbort = undefined
      }
      // 已被新一轮接管时不能收尾：finishLive / sending 都是新一轮正在用的状态
      if (runId === runSeq) {
        if (!pausedByLeave && sessionId != null) {
          finishLive(sessionId)
        }
        sending.value = false
        // 中断发生时人已经切回来：立刻续，不等下一次激活
        if (pausedByLeave && pageActive.value) {
          void resumeOpenTurn()
        }
      }
    }
  }

  /**
   * 点选项 → 断点续作：同一个 Agent 接着干，**不重走入口判词**。
   *
   * <p>为什么不能当普通消息再发一遍：那样会重新过一遍入口分流，选项可能被分给别的专家，
   * 这一轮就断了。续作端点在后端直接派回会话沿用的那位 Agent，前端只把 optionId 带上。
   *
   * <p>工作流停等时的点选是「对询问的回复」：不再插一条用户气泡，选择结果由执行卡的询问节点展示。
   * 单专家选项续作保持原有气泡（那条续作仍是一次可见的用户输入），避免把既有行为改坏。
   *
   * <p>前置条件与发送一致（就绪、会话未取消、不在发送中）；草稿没有可续作的上下文，直接忽略。
   *
   * @param optionId      被点选项的短标识（后端对照最后一条助手消息上的选项块校验）
   * @param label         选项展示文案（单专家续作用作本轮用户气泡；工作流续跑由后端投影写进节点）
   * @param choiceEventId 被点选项卡的 CHOICE 事件主键；可空（旧投影）
   */
  async function chooseOption(optionId: string, label: string, choiceEventId?: number) {
    const text = (label || '').trim()
    if (!(optionId || '').trim() || !text) {
      return
    }
    // 普通点选不带 text：后端仍按 optionId 命中校验，展示文案以服务端登记为准
    await continueChoice({ optionId: optionId.trim(), label: text, choiceEventId })
  }

  /**
   * 「其它 / 自填」→ 断点续作：用户自己写下的这句就是本次选项的答复。
   *
   * <p>与 {@link chooseOption} 共用同一条续作流程，区别只在载荷：
   * 平台自填行没有模型 option id，改为把原文放进 {@code text}，由后端放宽选项命中后
   * 派回同一位专家。绝不能再走普通发送——那会重新判路由，把答复当成新问题。
   *
   * <p>前置条件由调用方（{@link send}）先过一遍 canSend / sending；这里只挡空文本与草稿会话。
   *
   * @param content 用户在输入条里写下的答复原文
   */
  async function answerChoiceText(content: string) {
    const text = (content || '').trim()
    if (!text) {
      return
    }
    // text 只在自填时携带；后端据此跳过「必须命中模型 option」的校验
    await continueChoice({ optionId: '', label: text, text })
  }

  /**
   * 断点续作的共用执行体：点选项与自填答复只差请求载荷，其余完全一致。
   *
   * <p>为什么要共用：单飞、旧选项处理、用户气泡、直播登记、收尾与错误落点都是同一套纪律；
   * 各写一份迟早分叉（自填会漏掉某一步，或者气泡口径与点选不一致）。
   *
   * <p>普通点选传 {@code optionId + label}；自填传 {@code text} 与同样的用户气泡文案。
   * 工作流 / 方案停等的回复仍不插用户气泡，由后端投影写进询问节点。
   *
   * @param payload.optionId      被点选项的短标识；自填时为空串
   * @param payload.label         用户气泡文案：点选用选项文案，自填用用户原文
   * @param payload.text          自填答复原文；普通点选不传（传了会绕过后端的选项命中校验）
   * @param payload.choiceEventId 被点选项卡的 CHOICE 事件主键；自填 / 旧投影不传
   */
  async function continueChoice(payload: {
    optionId: string
    label: string
    text?: string
    choiceEventId?: number
  }) {
    const current = session.value
    const text = (payload.label || '').trim()
    const customAnswer = payload.text != null
    if (
      sending.value ||
      !canSend.value ||
      !current ||
      isTempSession(current) ||
      !text ||
      (!customAnswer && !(payload.optionId || '').trim())
    ) {
      return
    }
    /*
     * 旧卡 / 已答复卡：带主键时先按主键确认。
     * - 已答复：直接返回（卡上已有「您的选择」），不再发请求；
     * - 已失效：明确提示，不续跑会话里更新的另一条等待，也不假装选上。
     */
    if (payload.choiceEventId != null) {
      const clicked = choiceBlockByEventId(turns.value, payload.choiceEventId)
      if (clicked?.choice?.reply) {
        return
      }
      if (!isCurrentWaitingChoice(turns.value, payload.choiceEventId)) {
        ElMessage.warning('这张选项卡已失效，请选择当前等待的选项')
        return
      }
    }
    const sessionId = current.id
    // 方案 / 工作流停等：点选是回复询问，不是新一轮提问，消息流里不插用户气泡
    const replyToWaiting = waitingReply.value
    const waitingTurn = waitingChoiceTurn(turns.value)
    /*
     * 点下选项就先把旧选项摘掉，续跑帧到达后再把旧卡收走。
     * 方案停等更进一步：直接把这次选择写回同一张子专家卡（选项清空、留「您的选择」），
     * 并让后续增量接在这一轮，不另起一张卡。
     */
    /*
     * 只有被点的就是当前等待时才当场收口：旧卡 / 失效卡不能因为选项 id 相同
     * 就被假写成「您的选择」，也不能顺手清掉当前等待的 chips。
     */
    if (waitingTurn && isCurrentWaitingChoice(turns.value, payload.choiceEventId)) {
      markWaitingChoiceReplied(waitingTurn, text, payload.choiceEventId)
    } else if (replyToWaiting && payload.choiceEventId == null) {
      clearWaitingChoice()
    }
    const runId = ++runSeq
    sending.value = true
    halted.value = false
    pageError.value = ''
    childPending.value = null
    // 手动续作接管展示：停轮询，这一轮改由 SSE 驱动
    stopPolling()
    // 单专家选项 / 自填续作仍保留用户气泡；等待中（方案 / 工作流）的回复只体现在对应卡片上
    if (!replyToWaiting) {
      turns.value = [
        ...turns.value,
        { key: `wb-u-${Date.now()}`, role: 'user', text, blocks: [], phase: 'done', status: 'done', startTime: 0 }
      ]
    }
    /*
     * 续作轮打标记：投影层据此**不去等入口报身份**（这一轮本来就没有入口判定），
     * 专家的思考直接出在自己块上，既不会被抢到入口，也不会因为等身份而晚出块。
     * 方案停等复用等待那一轮：不再新起助手轮，增量继续长在同一张子专家卡上。
     */
    let live: ChatTurn
    if (waitingTurn) {
      live = waitingTurn
      live.status = 'streaming'
      live.phase = 'planning'
      live.startTime = Date.now()
      live.revision = (live.revision ?? 0) + 1
    } else {
      turns.value = [...turns.value, { ...assistantTurn(`wb-a-${Date.now()}`, 'streaming'), continuation: true }]
      live = turns.value[turns.value.length - 1]
    }
    const controller = new AbortController()
    streamAbort = controller
    let pausedByLeave = false
    const touchSnapshot = () => saveSnapshot(sessionId)
    beginLive(sessionId, turns.value)
    const stream = createRunHandlers(live, touchSnapshot, sessionId)
    try {
      // text 只在自填时进请求载荷；普通点选保持改前的 {optionId}
      await streamWorkbenchChoice(
        sessionId,
        (payload.optionId || '').trim(),
        stream.handlers,
        controller.signal,
        payload.text,
        payload.choiceEventId
      )
      // 与发送同口径：收尾已被新一轮接管就不再回写（避免冲掉新气泡）
      const superseded = runId !== runSeq
      if (superseded) {
        // 交给新一轮收尾
      } else if (stream.state.persisted) {
        finishLive(sessionId)
        if (session.value?.id === sessionId) {
          await openHistory(sessionId, true)
        } else {
          dropLive(sessionId)
        }
      } else if (live.status === 'streaming') {
        live.status = 'error'
        live.phase = 'error'
        if (!pageError.value) {
          pageError.value = '连接已结束'
        }
      }
      if (!superseded) {
        await refreshHistoryHead()
      }
    } catch (error) {
      if (isStreamAbort(error)) {
        pausedByLeave = true
        return
      }
      live.status = 'error'
      live.phase = 'error'
      pageError.value = messageOf(error, '续作失败')
    } finally {
      if (streamAbort === controller) {
        streamAbort = undefined
      }
      if (runId === runSeq) {
        if (!pausedByLeave) {
          finishLive(sessionId)
        }
        sending.value = false
        if (pausedByLeave && pageActive.value) {
          void resumeOpenTurn()
        }
      }
    }
  }

  /**
   * 一轮 SSE 的增量处理器（发送与续作共用）。
   *
   * <p>为什么抽出来：两条路径只差「请求打哪个端点」，帧协议与时间线写法必须完全一致；
   * 各写一份迟早分叉（选项续作出块与普通发送不一样，用户会以为点错了人）。
   *
   * <p>身份帧的当前归属：participant 帧先于该步的思考 / 工具到达，后续增量带上 id + 名字，
   * 时间线按身份归块，不再靠「最后一条 route 文案」猜说话人。
   *
   * @param live          本轮助手消息（自增量的落点）
   * @param touchSnapshot 一拍落一次快照，刷新后可恢复
   * @return handlers 与可读的运行态 `state`（是否已收到落库终帧）
   */
  function createRunHandlers(live: ChatTurn, touchSnapshot: () => void, sessionId?: number) {
    const state = {
      activeParticipantId: '',
      activeParticipantName: '',
      activeKind: '',
      activeDepth: undefined as number | undefined,
      persisted: false,
      /** 是否已经给本轮写过失败说明：onError / 连接中断都只落一处 */
      errorReported: false
    }
    const handlers: TrialStreamHandlers = {
      onPhase: (phase) => {
        live.phase = phase
      },
      onParticipant: (participant) => {
        // begin=true：这一步真正开始，先补块（前端立刻出块，不等思考 / 工具）
        if (participant.begin) {
          appendParticipantBegin(live, participant)
        }
        /*
         * 终态帧（begin=false + state）：把「这一步结束了」落到块上。
         * 少了这一支，子专家跑完、甚至失败之后，卡上仍按整轮 streaming 显示「正在作答」，
         * 一直转到汇总落屏才一起停下来。
         */
        if (participant.state) {
          appendParticipantEnd(live, participant)
        }
        // 入口身份落到轮上：入口判定的推理按 id 认领，避免被决策行 / 说明行挡在后面时丢掉
        if (participant.kind === 'gateway' && participant.id) {
          live.entryParticipantId = participant.id.trim()
          /*
           * 入口名同时记下：虚拟根试跑时方案自己就是入口，协调人卡片标题只能靠这一帧；
           * 主页对话的入口名是「智能网关」，投影会先比对入口 id 与计划所属方案，不会误用。
           */
          const entryName = (participant.name || '').trim()
          if (entryName) {
            live.entryParticipantName = entryName
          }
        }
        const nextId = (participant.id || '').trim()
        const samePerson = !!nextId && nextId === state.activeParticipantId
        state.activeParticipantId = nextId
        state.activeParticipantName = (participant.name || '').trim() || (samePerson ? state.activeParticipantName : '')
        // kind / depth 只在这一帧真带了才更新。归属切换帧经常不带 depth，不能把上一位的层级清掉后再贴错人
        const nextKind = (participant.kind || '').trim()
        if (nextKind) {
          state.activeKind = nextKind
        } else if (!samePerson) {
          state.activeKind = ''
        }
        if (typeof participant.depth === 'number') {
          state.activeDepth = participant.depth
        } else if (!samePerson) {
          state.activeDepth = undefined
        }
        touchSnapshot()
      },
      onRoute: (summary) => {
        // 路由判定进思考时间线；kind / depth 只在路由名对得上当前参与者时写入
        appendRoute(live, summary, state.activeParticipantId, state.activeParticipantName, undefined, {
          participantKind: state.activeKind,
          participantDepth: state.activeDepth
        })
        touchSnapshot()
      },
      onReasoning: (text) => {
        // 思考带身份帧：主纠错的判定思考回放后要能挂回那条短交接
        appendText(live, 'reasoning', text, state.activeParticipantId, state.activeParticipantName, undefined, {
          participantKind: state.activeKind,
          participantDepth: state.activeDepth
        })
        touchSnapshot()
      },
      onVision: (text) => {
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
        live.phase = 'tool'
        /*
         * 先尝试把结果补到前面那条「正在调用」胶囊上；补不到（历史流 / 后端没发开始事件）
         * 再退化成追加一条结果块，保证工具结果永远不会丢。
         */
        const merged = completeTool(
          live,
          tool.name || '',
          tool.line,
          tool.result,
          tool.success !== false,
          tool.sandbox
        )
        if (!merged) {
          appendTool(
            live,
            tool.line,
            tool.result,
            state.activeParticipantId,
            state.activeParticipantName,
            tool.sandbox
          )
        }
        touchSnapshot()
      },
      onToolStart: (name) => {
        live.phase = 'tool'
        appendToolStart(live, name, state.activeParticipantId, state.activeParticipantName)
        touchSnapshot()
      },
      onPlan: (plan) => {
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
      onChildPlanPending: (pending) => {
        // 子专家计划待批准：后端单批准槽保证同时只有一条
        childPending.value = pending
      },
      onFileGenerated: (file) => {
        /*
         * 文件作者**只认产生处**：后端帧自带作者就用它，没带就留空（无主），
         * 绝不用「当前归属」兜底——汇总结论阶段只推「方案结论：X」，当前归属常常是
         * 工作流 / 汇总那条，别人的文件就会先挂到它们卡上、再改挂别人。
         * 无主产物由投影层按真实作者卡归位，宁可晚一拍，也不猜错人。
         */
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
      onChoice: (choice) => {
        /*
         * 结构化选项总是晚于本轮正文到达：补一条选项块，带着当前参与者身份，
         * 投影层据此把 chips 挂到同一位专家的气泡下方（实现层不再从正文猜列表）。
         */
        appendChoice(
          live,
          {
            question: choice.question || '',
            options: choice.options || [],
            reply: choice.reply || undefined,
            waiting: choice.waiting === true,
            ...(choice.eventId != null ? { eventId: choice.eventId } : {})
          },
          state.activeParticipantId,
          state.activeParticipantName
        )
        touchSnapshot()
      },
      onChoiceRetract: () => {
        // 动态补人成功：停等没发生，撤回刚推出去的到顶卡
        retractWaitingChoice(live)
        touchSnapshot()
      },
      onWorkflow: (view) => {
        /*
         * 工作流执行卡片：整份状态快照，原位覆盖同一块。
         * 工作流没有 token 输出，这张卡片就是它在消息流里的唯一可见载体；
         * 漏掉这条会让整张卡片只在刷新后的落库回放里出现。
         */
        appendWorkflow(live, view, state.activeParticipantId, state.activeParticipantName, sessionId)
        /*
         * 续跑轮拿到第一帧工作流快照时，把上一轮那张「停在询问」的卡收掉：
         * 同一条运行只能有一张执行卡，否则直播里会同时出现「还在问」和「又起一条」。
         * 回放走 turnsFromEvents 里的同一函数，直播 / 收尾 / 回放共用一个口径。
         *
         * 这里不回写 turns.value 数组引用：beginLive 存的是这份数组，
         * 换引用会让快照（刷新后恢复直播画面）读到旧内容；旧轮被就地改写，
         * blocks / revision 的写入本身就会触发签名重算。
         */
        absorbWaitingWorkflowCards(turns.value)
        touchSnapshot()
      },
      onAssistant: (text) => {
        // 用户已停止：不再把停止之后到达的正文追加到「已中断」的轮上
        if (halted.value) {
          return
        }
        if (live.phase !== 'done') {
          live.phase = 'answering'
        }
        appendText(live, 'assistant', text, state.activeParticipantId, state.activeParticipantName)
        touchSnapshot()
      },
      /**
       * 撤回刚流出去的中途说明：先把它从正文块尾部摘掉。
       *
       * <p>不在这里补思考：后端紧接着会下发同一段 reasoning 增量，补两次会重影。
       * 撤回后仍调用 touchSnapshot，刷新时内存快照已经是修正过的正文。
       */
      onAssistantRetract: (text) => {
        if (halted.value) {
          return
        }
        retractAssistantText(live, text, state.activeParticipantId, state.activeParticipantName)
        touchSnapshot()
      },
      onDone: (payload) => {
        state.persisted = true
        live.status = payload.status === 'FAILED' ? 'error' : 'done'
        live.phase = payload.status === 'FAILED' ? 'error' : 'done'
        if (halted.value) {
          // 停止后服务端还会回一帧「已中断」终态：本轮已标好，不再补失败文案
          childPending.value = null
          sending.value = false
          // 本轮的压制到此结束，续作 / 下一轮重新按正常路径处理
          halted.value = false
          return
        }
        if (payload.planPending) {
          live.planPending = true
          live.status = 'done'
          live.phase = 'done'
        }
        childPending.value = null
        // 失败轮在助手块里给一条完整说明；onError 已给过时不重复
        if (payload.status === 'FAILED' && !state.errorReported) {
          appendError(live, friendlyWorkbenchError(payload.errorSummary || '本轮执行失败'))
          state.errorReported = true
        }
        /*
         * 输入立刻放开（P0-C2）：收尾的历史对齐还要几个请求，不能让它挡着「问下一句」。
         * 上一轮的收尾若与新一句撞车，由 runSeq 判定为「已被接管」，不会再回写 turns。
         */
        sending.value = false
      },
      onError: (message) => {
        live.status = 'error'
        live.phase = 'error'
        childPending.value = null
        // 已停止的轮不再追加第二条失败说明（避免与「已中断」打架）
        if (!halted.value) {
          appendError(live, friendlyWorkbenchError(message || '本轮执行失败'))
        }
        // 无论是否被停止，onDone 都不再补第二条
        state.errorReported = true
      }
    }
    return { handlers, state }
  }

  /**
   * 清空当前会话事件：删事件、重置轮次，会话与标题保留，之后可以继续发送。
   *
   * <p>两个入口（左栏「清空当前」与主列标题旁菜单）共用本函数，结果必须一致：
   * 右栏时间线清空、当前会话换成服务端返回的清空态、左栏同一行原位更新。
   *
   * <p>为什么清空要丢掉本轮的流式登记与刷新快照：清空后服务端没有事件了，
   * 若本地还留着 finished 的流或 sessionStorage 快照，下次打开这条会话会先把
   * 已清掉的旧内容铺出来，再被空事件拍平 —— 看起来就是「清空没生效」。
   *
   * @param target 触发入口持有的会话（标题菜单显式传入）；缺省或形状不符时
   *               取当前会话，避免把事件对象误当成会话去清
   */
  async function clearCurrent(target?: TrialSession) {
    // 左栏按钮 emit 不带参（Vue 以零参调用），标题菜单显式传会话对象；
    // 这里按 id 形状兜底，避免把事件对象误当成会话去清。
    const current = target && typeof target.id === 'number' ? target : session.value
    // 闸门与两个入口按钮的置灰条件一致：发送 / 续订中不改会话，清空也会被服务端拒绝
    if (!current || isTempSession(current) || sending.value || resuming.value) {
      return
    }
    try {
      await ElMessageBox.confirm('清空当前会话的对话记录？会话会保留，可以继续发送。', '清空当前', {
        type: 'warning'
      })
    } catch {
      return
    }
    try {
      const { data } = await clearWorkbenchSession(current.id)
      // 0 轮次即无消息：后端重置轮次时不动 last_msg_preview 列，若原样收下，
      // 左栏会把已清掉的正文继续当成「最后一条消息」。这里统一抹掉预览，
      // 让 session / 登记表 / 列表行三处口径一致；标题仍用服务端返回值，不另编。
      const cleared = data.data
        ? { ...data.data, messageCount: 0, lastMsgPreview: '' }
        : undefined
      // 清空后这一轮不可能还在跑：停掉续订，丢掉本地流登记与刷新快照（dropLive 一并清快照）。
      // 否则下次重进这条会话会先把已清掉的旧内容铺出来，再被空事件拍平。
      stopResume()
      dropLive(current.id)
      turns.value = []
      pageError.value = ''
      childPending.value = null
      pendingForceRoute.value = null
      detached.value = false
      // 清空后没有可中断 / 已中断的轮次：不把上一轮的停止态带进空时间线
      halted.value = false
      if (cleared) {
        session.value = cleared
        rememberKnown(cleared)
      }
      // 清空不影响沿用线路，但一次手动换线的强制标记会被后端清掉：重读以对齐
      void loadRoutes(current.id)
      // 先按服务端刷第 1 页（时间 / 分组对齐），再把清空态写回同一行。
      // 顺序不能反：refreshHistoryHead 的合并规则会为「本轮执行中」保护本地补过的
      // 轮次与预览（取较大值、空值回落本地），清空后服务端是 0 轮次，这些保护
      // 恰好会把行「护」回清空前的老样子。
      await refreshHistoryHead()
      if (cleared) {
        applyClearedRow(cleared)
      }
      // 行可能刚被移到「今天」第一条：让左栏把选中行滚进视野，避免时间变了、列表还停在旧位置
      historyRevealToken.value += 1
      ElMessage.success('已清空当前会话')
    } catch {
      pageError.value = '清空失败'
    }
  }

  /**
   * 把清空后的会话写回左栏同一行与本地登记表。
   *
   * <p>为什么不能只靠 refreshHistoryHead：它按 id 合并时会保护本地已按事件补齐的
   * 轮次 / 预览，清空后服务端是 0 轮次，这些保护会让行保持旧数据。这里以清空接口
   * 返回的会话为准显式覆盖，保证「左栏按钮」与「标题旁菜单」拿到同一结果。
   *
   * <p>只替换清空会变的字段（轮次 / 预览 / 状态 / 时间），标题保持原样：清空的
   * 产品语义是保留会话与标题，之后可以继续发送。
   *
   * @param cleared 清空接口返回并归一化过的会话（轮次 0、预览已抹空）
   */
  function applyClearedRow(cleared: TrialSession) {
    const index = history.value.findIndex((row) => row.id === cleared.id)
    if (index >= 0) {
      // 保留行上已有的本地展示字段（agentName 等），其余以服务端清空态为准
      const row = {
        ...history.value[index],
        ...cleared
      }
      /*
       * 时间变了还要重排：分组只按更新时间分桶，组内顺序沿用数组顺序。
       * 只改 updateTime 不移动行，就会出现「行已显示刚刚，却仍在今天末尾」。
       * 位置按服务端时间落到第一条比它旧的行之前；时间未更新（stamp=0）时原位不动，
       * 不在前端伪造「刚刚」，也不把它硬拽进「今天」。
       */
      const stamp = parseSessionTime(row.updateTime || row.startTime)
      history.value.splice(index, 1)
      if (stamp > 0) {
        const insertAt = history.value.findIndex((item) => {
          const other = parseSessionTime(item.updateTime || item.startTime)
          return other > 0 && other <= stamp
        })
        if (insertAt >= 0) {
          history.value.splice(insertAt, 0, row)
        } else {
          history.value.push(row)
        }
      } else {
        history.value.splice(index, 0, row)
      }
    }
    const existing = knownSessions.value.get(cleared.id)
    if (!existing) {
      return
    }
    // patchKnown 对空预览会回落旧值，清空必须真正抹掉，因此直接替换登记表条目
    const next = new Map(knownSessions.value)
    next.set(cleared.id, {
      ...existing,
      ...cleared,
      messageCount: 0,
      lastMsgPreview: ''
    })
    knownSessions.value = next
  }

  /** 左栏三点菜单：重命名 / 删除。 */
  function onSessionCommand(command: string, item: TrialSession) {
    if (command === 'rename') {
      void renameSession(item)
      return
    }
    if (command === 'remove') {
      void removeSession(item)
    }
  }

  /** 重命名会话。取消输入不提示；接口失败才写错误。 */
  async function renameSession(item: TrialSession) {
    if (sending.value) {
      return
    }
    let title = ''
    try {
      const answered = await ElMessageBox.prompt('请输入会话名称', '重命名', {
        inputValue: (item.sessionTitle || '').trim(),
        inputPattern: /\S+/,
        inputErrorMessage: '名称不能为空'
      })
      title = answered.value.trim()
    } catch {
      return
    }
    try {
      const { data } = await renameWorkbenchSession(item.id, title)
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

  /** 逻辑删除；删的是当前条时清空右栏。 */
  async function removeSession(item: TrialSession) {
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
      await deleteWorkbenchSession(item.id)
      forgetTrialSession(item.id)
      history.value = history.value.filter((row) => row.id !== item.id)
      historyLoadedRows.value = Math.max(0, historyLoadedRows.value - 1)
      historyTotal.value = Math.max(0, historyTotal.value - 1)
      if (session.value?.id === item.id) {
        resetConversation()
        if (ready.value) {
          startDraft()
        }
      }
      await refreshHistoryHead()
    } catch {
      pageError.value = '删除失败'
    }
  }

  /**
   * 批准待执行计划。批准接口要跑完整轮才返回，期间先本地切到「执行中」。
   *
   * @param planId 该轮计划标识；用于本地定位
   */
  async function approvePlan(planId?: string) {
    const current = session.value
    if (!current || isTempSession(current) || approving.value) {
      return
    }
    approving.value = true
    pageError.value = ''
    const id = current.id
    markTurnRunning(id, true)
    beginApprovedRun(planId)
    try {
      await approveWorkbenchPlan(id)
      clearPendingPlanFlag(planId)
      dropLive(id)
      finishLive(id)
      await openHistory(id)
      await refreshHistoryHead()
    } catch (error) {
      pageError.value = messageOf(error, '批准失败')
      endApprovedRun(planId)
      await openHistory(id)
    } finally {
      approving.value = false
      finishLive(id)
    }
  }

  /**
   * 取消待执行计划：后端只落一条「计划已取消」，不执行任何步骤。
   *
   * @param planId 该轮计划标识
   */
  async function rejectPlan(planId?: string) {
    const current = session.value
    if (!current || isTempSession(current) || approving.value) {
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
    const id = current.id
    approving.value = true
    pageError.value = ''
    try {
      await rejectWorkbenchPlan(id)
      advancePlanStateFor(planId, 'REJECTED')
      clearPendingPlanFlag(planId)
      dropLive(id)
      finishLive(id)
      await openHistory(id)
      await refreshHistoryHead()
    } catch (error) {
      pageError.value = messageOf(error, '取消失败')
    } finally {
      approving.value = false
    }
  }

  /** 批准 / 拒绝编排根下的子专家计划。 */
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
        await approveWorkbenchPlan(id, target.routeKey)
      } else {
        await rejectWorkbenchPlan(id, target.routeKey)
      }
      childPending.value = null
      if (!approved) {
        ElMessage.info('已拒绝该子计划，该子会记为失败，其它子继续')
      }
    } catch (error) {
      pageError.value = messageOf(error, approved ? '批准子计划失败' : '拒绝子计划失败')
      await refreshChildPending(id)
    } finally {
      childDeciding.value = false
    }
  }

  /** 读待批准计划并写回时间线；失败不影响已渲染内容。 */
  async function restorePendingPlan(id: number, token: number) {
    let pending: TrialPlanView | null = null
    try {
      const { data } = await getPendingWorkbenchPlan(id)
      pending = data.data || null
    } catch {
      pending = null
    }
    if (token !== openToken) {
      return
    }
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

  /** 刷新「子计划待批准」卡片；响应回来时已切会话则丢弃。 */
  async function refreshChildPending(id: number) {
    let pending: TrialChildPlanPendingChunk | null = null
    try {
      const { data } = await getPendingWorkbenchChildPlan(id)
      pending = data.data || null
    } catch {
      pending = null
    }
    if (session.value?.id !== id) {
      return
    }
    childPending.value = pending
  }

  /** 首轮结束后按会话单查补标题；成功返回 true。 */
  async function refreshSessionTitle(id: number) {
    try {
      const { data } = await getWorkbenchSession(id)
      const fresh = data.data
      const freshTitle = (fresh?.sessionTitle || '').trim()
      if (!freshTitle) {
        return false
      }
      const row = history.value.find((item) => item.id === id)
      if (row) {
        row.sessionTitle = freshTitle
        row.titleSource = fresh?.titleSource
      }
      if (session.value?.id === id) {
        session.value = { ...session.value, sessionTitle: freshTitle, titleSource: fresh?.titleSource }
      }
      return true
    } catch {
      return false
    }
  }

  /**
   * 首轮后按 [3s, 8s] 补拉列表标题；已有标题即停。
   * 异步摘要未完成前左栏继续「新对话」，命中后替换；失败不另造展示规则。
   */
  function scheduleTitleRefresh(id: number) {
    stopTitleRefresh()
    const row = history.value.find((item) => item.id === id)
    if (row && (row.sessionTitle || '').trim()) {
      return
    }
    const delays = [...TITLE_REFRESH_DELAYS]
    const tick = () => {
      titleTimer = window.setTimeout(async () => {
        await refreshHistoryHead()
        const fresh = history.value.find((item) => item.id === id)
        if (!fresh || (fresh.sessionTitle || '').trim()) {
          return
        }
        if (delays.length) {
          tick()
        }
      }, delays.shift() ?? 0)
    }
    tick()
  }

  /** 停掉标题补拉。 */
  function stopTitleRefresh() {
    if (titleTimer) {
      window.clearTimeout(titleTimer)
      titleTimer = undefined
    }
  }

  /** 读这一轮的最新内容：内存快照优先，落库事件补历史。 */
  async function fetchResumeEvents(id: number): Promise<{ live: boolean; events: TrialEvent[] }> {
    const [persisted, liveResp] = await Promise.all([listWorkbenchEvents(id), fetchLiveSafe(id)])
    const stored = persisted.data.data || []
    const live = liveResp
    /*
     * 落库已经写出这一轮的终态（没有开口，且序号不落后于内存末条）：
     * 权威数据已就绪，只是 finally 里的 live.clear 还有竞态窗口。
     * 这时若仍按「内存有增量」进入续订，会把已经结束的一轮重新标成 streaming，
     * 所有未收口参与者一起转圈——收尾回放和刷新都会撞上。
     */
    if (live.length && !coversLiveTail(stored, live)) {
      return { live: true, events: mergeBySeq(stored, live) }
    }
    // 内存快照不覆盖落库末尾（或已清空）：只认落库事件，回放才是最终身份与终态
    return { live: false, events: stored.length ? stored : mergeBySeq(stored, live) }
  }

  /**
   * 落库事件是否已经覆盖内存快照的末尾。
   *
   * <p>判据：落库事件里这一轮已经没有开口（{@link hasOpenTurn} 为 false，末尾即使跟着
   * 装配说明 / 子 Agent 失败等 system 事件也算收口），且末尾 seq 不小于内存末条。
   * 续跑进行中时落库停在「已答复」CHOICE 或等待用的空 assistant，seq 明显落后于内存，
   * 不会误判成已完成；整轮落库后两者 seq 对齐，才认定权威数据已接管。
   *
   * @param stored     已落库事件
   * @param liveEvents 内存快照事件
   * @return true 表示落库已经写出这一轮的终态
   */
  function coversLiveTail(stored: TrialEvent[], liveEvents: TrialEvent[]): boolean {
    const storedTail = lastEventOf(stored)
    const liveTail = lastEventOf(liveEvents)
    if (!storedTail || !liveTail) {
      return false
    }
    if (hasOpenTurn(stored)) {
      return false
    }
    return (storedTail.seq ?? 0) >= (liveTail.seq ?? 0)
  }

  /** 序号最大的一条事件；空数组返回 undefined。 */
  function lastEventOf(events: TrialEvent[]): TrialEvent | undefined {
    let tail: TrialEvent | undefined
    for (const item of events) {
      if (!tail || (item.seq ?? 0) >= (tail.seq ?? 0)) {
        tail = item
      }
    }
    return tail
  }

  /** 读内存增量；失败按空处理（老后端 / 多实例读不到都算正常）。 */
  async function fetchLiveSafe(id: number): Promise<TrialEvent[]> {
    try {
      const { data } = await listWorkbenchLiveEvents(id)
      return data.data || []
    } catch {
      return []
    }
  }

  /** 按 seq 合并两份事件，后者覆盖同序号旧值。 */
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
   * 续订判定用的状态。列表行是服务端权威；当前会话其次；本地补行最后。
   * 这样启动收口写成取消之后，不会被内存里的旧 RUNNING 壳盖回去。
   */
  function progressStatus(id: number): string | undefined {
    const listed = history.value.find((item) => item.id === id)
    if (listed?.status) {
      return listed.status
    }
    if (session.value?.id === id && session.value.status) {
      return session.value.status
    }
    return knownSessions.value.get(id)?.status
  }

  /**
   * 这一轮在库里是否还没收口（续订闸的统一出口）。
   *
   * <p>口径本身在 {@code trialMessages.resumeTurnOpen}（便于单测钉住）：
   * 末尾仍开口 → 是；已落「已中断」闭环 → 否；最后一张工作流卡看起来还在跑 → 是；
   * 合并了内存快照且还有没终态的参与者（MA / 单 Agent）→ 是。
   *
   * @param events 已落库事件（可含内存增量）
   * @param live   是否合并了内存快照；参与者证据只在这个分支生效
   * @return true 表示还应继续续订
   */
  function turnStillOpen(events: TrialEvent[], live = false): boolean {
    return resumeTurnOpen(events, live)
  }

  /**
   * 是否需要续订：终态不续；其余仍是末尾未收尾且不过旧，或「刚建会话、事件还没落库」。
   *
   * <p>工作流点选续跑不落 USER 事件，落库末尾是「正在等待你的回复」那条 assistant，
   * {@link hasOpenTurn} 会判成已收口。这类「已答复、正在续跑」由
   * {@link resumeTurnOpen} 另认（最后一张卡仍在跑：reply 已答复、或卡片头仍是
   * 未收口的 RUNNING），命中时同样要续订，否则页面停在回放上不会自愈。
   *
   * <p>MA / 单 Agent 同理：合并内存快照后，末尾 assistant 增量会让 {@link hasOpenTurn}
   * 判成收口，但快照里还有没终态的参与者；这一条也要能补上，否则专家卡还在动、
   * 页面却已进纯回放。
   *
   * <p>静默上限只作用在常规分支：那条等待 assistant 可能是几十分钟前落的，
   * 拿它当「这一轮静默了很久」会把真正在续跑的运行判成僵尸。
   * 卡片分支的证据来自节点状态，运行确实在动，另有 {@code RESUME_MAX_MS} 兜底；
   * 但已停止（「已中断」闭环）的一轮必须让卡片证据失效，不能把停止后的卡一直续起来。
   *
   * @param id     会话主键
   * @param events 已落库事件（可含内存增量）
   * @param live   是否合并了内存快照；参与者证据只在这个分支生效
   */
  function shouldResume(id: number, events: TrialEvent[], live = false) {
    const current = session.value
    const same = !!current && current.id === id
    const open = hasOpenTurn(events)
    // 卡片证据只在末尾已收口时补位；resumeTurnOpen 内已含「已中断」反向闸
    const cardResuming = !open && resumeTurnOpen(events, live)
    return shouldResumeTurn({
      status: progressStatus(id),
      open: open || cardResuming,
      stale: open ? openTurnStale(events, RESUME_FRESH_MS) : false,
      hasEvents: events.length > 0,
      pendingMs: PENDING_FIRST_EVENT_MS,
      sessionStamp: same ? parseSessionTime(current?.startTime || current?.updateTime) : 0,
      sameSession: same
    })
  }

  /**
   * 重进续订：本页没有 SSE 时靠短轮询把这一轮「续」出来。
   *
   * @param id          会话主键
   * @param first       刚拉到的事件
   * @param keepCurrent true 表示右栏已有更完整内容（刷新前快照），首拍不要拍平
   * @param liveMode    true 表示 first 含内存增量，本轮仍在跑
   */
  function beginResume(id: number, first: TrialEvent[], keepCurrent = false, liveMode = false) {
    const token = ++pollToken
    const startTime = Date.now()
    resumingId = id
    markTurnRunning(id, true)
    detached.value = !liveMode && !hasLiveStream(id)
    /*
     * 内存增量比刷新前快照新：必须首发用它。
     * 快照可能停在推理 / 工具还没到达的那一拍，继续保留会让「已经出现过的过程」消失；
     * 只在拿不到内存增量的纯落库回放里才保留快照，避免先闪一版不完整的历史。
     */
    const keepSnapshot = keepCurrent && !liveMode
    resumeSignature = keepSnapshot ? resumeSignatureOf(first, liveMode) : ''
    if (!keepSnapshot) {
      applyResumeEvents(id, first, liveMode)
    }
    scheduleResume(id, token, startTime)
  }

  /**
   * 排下一次续订轮询；令牌失配或页签已失活直接退出，不再挂表。
   *
   * @param delayMs 下一拍的间隔；缺省用常规节奏（见 {@code RESUME_POLL_MS}）
   */
  function scheduleResume(id: number, token: number, startTime: number, delayMs = RESUME_POLL_MS) {
    if (!pageActive.value) {
      return
    }
    pollTimer = window.setTimeout(async () => {
      if (token !== pollToken || !pageActive.value) {
        return
      }
      if (Date.now() - startTime > RESUME_MAX_MS) {
        // 等待超时：不知道后端真实终态，按 error 收口，避免整排头像无限转
        finishResume('error')
        pageError.value = '本轮等待超时，请稍后重新打开会话查看结果'
        return
      }
      try {
        const { live, events } = await fetchResumeEvents(id)
        if (token !== pollToken || !pageActive.value) {
          return
        }
        if (live) {
          detached.value = false
          applyResumeEvents(id, events, true)
          scheduleResume(id, token, startTime)
          return
        }
        detached.value = true
        applyResumeEvents(id, events)
        if (!events.length && Date.now() - startTime > RESUME_EMPTY_MS) {
          finishResume()
          return
        }
        if (events.length && !turnStillOpen(events)) {
          clearSnapshot(id)
          dropLive(id)
          finishResume()
          await refreshHistoryHead()
          return
        }
        /*
         * 卡上节点 / 参与者都已停下：这条运行其实跑完了，只是终态还没落库。
         * 继续按 2 秒一拍空转到硬顶没有意义，放慢到下一个更宽的间隔再捞终态。
         * 仍留在续订里（不 finish），页面保持运行中，直到终态把它改成已完成。
         * F2 / F3：不要求 reply 证据；工作流卡与 MA 参与者卡各自判断是否还在推进。
         */
        if (events.length && !turnProgressing(events, live)) {
          scheduleResume(id, token, startTime, RESUME_POLL_SLOW_MS)
          return
        }
        scheduleResume(id, token, startTime)
      } catch {
        // 单次失败不放弃，下一拍继续；连续失败由超时兜底
        scheduleResume(id, token, startTime)
      }
    }, RESUME_POLL_MS)
  }

  /** 把轮询到的全量事件重放成时间线。 */
  function applyResumeEvents(id: number, events: TrialEvent[], live = false) {
    const signature = resumeSignatureOf(events, live)
    if (signature === resumeSignature) {
      return
    }
    resumeSignature = signature
    if (!events.length) {
      // 本地已经有用户气泡时不能换成空占位，否则失活后续回来消息会被清掉
      if (turns.value.some((turn) => turn.role === 'user')) {
        return
      }
      const placeholder = assistantTurn('wb-live-tail', 'streaming')
      placeholder.phase = 'planning'
      turns.value = [placeholder]
      bindLiveTurns(id, turns.value)
      return
    }
    const rebuilt = foldNextMessageContentTurns(turnsFromEvents(events))
    /*
     * 回放少掉了本地已经出现的用户提问（本轮 user 行还没落库 / 事件接口落后一拍）：
     * 整表替换就会把中栏已经画出来的问答气泡拍掉，只剩助手卡。
     * 这一拍保留本地时间线（它已有用户气泡与本轮流式内容），元数据照常同步，
     * 等下一拍回放补齐后再对齐。
     */
    const localAsks = turns.value.filter((turn) => turn.role === 'user').length
    const rebuiltAsks = rebuilt.filter((turn) => turn.role === 'user').length
    if (rebuiltAsks >= localAsks || !localAsks) {
      turns.value = rebuilt
      if (live || turnStillOpen(events, live)) {
        turns.value = markLiveTail(turns.value, events)
      }
      bindLiveTurns(id, turns.value)
    }
    syncSessionFromEvents(events)
  }

  /**
   * 续订签名：来源（内存快照 / 落库）+ 条数 + 末条 seq + 末条正文长度 + 参与者身份。
   *
   * <p>为什么把来源和身份也放进来：从「内存快照合并版」切到「纯落库版」时，
   * 条数 / 末 seq / 末正文长度往往一模一样；身份（错身份的 begin 行被正确身份替换）
   * 也可能在长度不变时变化。只比长度会让这两种变化被早退挡掉，
   * 页面就留在旧的 streaming / 错身份投影上。
   */
  function resumeSignatureOf(events: TrialEvent[], live: boolean): string {
    return `${live ? 'L' : 'P'}|${signOf(events)}`
  }

  /** 事件指纹：条数 + 末尾 seq + 末尾正文长度 + 参与者身份摘要（同一条事件会续写）。 */
  function signOf(events: TrialEvent[]) {
    if (!events.length) {
      return '0'
    }
    const identities = events
      .filter((item) => item.eventType === 'participant')
      .map(participantSignature)
      .join(',')
    const last = events[events.length - 1]
    const text = last.contentText || last.summary || ''
    return `${events.length}:${last.seq ?? 0}:${text.length}:${identities}`
  }

  /** 一条参与者事件的稳定摘要（id + depth + kind）：只能来自 begin 身份，不按名字猜。 */
  function participantSignature(item: TrialEvent): string {
    const raw = item.contentText || ''
    try {
      const payload = JSON.parse(raw) as { id?: string; depth?: number; kind?: string }
      return `${payload.id || ''}@${payload.depth ?? ''}/${payload.kind || ''}`
    } catch {
      // 半截 / 旧数据：退回原文，宁可多算一次也不漏掉身份变化
      return raw
    }
  }

  /** 用本页时间线补当前会话的轮次与预览（服务端要整轮结束才回写）。 */
  function syncSessionFromTurns(id: number, list: ChatTurn[]) {
    const current = session.value
    if (!current || current.id !== id || isTempSession(current)) {
      return
    }
    const asked = list.filter((turn) => turn.role === 'user').length
    const firstUser = list.find((turn) => turn.role === 'user')
    const text = (firstUser?.text || '').trim()
    const hasPreview = (current.lastMsgPreview || '').trim().length > 0
    const count = current.messageCount ?? 0
    if (asked <= count && (hasPreview || !text)) {
      return
    }
    session.value = {
      ...current,
      messageCount: Math.max(count, asked),
      lastMsgPreview: hasPreview ? current.lastMsgPreview : text.slice(0, 80)
    }
    patchKnown(id, {
      messageCount: session.value.messageCount,
      lastMsgPreview: session.value.lastMsgPreview
    })
  }

  /** 用已落库事件补当前会话的轮次与预览。 */
  function syncSessionFromEvents(events: TrialEvent[]) {
    const current = session.value
    if (!current || isTempSession(current)) {
      return
    }
    const asked = events.filter((item) => item.eventType === 'user').length
    const firstUser = events.find((item) => item.eventType === 'user')
    const text = (firstUser?.contentText || firstUser?.summary || '').trim()
    const hasPreview = (current.lastMsgPreview || '').trim().length > 0
    const count = current.messageCount ?? 0
    if (asked <= count && (hasPreview || !text)) {
      return
    }
    session.value = {
      ...current,
      messageCount: Math.max(count, asked),
      lastMsgPreview: hasPreview ? current.lastMsgPreview : text.slice(0, 80)
    }
    patchKnown(current.id, {
      messageCount: session.value.messageCount,
      lastMsgPreview: session.value.lastMsgPreview
    })
  }

  /**
   * 把当前会话标成刚刚更新，并按更新时间重排左栏。
   *
   * <p>只改这一条已有行的 updateTime，不给其它旧会话补数据。
   * 排序走 {@link sortSessionsByActivity}，不按某一条会话写死位置。
   *
   * @param id 刚被追问或刚创建的会话主键
   */
  function touchSessionActivity(id: number) {
    const stamp = formatLocalStamp(new Date())
    const index = history.value.findIndex((row) => row.id === id)
    if (index >= 0) {
      history.value[index] = {
        ...history.value[index],
        updateTime: stamp
      }
      history.value = sortSessionsByActivity(history.value)
    }
    if (session.value?.id === id) {
      session.value = {
        ...session.value,
        updateTime: stamp
      }
    }
    patchKnown(id, { updateTime: stamp })
    historyTopToken.value += 1
  }

  /**
   * 取两个会话时间里较晚的那个。缺一侧就用另一侧；都解析失败时回落左侧原文。
   *
   * @param left  服务端时间
   * @param right 本地时间
   * @return 较晚的时间字符串
   */
  function laterSessionTime(left?: string, right?: string): string | undefined {
    const leftMs = parseSessionTime(left)
    const rightMs = parseSessionTime(right)
    if (rightMs > leftMs) {
      return right
    }
    return left || right
  }

  /** 服务端行与本地已补齐的值合并：空标题不覆盖本地已显示的那条。 */
  function mergeSessionMeta(fresh: TrialSession, local?: TrialSession): TrialSession {
    if (!local || local.id !== fresh.id) {
      return fresh
    }
    return {
      ...fresh,
      messageCount: Math.max(fresh.messageCount ?? 0, local.messageCount ?? 0),
      lastMsgPreview: (fresh.lastMsgPreview || '').trim() || local.lastMsgPreview,
      sessionTitle: (fresh.sessionTitle || '').trim() || local.sessionTitle,
      titleSource: (fresh.sessionTitle || '').trim() ? fresh.titleSource : local.titleSource,
      // 追问后本地已写下更新时间；列表若先回到旧值，刚排到最上面的行会掉回去
      updateTime: laterSessionTime(fresh.updateTime, local.updateTime)
    }
  }

  /** 记下本地会话，供列表暂时看不到时补行。 */
  function rememberKnown(item?: TrialSession | null) {
    if (!item || isTempSession(item) || item.id < 0) {
      return
    }
    const next = new Map(knownSessions.value)
    next.set(item.id, item)
    knownSessions.value = next
  }

  /** 更新本地会话的展示元数据。 */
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

  /** 会话元数据兜底：列表还没回写时用它补齐状态与标题。 */
  async function attachSessionMeta(id: number) {
    try {
      const { data } = await getWorkbenchSession(id)
      if (data.data) {
        session.value = data.data
        rememberKnown(session.value)
      }
    } catch {
      // 取不到元数据不影响展示已落库的事件
    }
  }

  /**
   * 丢掉当前未提问的落库空壳（创建成功但首轮流式失败可能留下）。
   * 本地已有用户气泡、服务端已有轮次/预览、或本轮仍在跑 → 一律不删。
   */
  async function discardUnaskedCurrent() {
    const current = session.value
    if (!current || isTempSession(current)) {
      return
    }
    if (isTurnRunning(current.id) || resuming.value) {
      return
    }
    if (turns.value.some((turn) => turn.role === 'user')) {
      return
    }
    if ((current.messageCount ?? 0) > 0 || (current.lastMsgPreview || '').trim() || (current.sessionTitle || '').trim()) {
      return
    }
    try {
      await deleteWorkbenchSession(current.id)
    } catch {
      return
    }
    forgetTrialSession(current.id)
    clearSnapshot(current.id)
    dropLive(current.id)
    history.value = history.value.filter((row) => row.id !== current.id)
    historyLoadedRows.value = Math.max(0, historyLoadedRows.value - 1)
    historyTotal.value = Math.max(0, historyTotal.value - 1)
    const nextKnown = new Map(knownSessions.value)
    nextKnown.delete(current.id)
    knownSessions.value = nextKnown
  }

  /** 结束续订：停轮询、把仍挂在 streaming 的末尾轮落到终态并摘转圈；内容保留。 */
  function finishResume(settleAs: 'done' | 'error' = 'done') {
    const id = resumingId
    stopPolling()
    // 只停轮询不会改 turn.status；不在这里收口，投影会继续按整轮 streaming 给全员转圈
    settleResumeTail(settleAs)
    if (id != null) {
      finishLive(id)
    }
    detached.value = false
  }

  /**
   * 把末尾仍标着 streaming 的助手轮落到终态。
   *
   * <p>续订结束意味着这一轮不会再收到增量（已落库 / 已超时）。如果仍留着 streaming，
   * 所有没有终态帧的参与者会一直转；这里只改状态与阶段，不动已流出文字、块序和折叠状态。
   *
   * @param status 收口状态：正常结束 done，等待超时 error
   */
  function settleResumeTail(status: 'done' | 'error') {
    const list = [...turns.value]
    for (let i = list.length - 1; i >= 0; i -= 1) {
      const turn = list[i]
      if (turn.role !== 'assistant') {
        continue
      }
      if (turn.status === 'streaming') {
        list[i] = { ...turn, status, phase: status }
        turns.value = list
      }
      return
    }
  }

  /** 只停轮询，不动左栏转圈（发送接管时用）。 */
  function stopPolling() {
    if (pollTimer) {
      window.clearTimeout(pollTimer)
      pollTimer = undefined
    }
    pollToken += 1
    resumingId = undefined
    resumeSignature = ''
  }

  /** 主动中断续订（打开别的会话 / 切草稿 / 卸载）。 */
  function stopResume() {
    stopPolling()
    detached.value = false
  }

  /** 清空右栏，不触碰左栏。 */
  function resetConversation() {
    stopResume()
    stopTitleRefresh()
    session.value = undefined
    turns.value = []
    pageError.value = ''
    draftReady.value = false
    // 右栏已清空，不存在待取的正文
    sessionLoading.value = false
    childPending.value = null
  }

  /** 造一个只用于左栏展示的会话壳（草稿 / 列表暂时看不到的进行中会话）。 */
  function sessionStub(id: number, startTimeMs: number): TrialSession {
    const stamp = formatLocalStamp(new Date(startTimeMs || Date.now()))
    return {
      id,
      agentId: null,
      runMode: 'ROUTER',
      userId: 0,
      status: 'RUNNING',
      messageCount: 0,
      sessionTitle: '',
      lastMsgPreview: '',
      startTime: stamp,
      updateTime: stamp
    }
  }

  /** 是否前端临时草稿（负 id，未落库）。 */
  function isTempSession(item?: TrialSession | null) {
    return !!item && item.id === TEMP_SESSION_ID
  }

  /**
   * 该行是否显示「执行中」转圈。
   * 正向信号仍是本页 running 集合（多轮 RUNNING 不能让历史行全转）；
   * 终态再挡一层，重启收口后的取消会话不再转。
   */
  function isRowRunning(item: TrialSession) {
    return rowShowsSpinner(item.status, isTurnRunning(item.id), isTempSession(item))
  }

  /** 本地时间戳，与列表相对时间解析兼容。 */
  function formatLocalStamp(date: Date) {
    const pad = (n: number) => (n < 10 ? `0${n}` : `${n}`)
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
  }

  /** 左栏主标题：只认 session_title，空则「新对话」。 */
  function sessionTitle(item: TrialSession) {
    const value = (item.sessionTitle || '').trim()
    return value || '新对话'
  }

  /**
   * 左栏副标题：预览 + 相对时间。
   *
   * <p>0 轮次表示这条会话当前没有消息（新建未提问，或刚被「清空当前」清空）：
   * 后端重置轮次时不会清 `last_msg_preview` 列，若照旧展示，清空后列表看起来
   * 一字未变，甚至把已经删掉的正文继续当作「最后一条消息」。无消息时只给时间。
   */
  function sessionSubtitle(item: TrialSession) {
    const preview = (item.messageCount ?? 0) > 0 ? (item.lastMsgPreview || '').trim() : ''
    const time = formatRelativeTime(item.updateTime || item.startTime)
    return preview ? `${preview} · ${time}` : time
  }

  /** 行悬停提示：标题 + 完整预览（口径与副标题一致，无消息时不展示旧预览）。 */
  function sessionTooltip(item: TrialSession) {
    const preview = (item.messageCount ?? 0) > 0 ? (item.lastMsgPreview || '').trim() : ''
    const title = sessionTitle(item)
    return preview ? `${title}\n${preview}` : title
  }

  /** 定位计划所属的助手轮次（优先 planId，缺失时退到最后一个带计划块的轮）。 */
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

  /** 批准发出后立刻把本地时间线推成「执行中」。 */
  function beginApprovedRun(planId?: string) {
    const turn = findPlanTurn(planId)
    if (!turn) {
      return
    }
    advancePlanState(turn, planId, 'EXECUTING')
    turn.status = 'streaming'
    turn.phase = 'tool'
    turn.startTime = Date.now()
  }

  /** 批准失败时收回本地进行态。 */
  function endApprovedRun(planId?: string) {
    const turn = findPlanTurn(planId)
    if (!turn) {
      return
    }
    turn.status = 'done'
    turn.phase = 'done'
  }

  /** 只改计划卡状态，不碰进行态。 */
  function advancePlanStateFor(planId: string | undefined, state: string) {
    const turn = findPlanTurn(planId)
    if (turn) {
      advancePlanState(turn, planId, state)
    }
  }

  /** 清掉本地「待批准」标记，按钮必须立即消失。 */
  function clearPendingPlanFlag(planId?: string) {
    for (const turn of turns.value) {
      if (turn.planPending && (!planId || turn.planId === planId)) {
        turn.planPending = false
      }
    }
  }

  /**
   * 统一收错误文案；非 Error 时用兜底。
   * 硬核不可用（如无对话模型）再走工作台友好映射，不改后端错误码。
   */
  function messageOf(error: unknown, fallback: string) {
    const raw = error instanceof Error && error.message ? error.message : fallback
    return friendlyWorkbenchError(raw)
  }

  /**
   * 页签失活：停续订并中断在途 SSE。
   * 不调用 resetConversation，页签与已有消息都留着。
   */
  function pauseForPageLeave() {
    stopResume()
    streamAbort?.abort()
  }

  /**
   * 页签重新激活：本轮还没结束才拉一次事件并续订。
   * 已经结束或本来就空闲则直接返回，不清右栏。
   */
  async function resumeOpenTurn() {
    if (!pageActive.value || sending.value) {
      return
    }
    const current = session.value
    if (!current || isTempSession(current)) {
      return
    }
    const assistantStreaming = turns.value.some(
      (turn) => turn.role === 'assistant' && turn.status === 'streaming'
    )
    if (
      !shouldResumeAfterReturn({
        assistantStreaming,
        turnRunning: isTurnRunning(current.id)
      })
    ) {
      return
    }
    try {
      const { live, events } = await fetchResumeEvents(current.id)
      // 等待期间又切走，或用户已经发出新的一轮：这次结果作废
      if (!pageActive.value || sending.value || session.value?.id !== current.id) {
        return
      }
      // 已停止的一轮同样不续：内存快照可能还在收尾，但闭环说明已经落下
      if ((live && !stoppedClosure(events)) || shouldResume(current.id, events, live)) {
        // keepCurrent：第一拍不拍平本地气泡
        beginResume(current.id, events, true, live)
        return
      }
      // 离开期间服务端已经跑完：对齐终态，不再挂轮询
      if (events.length) {
        const rebuilt = foldNextMessageContentTurns(turnsFromEvents(events))
        /*
         * 回放没带上本轮提问（user 行落后）：不许用它覆盖本地，否则用户气泡会消失。
         * 这条只在「回放不比本地少提问」时才对齐，其余情况保留本地时间线。
         */
        const localAsks = turns.value.filter((turn) => turn.role === 'user').length
        const rebuiltAsks = rebuilt.filter((turn) => turn.role === 'user').length
        if (!localAsks || rebuiltAsks >= localAsks) {
          turns.value = mergeTurnsAfterRun(turns.value, rebuilt)
        }
      } else {
        for (const turn of turns.value) {
          if (turn.role === 'assistant' && turn.status === 'streaming') {
            turn.status = 'done'
            turn.phase = 'done'
          }
        }
      }
      finishLive(current.id)
    } catch {
      // 补取失败保留现有气泡，不起轮询，避免回来之后每 2 秒刷同一条错误
    }
  }

  // 对齐评测 onDeactivated / 工作流 pageActive：不在这里 immediate，避免首屏被当成「切回来」
  watch(pageActive, (active) => {
    if (!active) {
      pauseForPageLeave()
      return
    }
    void resumeOpenTurn()
  })

  onBeforeUnmount(() => {
    stopResume()
    stopTitleRefresh()
    // 作废在途列表请求：令牌一变，迟到的响应不再回写已卸载的列表
    historyToken += 1
  })

  return {
    config,
    configLoading,
    ready,
    reason,
    schemeName,
    session,
    turns,
    sending,
    resuming,
    detached,
    childPending,
    childDeciding,
    approving,
    pageError,
    canSend,
    blockedHint,
    threadLoading,
    title,
    historyGroups,
    historyRevealToken,
    historyTopToken,
    historyLoading,
    historyHasMore,
    historyLoadingMore,
    traceSessionId,
    routeName,
    currentRouteKey,
    routeInvalid,
    routeCandidates,
    atRouteCandidates,
    routeSwitching,
    pendingForceRoute,
    canPickRoute,
    showRouteChip,
    canSwitchRoute,
    canStopRun,
    waitingReply,
    cardRunning,
    draftToken,
    init,
    newSession,
    openHistory,
    loadMoreHistory,
    send,
    stopRun,
    chooseOption,
    switchRoute,
    pickRoute,
    clearPendingRoute,
    clearCurrent,
    onSessionCommand,
    approvePlan,
    rejectPlan,
    decideChildPlan,
    isTempSession,
    isRowRunning,
    sessionTitle,
    sessionSubtitle,
    sessionTooltip
  }
}
