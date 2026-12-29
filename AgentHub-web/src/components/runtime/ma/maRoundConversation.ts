/**
 * 方案本轮计划 → 对话消息投影。所属域：runtime（前端展示）。
 *
 * <p>职责：把「一轮助手块 + 本轮计划」归纳成一条有主有子的对话：
 * - 方案身份（方案头只写自己的本名，不再承载入口来源）；
 * - 名单（计划成员，按顺序）与当前光标，供方案头下面那行轻量进度原位更新；
 * - 各成员自己的署名消息（思考 / 工具 / 正文 / 附件 / 选项）；
 * - 相邻成员之间由方案主署名的短交接；
 * - 新两路计划额外把方案段拆成「主轴开场 → 各线路块 → 主轴停等 / 收口」：
 *   成员卡与同一路内部的机械交接进各自线路，方案主的开场、跨路交接、
 *   整轮停等 / 失败 / 收口留在主轴。
 *
 * <p>入口分发段不在这里：从智能网关发出时，入口卡由 `maEntrySegment.ts` 独立投影，
 * 与方案段在同一行按段组合，互不遮蔽。
 *
 * <p>关键约束：
 * - 纯函数、零组件依赖，node:test 可直接跑；
 * - 只读 {@link ChatTurn.blocks} 与 {@link TrialPlanView}，不改名单生成、续跑 trace 合并与路由判定；
 * - 对话里不出现路由 / 命中 / 派发卡片：route 块只用来认当前是谁在说话，正文不进消息；
 * - 交接文案由「上一位职责 + 下一成员名 + 用户所选那项」机械拼出，不为此再调模型；
 * - 同一成员被闸门打回后会第二次上场：按补课 / 复检的机械路由行切出新的访次，消息与卡片 key
 *   都带访次后缀，直播与回放读到同一份块就得到同一条交回链；进度行仍是一人一行，不新增步骤。
 * - 直播与回放读同一份块，刷新后顺序、署名、回执位置不变。
 * - 本轮计划成功收口时，末尾多一张方案署名卡：正文是平台拼好的结论与检查，
 *   下方清单只引用已有文件块的下载地址，不把文件从成员卡上挪走。
 */
import type { AssistantBlock, ChatTurn, TrialChoiceView, TrialFileView, TrialPlanView } from '@/types/runtime'
import type { ProcessStep } from '../trialMessages.ts'
import { simpleProcessSteps } from '../trialMessages.ts'
import type { ParticipantCard } from '@/components/runtime/workbench/workbenchParticipantFeed'
import type { ExpertLookView } from '@/components/runtime/workbench/workbenchThinkTimeline'
import { resolveFallbackRobotAvatar } from '../../../constants/agentLooks.ts'
import { planLanesOf } from '../planLanes.ts'
import { entryIsOwnScheme } from './maEntryIdentity.ts'
import {
  isChildDispatchLine,
  isMainJudgmentLine,
  isMemberHandoffLine,
  isReworkHandoffLine,
  reworkHandoffTargetOf
} from '../workbench/workbenchRouteText.ts'

/**
 * 方案段里的一条线路块。
 *
 * <p>只在新计划（dependencyDispatch）且确实拆出两条以上线路时出现；旧会话 / 单线方案
 * 不生成线路段，中栏结构与改前完全一致。
 */
export interface MaRoundLane {
  /** 线路下标，从 0 开始 */
  index: number
  /** 块标题，如「线路 1」 */
  label: string
}

/**
 * 方案段内部的一段渲染区：主轴段或线路块。
 *
 * <p>线路块带 {@link lane} 时渲染块标题 + 固定高度、块内滚动的消息区；主轴段不带，
 * 直接按顺序铺消息。两种段都引用同一份 {@link MaRoundMessage} 对象，不是第二套数据源，
 * 也不是两路各跑一个渲染循环。
 */
export interface MaRoundSection {
  /** 稳定渲染 key */
  key: string
  /** 线路块信息；主轴段为空 */
  lane?: MaRoundLane
  /** 这一段包含的消息（仍按事件发生顺序） */
  messages: MaRoundMessage[]
}

/** 进度行的一步：完成打勾、当前高亮、未开始置灰 */
export interface MaRoundProgressStep {
  /** 与计划步骤序号对齐，从 1 开始 */
  seq: number
  /** 成员展示名（计划锁定的那份） */
  title: string
  /** 展示状态；error 只用于当前步失败 */
  state: 'done' | 'current' | 'pending' | 'error'
}

/** 一条署名消息：成员本人，或方案主的短交接 */
export interface MaRoundMessage {
  /** 稳定 key：同一成员 / 同一对相邻成员在刷新后不重建 DOM */
  key: string
  /**
   * member＝子 Agent 自己发言；handoff＝方案主交接（开场 / 相邻成员 / 主纠错）。
   *
   * <p>方案头只负责方案身份、名单进度与开场交接；入口是谁、把话交给本方案这件事，
   * 由同一行上面的入口分发段单独表达，不再写成方案头上的来源角标。
   */
  kind: 'member' | 'handoff' | 'user'
  /** 展示名（写进卡片顶行，同时是署名） */
  title: string
  /**
   * 这条消息自己是否仍在流式输出。
   *
   * <p>为什么按消息算：成员按计划顺序上场，上一位已经收口时，它的思考应折叠、
   * 正文仍保持四行（展开全文才看全文），不陪着后面仍在跑的实现者继续跟滚。
   * 方案主短交接恒为 false。组件据此决定交给参与者卡的轮次状态，直播与回放读同一份标记。
   */
  streaming: boolean
  /** 卡片数据；直接交给共享的参与者卡组件渲染四块 */
  card: ParticipantCard
  /**
   * 这一位自己的选项。
   *
   * <p>只挂在询问者这条消息上；已答复时 choice.reply 有值、options 为空，
   * 在同一个位置画「问句 + 您的选择」，不会跑到后面实现代码的最底部。
   */
  choice?: TrialChoiceView
  /**
   * 是不是「方案头」那一条（开场交接）。
   *
   * <p>只有它为真时才把名单进度挂在卡片名字下面；相邻交接、主纠错、成员卡都不挂。
   * 用显式标记而不是「第一条 + handoff」的推断：入口段也复用同一套渲染，
   * 用位置推断会把进度画到入口卡上。
   */
  head?: boolean
  /**
   * 收口卡下面的产物清单。只挂在方案收口那一条上。
   *
   * <p>每一项都指向成员卡上已经有的文件块：下载地址从那一块抄来，
   * 不把文件放进这张卡的 {@code card.files}，避免成员卡上的文件被挪走或画成两张文件卡。
   */
  artifacts?: MaRoundArtifact[]
  /**
   * 补人提议下面那一小行：模型这次重新给出的执行计划。
   *
   * <p>只挂在方案主的补人提议短句那一条上，跟随提议一起出现；不挂在方案头卡片上，
   * 避免开场方案卡叠出第二条规划条。顺序来自后端 {@code plan.replannedRoute}，
   * 前端只展示，不在这里改顺序，也不改已有步骤状态。
   */
  replannedProgress?: MaRoundProgressStep[]
  /**
   * 这条消息是不是动态补人的提议短句（后端参与者 id 固定带 {@code -add-propose-}）。
   *
   * <p>只在投影内部用来把 {@link #replannedProgress} 挂到最新一条提议上；
   * 组件不读它，也不据此改文案。</p>
   */
  addProposal?: boolean
  /**
   * 收口正文按句拆开后的展示行。成员结论与检查句（含完整原因）都放在 {@code text} 里，
   * 投影层不再二次截断，也不把整句折进「展开全文」。
   */
  closingLines?: ClosingDisplayLine[]
  /**
   * 收口正文的线路分组（新收口才有；旧扁平 {@code text} 只有一段不带标题的平铺）。
   *
   * <p>真两路时按「线路 1 → 线路 2」分组，组内是该路依赖顺序；单线 / 旧计划 /
   * 达不到中栏门槛的扇出只有一段不带标题的 {@code label}。每组引用 {@link closingLines}
   * 里的同一批行对象，不是第二份正文。
   */
  closingLanes?: ClosingLaneView[]
  /**
   * 模型综述成功时的综述正文；只在同一张收口卡上展示，空串 / 缺省不渲染。
   *
   * <p>有它时这张卡不再渲染 {@link closingLines} / {@link closingLanes} 的平台拼接，
   * 顺序固定为「模型思考 → 综述正文 → 产物」；历史轮次、开关关闭或模型不可用时没有这一块。
   */
  modelSummary?: string
  /**
   * 本次综述调用自己的思考；与 {@link modelSummary} 同生同灭。
   *
   * <p>它进共享参与者卡的思考折叠（与成员卡同一套），放在综述正文上面；
   * 没有思考文本时缺省，不画空折叠。它不是成员的思考，也不曾被喂给综述模型。
   */
  modelThinking?: string
  /**
   * 这条机械交接应落进哪条线路块（仅新两路计划、且交接前后两位在同一路时有值）。
   *
   * <p>有值时进对应线路块，夹在该路成员卡之间；跨路交接、开场、整轮停等 / 失败 / 收口
   * 不写这个字段，继续留在方案段主轴。它只决定展示分桶，不是第二套事件坐标。
   */
  laneIndex?: number
  /**
   * 补上的用户消息正文。只在 {@code kind==='user'} 时有值。
   *
   * <p>画在第一句「下一条」回执后面，不另起方案轮。
   */
  userText?: string
  /** 补上的用户消息附图；没有时缺省 */
  userImages?: string[]
  /** 补上的用户消息附件；没有时缺省 */
  userAttachments?: ChatTurn['attachments']
}

/**
 * 收口清单里的一份产物。下载地址来自同轮已有的文件块，不是新存的一份文件。
 */
export interface MaRoundArtifact {
  /** 相对工作区的文件名 */
  fileName: string
  /** 字节数 */
  size: number
  /** 写出者 id，用来对上成员卡上的文件块 */
  participantId: string
  /** 写出者展示名 */
  producer: string
  /** 与成员文件卡相同的下载地址；对不上时为空，按钮不可点 */
  downloadUrl: string
}

/** 一轮计划的对话投影 */
export interface MaRoundConversation {
  /** 本轮计划主键；进度行据此判断是否同一份计划（计划还没到时用直播轮 key 兜底） */
  planId: string
  /** 方案主展示名；用于短交接署名 */
  mainName: string
  /**
   * 第一轮规划条：只含开跑时的计划成员，原位更新；计划还没到时为空。
   *
   * <p>动态补上的人不画进这一条，避免第一轮顺序被改写；补人后的展示顺序挂在
   * 提议短句那条消息的 {@link MaRoundMessage#replannedProgress} 上。
   */
  progress: MaRoundProgressStep[]
  /** 按时间顺序排列的署名消息（含方案主短交接） */
  messages: MaRoundMessage[]
  /**
   * 是否「新计划且真有并行支路」。
   *
   * <p>为 true 时中栏方案段按线路成块：成员卡与同路交接按 dependsOn 落进各自线路块，
   * 开场 / 跨路交接 / 整轮停等 / 收口留在主轴；false / 缺省表示走原来的单条时间线。
   * 一条先后链、dependsOn 没写全的假多路、单 Agent、工作流、单线方案与旧会话回放
   * 都拿不到这个标记，中栏与改前一致。
   */
  parallel?: boolean
  /**
   * 方案段内部的渲染分段（主轴 / 各条线路）。
   *
   * <p>门槛通过时：开场主轴段 → 线路 1 块 → 线路 2 块 → 跨路交接 / 停等 / 收口主轴段；
   * 其它情况只有一段主轴。各段引用 {@link messages} 里的同一批消息对象，
   * 直播与回放读同一份匹配结果，不是第二套事件流。
   */
  sections?: MaRoundSection[]
}

/** 构造投影的入参 */
export interface MaRoundConversationInput {
  /** 本轮助手消息；没有时不做投影 */
  turn?: ChatTurn
  /**
   * 本轮计划；可空。
   *
   * <p>直播里方案身份帧先于计划帧到达：这一段还没有第一位成员，也就没有开场交接句；
   * 此时先不产出方案主卡（避免空白卡），计划一到再原位补进度行与成员卡。
   */
  plan?: TrialPlanView
  /** 按名称解析参与者形象；缺省走固定机器人兜底 */
  lookOf?: (name: string) => ExpertLookView
  /** 调用方已知的方案主名（可选）；投影仍会先从块里找 */
  mainName?: string
  /**
   * 调用方已知「这一轮一定是方案轮」（方案运行页以 maId 为根）。
   *
   * <p>为什么需要：虚拟根方案不会出现 {@code participantKind=scheme} 的身份块，
   * 计划帧又要等判路由跑完才到。若只按块 / 计划判准入，开跑后到计划到达前
   * 会短暂回落到旧的路由协作卡，正是要避免的「先闪旧卡再切新样式」。
   * 置真后只放宽「是不是方案轮」这一道准入，不伪造名单：
   * 入口名与计划都还没有时仍返回 undefined，由调用方保持空白。
   */
  expectScheme?: boolean
}

/** 单个成员的收集桶；只为投影临时使用，不参与落库 */
interface MemberBucket {
  /** 计划步骤序号（从 1 开始） */
  seq: number
  /** 计划锁定的展示名 */
  title: string
  /** 第几次上场：1＝首次，补课 / 复检为 2、3… */
  visit: number
  /** 本访次开始时的机械路由行（补课 / 复检）；普通访次可空 */
  routeText?: string
  /**
   * 二次上场时把活交回来的那一位（同路最近一次上场的成员）。
   *
   * <p>不能拿「投影里的上一条消息」当交棒方：直播两路并行时，另一路的成员块
   * 可能刚好插在交回句之前，那样就会把这一路的打回判成跨路交接、甩到主轴尾。
   */
  cameFrom?: string
  /** 该成员是否为闸门角色（WORK / GATE） */
  gate: boolean
  /** 参与者身份 id（有就带上，便于缓存与排查） */
  participantId?: string
  /** 该成员自己的过程块（reasoning / tool），保持事件顺序 */
  processBlocks: AssistantBlock[]
  /** 该成员的正文分段，按到达顺序 */
  answers: string[]
  /** 收口后的一句话；没有则收口后仍按正文展示 */
  conclusion?: string
  /** 该成员的产物；同名文件只留最新一份 */
  files: TrialFileView[]
  /**
   * 该成员这一访次里先后出现的全部询问，按发生顺序（含已答复回执）。
   *
   * <p>同一访次里可能问不止一次：每次都留在它发生的位置，前面选过的回执
   * 不能被后一次询问顶掉。只保留最后一个 {@link choice} 供「当前还在等哪张」使用。
   */
  choices?: TrialChoiceView[]
  /** 该成员最近一次询问；没有询问时为空 */
  choice?: TrialChoiceView
  /** 该成员的失败说明 */
  errors: string[]
  /** 是否已经上场（身份行 / 过程 / 正文 / 选项任一到达） */
  started: boolean
  /** 该参与者的终态；缺省表示还没收到终态帧 */
  closed?: 'done' | 'failed' | 'aborted'
}

/**
 * 动态补人提议短句的键标记。
 *
 * <p>后端生成提议短句时固定用它（`…-add-propose-<版本>`），确认卡与重排路线小行
 * 都要回到这条短句下。回放里这张卡可能借到父方案身份，按参与者 id 与参与者类型
 * 都认不出它，只能认短句自己的键；它不是某一轮的 seq，对每一轮都成立。
 */
const ADD_PROPOSE_KEY = '-add-propose-'

/**
 * 方案主「主及时纠错」的一条短交接。
 *
 * <p>它不是成员访次：不占计划步骤、不进进度行，只是方案主在成员交卷后署的一句话。
 * 判定模型的思考挂在这条消息下面；开关关闭时根本不会出现这种块。
 */
interface MainNoteEvent {
  /** 紧跟在哪位成员之后；成员块丢失时为空，由渲染兜底追加到末尾 */
  anchor?: MemberBucket
  /** 短交接句（「存在严重偏离，交回…」/「无严重偏离，交给…」） */
  text: string
  /**
   * 判定给出的那句原因（严重偏离时随短句一起下发）。
   *
   * <p>它直接显示在短句下面，不属于「思考与工具执行过程」折叠；
   * 模型没给原因时为空，不补平台说明句。
   */
  reason?: string
  /** 判定模型的过程块（reasoning / tool），按到达顺序 */
  blocks: AssistantBlock[]
  /** 该条交接的参与者 id：只收同一 id 的思考，避免串到别的交接 */
  participantId: string
  /**
   * 这条短句是否真的把这位成员的下一次内容登记成了新访次。
   *
   * <p>只有「存在严重偏离，交回 X」「仍有严重偏离，请 X 再补一轮」这一侧会置真：
   * 它点名的就是刚交卷的这位，交回之后的内容属于同一个人的下一版。
   * 置真后落点固定在交回前那一版，不能再按「短句晚到、被锚到返工访次」退回更早一版，
   * 否则短句和它的新卡会一起挪到上一版前面。
   */
  splitVisit?: boolean
  /**
   * 挂在这条短句下面的平台停等选项卡。
   *
   * <p>目前只有「动态补人确认卡」走这里：方案主先说明准备补谁、给出这一版名单，
   * 紧接着问「补上并继续 / 不补」。它不是成员访次，确认前新人也没上场，
   * 所以卡片只能跟在这条短句后面，不能塞进上一位交卷成员的卡里。
   */
  choice?: TrialChoiceView
}

/**
 * 固定机器人形象：未配置头像时与对话页其它参与者同一套兜底。
 *
 * @param name 参与者展示名
 * @return 可直接交给参与者卡的头像视图
 */
function fallbackLook(name: string): ExpertLookView {
  const view = resolveFallbackRobotAvatar(name)
  return {
    initial: view.initial,
    iconSrc: view.imgSrc || undefined,
    art: view.art,
    color: view.background,
    initialColor: view.initialColor,
    custom: view.isCustom
  }
}

/**
 * 从路由行文案里认子 Agent 名，作为没有 participantName 的历史数据兜底。
 *
 * <p>只认明确的派工前缀；判路由总控、跳过行一律不认，避免把方案外壳当成员。
 *
 * @param raw 路由块正文
 * @return 成员名；不是子路由行时为空串
 */
function memberNameOfRoute(raw: string): string {
  const text = (raw || '').trim()
  if (!text) {
    return ''
  }
  if (text.startsWith('路由到')) {
    const rest = text.slice('路由到'.length).trim()
    return (rest.split(/[（，,]/)[0] || '').replace(/[，,。；;·\s]+$/g, '').trim()
  }
  // 「本轮计划 n/m · X」「动态补人 n/m · X」都是按依赖派工的成员上场行，与固定模板同形状
  const matched = /^(?:竞争选优|固定并行|固定串行|路由后串行|本轮计划|动态补人)\s*\d*(?:\s*\/\s*\d+)?\s*·\s*([^（·，,]+)/.exec(text)
  return matched ? (matched[1] || '').replace(/[，,。；;·\s]+$/g, '').trim() : ''
}

/**
 * 从补课 / 复检路由行里认领被交回的成员。
 *
 * <p>不按「路由到」认人：这两句是方案主的口语交接，命中的是计划里最长的那个成员名，
 * 避免「游戏实现」与「游戏实现检查」这类前缀相同的名字互相抢占。
 *
 * @param raw    路由块正文
 * @param titles 计划成员名（保持计划顺序）
 * @return 被交回的成员名；普通路由行返回空串
 */
function gateHandoffTargetOf(raw: string, titles: string[]): string {
  // 与回放层共用同一套「机械交接行」口径，避免中栏和调试页各认一套文案
  return reworkHandoffTargetOf(raw, titles)
}

/** 角色口径，不是展示名。标题和交接句都不能拿它当这个人的名字 */
const COORDINATOR_ROLE_WORD = '方案主'

/**
 * 丢掉角色词，只留可以写进标题的本名。
 *
 * @param raw 参与者名或调用方传入的名字
 * @return 本名；空或就是角色词时返回空串
 */
function displayNameOf(raw: string): string {
  const name = (raw || '').trim()
  return name && name !== COORDINATOR_ROLE_WORD ? name : ''
}

/**
 * 协调人展示名：优先方案身份块上的 Agent 名，其次主交接块上的同一份名字，
 * 再次是「路由到 X」里不是名单成员的方案外壳名。
 *
 * <p>「方案主」只是角色口径。标题旁边的标签才写「方案」，这里不拿角色词充展示名。
 *
 * @param blocks 本轮助手块
 * @param memberTitles 计划成员名（用于排除被误认成外壳的真专家）
 * @return 协调人本名；找不到时返回空串，调用方不再补角色词
 */
function schemeMainNameOf(blocks: AssistantBlock[], memberTitles: Set<string>): string {
  for (const block of blocks) {
    const kind = block.participantKind || ''
    if (kind !== 'scheme' && kind !== 'scheme-main') {
      continue
    }
    const name = displayNameOf(block.participantName || '')
    if (name) {
      return name
    }
  }
  for (const block of blocks) {
    if (block.kind !== 'route') {
      continue
    }
    const text = (block.text || '').trim()
    if (!text.startsWith('路由到')) {
      continue
    }
    const name = displayNameOf(memberNameOfRoute(text))
    if (name && !memberTitles.has(name)) {
      return name
    }
  }
  return ''
}

/**
 * 计划成员标题列表：members 优先，旧计划只有 steps 时用 steps 标题兜底。
 *
 * @param plan 本轮计划
 * @return 去重后的成员标题（保持计划顺序）
 */
function memberTitlesOf(plan: TrialPlanView): string[] {
  const titles: string[] = []
  const seen = new Set<string>()
  for (const member of plan.members || []) {
    const title = (member.title || '').trim()
    if (title && !seen.has(title)) {
      seen.add(title)
      titles.push(title)
    }
  }
  if (titles.length) {
    return titles
  }
  for (const step of plan.steps || []) {
    const title = (step.title || '').trim()
    if (title && !seen.has(title)) {
      seen.add(title)
      titles.push(title)
    }
  }
  return titles
}

/** 新两路计划的线路元数据；旧计划 / 单线方案为 undefined。 */
interface MaLanePlanMeta {
  /** 线路块（按下标顺序） */
  lanes: MaRoundLane[]
  /** 成员展示名 → 所在线路 */
  byTitle: Map<string, MaRoundLane>
}

/**
 * 算出新两路计划的线路元数据。
 *
 * <p>门槛分两步写死：
 * <ol>
 *   <li>{@code dependencyDispatch === true}：这是按 dependsOn 派工的新计划，旧计划不补分块；</li>
 *   <li>{@link planLanesOf} 拆出两条以上「真正的并行支路」：至少两条线各自带后续成员。
 *       一条先后链、或 dependsOn 没写全的假多路在那里已经收成一段主轴，这里拿不到多路。</li>
 * </ol>
 *
 * <p>{@code dependencyDispatch === true} 只说明计划按依赖派工，不等于中栏一定分块：
 * 实际是一位接一位上场时必须仍是一段主轴。计划卡读同一个函数，两边结论一致。
 *
 * @param plan 本轮计划
 * @return 线路元数据；不满足门槛时 undefined
 */
function laneMetaOf(plan: TrialPlanView): MaLanePlanMeta | undefined {
  // 旧计划 / 旧会话不补分块，仍按当时记录回放
  if (plan.dependencyDispatch !== true) {
    return undefined
  }
  // 已由 planLanesOf 收过「假多路」：这里拿到的 ≥2 路一定各自带后续成员
  const lanes = planLanesOf(plan)
  if (lanes.length < 2) {
    return undefined
  }
  const marks: MaRoundLane[] = lanes.map((lane) => ({
    index: lane.index,
    label: `线路 ${lane.index + 1}`
  }))
  const byTitle = new Map<string, MaRoundLane>()
  for (const lane of lanes) {
    const mark = marks[lane.index]
    for (const step of lane.steps) {
      // 消息标题在投影里已经 trim 过，这里用同一口径对齐，避免首尾空格让成员掉出线路块
      const title = (step.title || '').trim()
      if (title) {
        byTitle.set(title, mark)
      }
    }
  }
  return { lanes: marks, byTitle }
}

/**
 * 一句机械交接该落进哪条线路：只有交棒双方在同一路时才给线路下标。
 *
 * <p>判断依据是「两位成员在计划线路里的归属」，不是「是不是第一次上场」，
 * 也不是文案里有没有「打回 / 复检」几个字：首次按 dependsOn 的交接、闸门打回、
 * 修复后再交复检，只要前后两位同路，就都进这一路的框。跨路交接返回 undefined，
 * 仍留方案段主轴——不能把一路的交接塞进另一路。
 *
 * @param meta      线路元数据；单线 / 旧计划为 undefined
 * @param fromTitle 交棒方成员名
 * @param toTitle   接棒方成员名
 * @return 双方共同所在线路下标；不同路或认不出时 undefined
 */
function sameLaneOfHandoff(
  meta: MaLanePlanMeta | undefined,
  fromTitle: string,
  toTitle: string
): number | undefined {
  if (!meta) {
    return undefined
  }
  const from = meta.byTitle.get((fromTitle || '').trim())?.index
  const to = meta.byTitle.get((toTitle || '').trim())?.index
  return from !== undefined && from === to ? from : undefined
}

/**
 * 把方案段消息排成「主轴开场 → 各线路块 → 主轴跨路交接 / 收口」。
 *
 * <p>成员卡按计划 dependsOn 算出的线路落进对应块；同一路内部的机械交接也跟着进那一路，
 * 不再掉到框外把两路交棒挤在主轴。跨路交接、方案主开场、主及时纠错、整轮停等 / 失败
 * 与收口仍留主轴。
 * 分组只重排展示，不复制卡片、不另造事件：所有段引用同一批消息对象。
 *
 * @param messages 已过滤掉空交接的消息列表（事件顺序）
 * @param meta     线路元数据；不满足门槛时 undefined
 * @return 渲染段；不满足门槛时只有一段主轴
 */
function sectionsOf(messages: MaRoundMessage[], meta: MaLanePlanMeta | undefined): MaRoundSection[] {
  if (!meta) {
    return [{ key: 'ma-axis', messages }]
  }
  const sections: MaRoundSection[] = []
  /** 真正存在的线路下标；只把落在这些线路上的交接从主轴摘走，脏下标仍兜底留主轴 */
  const laneIndexes = new Set(meta.lanes.map((lane) => lane.index))
  // 开场是方案主在主轴上的第一句；线路块从它下面开始
  const opening = messages.filter((message) => message.head === true)
  if (opening.length) {
    sections.push({ key: 'ma-axis-open', messages: opening })
  }
  // 线路块按线路顺序上下排；即使这一路还没有人上场，也保留空块表示它尚未派出
  for (const lane of meta.lanes) {
    sections.push({
      key: `ma-lane-${lane.index}`,
      lane,
      messages: messages.filter((message) => {
        if (message.kind === 'member') {
          return meta.byTitle.get(message.title)?.index === lane.index
        }
        // 同一路的前后两位之间的机械交接夹在这一路里；跨路交接没有 laneIndex
        return (message.kind === 'handoff' && message.laneIndex === lane.index)
          || (message.kind === 'user' && message.laneIndex === lane.index)
      })
    })
  }
  /*
   * 主轴尾部：跨路交接、主及时纠错、整轮停等 / 失败、收口都留在这里。
   * 认不出线路的成员（脏数据）也兜底放主轴，绝不丢消息。
   */
  const tail = messages.filter((message) => message.head !== true
    && !(message.kind === 'handoff' && message.laneIndex !== undefined
      && laneIndexes.has(message.laneIndex))
    && (message.kind !== 'member' || !meta.byTitle.has(message.title))
    && !(message.kind === 'user' && message.laneIndex !== undefined
      && laneIndexes.has(message.laneIndex)))
  if (tail.length) {
    sections.push({ key: 'ma-axis-tail', messages: tail })
  }
  return sections
}

/**
 * 读取成员最近一次 STEP 状态。
 *
 * <p>并行派工后计划光标只能指向最后开跑的一位，不能再用它判断别的成员是否在跑；
 * 前端按 STEP 事件合并出的 stepStates 才是每位成员自己的状态源。
 *
 * @param plan  本轮计划
 * @param title 成员展示名
 * @return RUNNING / DONE / FAILED / RETRYING；旧计划或事件缺失时 undefined
 */
function memberStateOf(plan: TrialPlanView, title: string): string | undefined {
  // 旧计划当时按一条队记录：仍用原光标判断，不能拿今天合并出的 stepStates 改写历史
  if (plan.dependencyDispatch !== true) {
    return undefined
  }
  const member = (plan.members || []).find((item) => (item.title || '').trim() === title)
  if (!member) {
    return undefined
  }
  return plan.stepStates?.[member.key]
}

/**
 * 某位成员的直接前置成员名。
 *
 * <p>只取 dependsOn 里的直接前置，不把整段历史都写成交接对象：
 * 游戏实现只等玩法设计，不能因为文稿起草更早完成就把交接说成「文稿起草已完成，交给游戏实现」。
 *
 * @param plan  本轮计划
 * @param title 成员展示名
 * @return 直接前置成员名；空数组表示可以立即开跑
 */
function dependencyTitlesOf(plan: TrialPlanView, title: string): string[] {
  const members = plan.members || []
  const member = members.find((item) => (item.title || '').trim() === title)
  if (!member) {
    return []
  }
  const titleByKey = new Map(members.map((item) => [item.key, (item.title || '').trim()]))
  return (member.dependsOn || [])
    .map((key) => titleByKey.get(key) || '')
    .filter((item) => !!item)
}

/**
 * 成员展示状态：终态帧优先，其次成员 STEP 状态 / 计划光标；整轮已结束按完成处理。
 *
 * @param bucket 成员收集桶
 * @param plan   本轮计划
 * @param turn   本轮助手消息
 * @return 卡片状态
 */
function memberStatusOf(
  bucket: MemberBucket,
  plan: TrialPlanView,
  turn: ChatTurn
): 'running' | 'done' | 'error' | 'cancelled' {
  /*
   * 本轮已经收口（status 不再是 streaming）时，任何成员都不能再算进行中。
   * 计划光标可能因为失败 / 超时没来得及发出新的 plan 帧而留在 RUNNING，
   * 只看光标会让头像一直转，而输入框早已可发下一条——两处运行态必须同源。
   */
  const roundOver = turn.status !== 'streaming'
  if (bucket.closed === 'failed') {
    return 'error'
  }
  if (bucket.closed === 'aborted') {
    return 'cancelled'
  }
  if (bucket.closed === 'done') {
    return 'done'
  }
  /*
   * 成员自己的 STEP 状态优先于整轮光标：两路并行时 A 在跑、B 已完成，
   * 光标只可能停在最后开跑的一位身上，拿光标比步骤号会把另一路误画成未开始。
   */
  const stepState = memberStateOf(plan, bucket.title)
  if (stepState === 'DONE') {
    return 'done'
  }
  if (stepState === 'FAILED') {
    return 'error'
  }
  if (stepState === 'RUNNING' || stepState === 'RETRYING') {
    return roundOver ? (turn.status === 'error' ? 'error' : 'done') : 'running'
  }
  /*
   * 并行新计划不再用单线 cursor 推断成员状态：cursor 只指向最后开跑的一位，
   * 拿 cursor.stepIndex > seq 判完成，会把尚未派工、也没有 STEP 的成员提前标成已完成。
   * 这里只认该成员自己的 STEP 状态与收集桶是否已上场；没有状态就按「等待」处理。
   */
  if (plan.dependencyDispatch === true) {
    return roundOver ? (turn.status === 'error' ? 'error' : 'done') : 'running'
  }
  const cursor = plan.cursor
  if (cursor) {
    if (cursor.stepIndex > bucket.seq) {
      return 'done'
    }
    if (cursor.stepIndex === bucket.seq) {
      if (cursor.state === 'FAILED') {
        return 'error'
      }
      // 用户中断：光标停在当前步，但该步不能再算「执行中」，头像必须停转
      if (cursor.state === 'CANCELLED') {
        return 'cancelled'
      }
      if (cursor.state === 'DONE') {
        return 'done'
      }
      if (cursor.state !== 'PENDING') {
        return roundOver ? (turn.status === 'error' ? 'error' : 'done') : 'running'
      }
    }
  }
  if (plan.state === 'DONE') {
    return 'done'
  }
  // 整轮失败 / 被中断：计划已收成终态，未上场成员也不能再按「进行中」转圈
  if (plan.state === 'FAILED') {
    return 'error'
  }
  if (plan.state === 'CANCELLED') {
    return 'done'
  }
  return turn.status === 'streaming' ? 'running' : 'done'
}

/**
 * 该成员这一步是否已经上场（用来决定有没有一条署名消息）。
 *
 * @param bucket 成员收集桶
 * @param plan   本轮计划
 * @return true 表示应该有消息
 */
function memberStarted(bucket: MemberBucket, plan: TrialPlanView): boolean {
  if (bucket.started || bucket.closed) {
    return true
  }
  // 并行时成员可能先被派工、光标还没落到它身上；STEP 状态到了就应当有署名消息
  if (memberStateOf(plan, bucket.title)) {
    return true
  }
  /*
   * 并行新计划只认「这位自己有没有开始」：桶里有内容，或它自己的 STEP 已到。
   * 不再读 plan.state === DONE / cursor.stepIndex，否则尚未派工的检查会被提前造成员卡，
   * 并顺带生出一条「实现已完成，交给检查」的幽灵交接。
   */
  if (plan.dependencyDispatch === true) {
    return false
  }
  if (plan.state === 'DONE') {
    return true
  }
  const cursor = plan.cursor
  return !!cursor && (cursor.stepIndex > bucket.seq
    || (cursor.stepIndex === bucket.seq && cursor.state !== 'PENDING'))
}

/**
 * 该访次是否已经留下过可见内容。
 *
 * <p>用来防止回放的 begin 占位行与紧随其后的补课路由行各切一次访次：
 * 只有「上一访次已经有内容」时才允许因为交回行另起一条消息。
 *
 * @param bucket 成员收集桶
 * @return true 表示有过过程 / 正文 / 选项 / 失败说明 / 终态
 */
function hasContent(bucket: MemberBucket | undefined): boolean {
  if (!bucket) {
    return false
  }
  return bucket.started && (bucket.answers.length > 0 || bucket.processBlocks.length > 0
    || bucket.files.length > 0 || !!bucket.choice || (bucket.choices?.length || 0) > 0
    || bucket.errors.length > 0 || !!bucket.closed)
}

/**
 * 这一访是否已经交过卷（有正文、过程、文件、选项或失败说明）。
 *
 * <p>终态 {@code closed} 不算交卷。结束帧会先打在路由块上，投影走到上场行时正文块还没归位；
 * 后一次结束还可能回落到仍开着的「路由到」占位上。把终态当成交卷，同一次上场的下一句派工
 * 会被切成第二张卡，超时失败帧也会把错误从已有正文上拆走。
 *
 * @param bucket 成员收集桶
 * @return true 表示这一访已经有可展示的交付
 */
function visitDelivered(bucket: MemberBucket | undefined): boolean {
  if (!bucket) {
    return false
  }
  return bucket.answers.length > 0 || bucket.processBlocks.length > 0
    || bucket.files.length > 0 || !!bucket.choice || (bucket.choices?.length || 0) > 0
    || bucket.errors.length > 0
}

/**
 * 这条路由是一次新的成员上场，而不是终态帧或空路由。
 *
 * <p>「本轮计划 N/M · 名字」与 begin 占位「路由到 名字」都会带人上场。
 * 正文为空、只带 closed 的路由是同一次上场的收口，不能再开一访。
 *
 * @param routeText 路由正文
 * @return true 表示这是上场行
 */
function isMemberEntryLine(routeText: string): boolean {
  const text = (routeText || '').trim()
  return isChildDispatchLine(text) || text.startsWith('路由到')
}

/**
 * 这张成员卡是否只有卡头（头像 + 名字 + 「执行」角标，别的什么都没有）。
 *
 * <p>只用于「打回后重新上场」多出来的那一版（{@code visit > 1}）：这一版一个字都没留下时
 * （被中断、模型没开口），卡头读不到任何信息，还会占在同一条「交回 X」下面，
 * 看起来就像「打回之后这位什么都没说」。
 *
 * <p>第一版不参与：本轮计划里已经点名的成员，即使这一轮还没吐字，也要按名单占位，
 * 那是「已上场、还没开口」的进行状态，不是空卡。仍在跑的空卡同理保留。
 *
 * @param bucket 成员访次
 * @param card   成员参与者卡
 * @return true 表示这是一张只有卡头的空卡，应跳过
 */
function isBlankMemberCard(bucket: MemberBucket, card: ParticipantCard): boolean {
  // 第一版是计划名单里的成员：按名单占位，不因还没吐字就被删掉
  if (bucket.visit <= 1) {
    return false
  }
  if (card.pending === true) {
    return false
  }
  if ((card.answer || '').trim() || (card.conclusion || '').trim()) {
    return false
  }
  if (Array.isArray(card.steps) && card.steps.length > 0) {
    return false
  }
  if (Array.isArray(card.errors) && card.errors.length > 0) {
    return false
  }
  if (Array.isArray(card.files) && card.files.length > 0) {
    return false
  }
  if (card.choice && card.choice.options.length > 0) {
    return false
  }
  if ((card.choices || []).some((one) => (one?.options?.length || 0) > 0)) {
    return false
  }
  return true
}

/**
 * 新建一个访次桶。
 *
 * @param title 成员展示名
 * @param seq   计划步骤号
 * @param visit 第几次上场
 * @param gate  是否闸门角色
 * @return 空桶
 */
function newBucket(title: string, seq: number, visit: number, gate: boolean): MemberBucket {
  return {
    seq,
    title,
    visit,
    gate,
    processBlocks: [],
    answers: [],
    files: [],
    errors: [],
    started: false
  }
}

/**
 * 由成员收集桶造参与者卡。
 *
 * <p>四块对齐单 Agent：思考 / 工具气泡 / 正文 / 附件。选项一并放进卡里，
 * 由共享的 ChoiceChips 接在正文下面：点选 / 回执都随这条消息原位收口。
 *
 * @param bucket    成员收集桶
 * @param plan      本轮计划
 * @param turn      本轮助手消息
 * @param superseded 该成员后面还有访次（本次已不是当前这一次）
 * @param lookOf    形象解析
 * @return 可直接交给共享参与者卡的卡片
 */
function cardOf(
  bucket: MemberBucket,
  plan: TrialPlanView,
  turn: ChatTurn,
  superseded: boolean,
  lookOf?: (name: string) => ExpertLookView
): ParticipantCard {
  // 被后续补课 / 复检接替的旧访次一律收口：光标还停在这一步时也不能两块一起转
  const status = superseded ? 'done' : memberStatusOf(bucket, plan, turn)
  const steps: ProcessStep[] = simpleProcessSteps(bucket.processBlocks)
  const key = bucket.visit <= 1
    ? `ma-plan:${plan.planId}:${bucket.seq}`
    : `ma-plan:${plan.planId}:${bucket.seq}:v${bucket.visit}`
  return {
    key,
    kind: 'actor',
    title: bucket.title,
    participantId: bucket.participantId,
    participantKind: 'agent',
    closed: status === 'done' ? 'done' : status === 'error' ? 'failed' : status === 'cancelled' ? 'aborted' : undefined,
    lines: [],
    steps,
    // 正文保持完整：选项回执由卡内的 ChoiceChips 接在正文下面，不把问句从正文里抠走。
    // 分段按原文直接拼接：模型/工具交替只切开事件块，并没有在正文里换行，
    // 这里再加 \n\n 会凭空把一句话拆成多段（中栏窄时就是一行几个字）。
    answer: bucket.answers.join(''),
    conclusion: bucket.conclusion,
    // 选项挂在询问者自己的卡上：点选 / 回执都随这条消息原位收口，不落到整轮最底部
    // 同一访次问过多次时，全部按顺序交给卡：每张询问各自带自己的主键与回执
    choices: bucket.choices && bucket.choices.length > 1 ? bucket.choices : undefined,
    choice: bucket.choice,
    errors: bucket.errors,
    files: bucket.files,
    look: lookOf?.(bucket.title) || fallbackLook(bucket.title),
    pending: status === 'running',
    /*
     * 成员正文一律按单 Agent「非综答」口径：约四行，超出用「展开全文」。
     * 不能标成 isFinal：那会让含表的正文绕开四行、整段铺开；收口后也不自动展开。
     */
    isFinal: false
  }
}

/**
 * 本轮开跑时同时上场的成员名。
 *
 * <p>依赖派工按 dependsOn 取根节点；互不依赖的多路会同时开跑，开场交接必须一起点名，
 * 不能只报数组第一位、把另一路说成「下一位」。旧计划 / 未开启依赖派工仍只点第一位。
 *
 * @param plan   本轮计划
 * @param titles 计划成员标题（保持名单顺序）
 * @return 开场要交接的成员名；计划还没到为空数组
 */
function openingTitlesOf(plan: TrialPlanView | undefined, titles: string[]): string[] {
  if (!plan || !titles.length) {
    return []
  }
  if (plan.dependencyDispatch === true && (plan.members || []).length) {
    const roots = (plan.members || [])
      .filter((member) => !(member.dependsOn || []).length)
    /*
     * 屏障（询问 / 闸门 / 委托）按执行器口径优先且一次只派一位：
     * 开场只点名第一位屏障，不能把它和同批普通执行说成「一起上场」。
     */
    const firstBarrier = roots.find((member) => member.barrier === true
      || (member.role || '').toUpperCase() === 'GATE')
    if (firstBarrier) {
      const title = (firstBarrier.title || '').trim()
      return title ? [title] : []
    }
    const titlesOfRoots = roots
      .map((member) => (member.title || '').trim())
      .filter((title) => !!title)
    if (titlesOfRoots.length) {
      return titlesOfRoots
    }
  }
  return [titles[0]]
}

/**
 * 方案主的开场短交接文案：点名这一刻一起上场的成员，机械生成一句。
 *
 * <p>不调模型、不借用路由卡，也不写「我派谁、我再汇总」的长正文；
 * 两位以上同时开跑时用「先交给 X 与 Y」表达并行，不假装还在走一条队。
 *
 * @param titles 开跑时同时上场的成员名
 * @return 可展示的一句话，例如「先交给询问实现语言」
 */
function openingHandoffTextOf(titles: string[]): string {
  const names = titles.map((title) => (title || '').trim()).filter((title) => !!title)
  if (!names.length) {
    // 计划帧还没到时没有第一位成员：返回空串，调用方据此不出空白方案主卡
    return ''
  }
  return `先交给${names.join(names.length === 2 ? ' 与 ' : '、')}`
}

/**
 * 把补上的用户消息插到对应回执后面。
 *
 * <p>按回执事件主键对齐；没有主键时按回执出现顺序依次插入。不看用户原文。
 *
 * @param messages 已滤掉空交接的方案消息
 * @param turn     本轮助手消息，用来读取 followUpUsers
 * @param laneMeta 两路计划的线路元数据；单线时为空
 * @return 插入用户消息后的列表
 */
function insertBroughtContentMessages(
  messages: MaRoundMessage[],
  turn: ChatTurn,
  laneMeta: MaLanePlanMeta | undefined
): MaRoundMessage[] {
  const followUps = Array.isArray(turn.followUpUsers) ? turn.followUpUsers.filter((item) => !!(item?.text || '').trim()
    || (item?.images && item.images.length) || (item?.attachments && item.attachments.length)) : []
  if (!followUps.length) {
    return messages
  }
  const next = [...messages]
  let placed = 0
  for (let i = 0; i < next.length && placed < followUps.length; i += 1) {
    const message = next[i]
    const reply = (message.choice?.reply || message.card?.choice?.reply || '').trim()
    if (!reply) {
      continue
    }
    const follow = followUps[placed]
    const receiptId = message.choice?.eventId ?? message.card?.choice?.eventId
    if (follow.afterChoiceEventId != null && receiptId != null && follow.afterChoiceEventId !== receiptId) {
      continue
    }
    const userMessage: MaRoundMessage = {
      key: follow.key || `ma-follow-up:${placed}`,
      kind: 'user',
      title: '',
      streaming: false,
      card: {
        key: `${follow.key || placed}-card`,
        kind: 'actor',
        title: '',
        roleLabel: '',
        lines: [],
        steps: [],
        answer: '',
        errors: [],
        files: [],
        look: fallbackLook(''),
        pending: false
      },
      userText: follow.text || '',
      userImages: follow.images,
      userAttachments: follow.attachments
    }
    const lane = laneMeta?.byTitle.get((message.title || '').trim())?.index
    if (lane !== undefined) {
      userMessage.laneIndex = lane
    }
    next.splice(i + 1, 0, userMessage)
    placed += 1
    i += 1
  }
  return next
}

/**
 * 方案主交接卡是否有可读内容。
 *
 * <p>交接卡只承担一句短话；没有正文、没有判定思考、没有失败与附件时，
 * 渲染出来就只有头像和「方案」标签，正文整块空白。这类空卡一律不出，
 * 作为投影出口的统一兜底：直播、刷新、回放读同一份消息列表，口径一致。
 *
 * @param message 投影消息
 * @return true 表示保留；false 表示这是一条没有信息量的空交接
 */
function handoffHasContent(message: MaRoundMessage): boolean {
  if (message.kind !== 'handoff') {
    return true
  }
  const card = message.card
  return !!(card.answer || '').trim()
    || card.lines.length > 0
    || card.steps.length > 0
    || card.errors.length > 0
    || card.files.length > 0
    || (message.artifacts != null && message.artifacts.length > 0)
}

/**
 * 方案主的一条短交接（开场 / 相邻成员之间）。
 *
 * <p>署名仍用方案里已有的主名称；卡片只放这一句短文案，不带思考、工具与附件。
 * 入口把话交给本方案这件事由同一行上面的入口分发段表达，方案头不再带来源角标。
 *
 * @param planId   本轮计划 id（key 稳定，刷新不重建 DOM）
 * @param mainName 方案主展示名
 * @param part     交接区段（开场为 open，相邻用两端卡片 key）
 * @param text     机械生成的短句
 * @param lookOf   形象解析（与成员同一套兜底）
 * @return 可直接并入消息列表的交接消息
 */
/** 收口身份前缀，与后端 {@code RoundPlanClosing.PARTICIPANT_PREFIX} 同一串。 */
const ROUND_CLOSING_PARTICIPANT = 'ma-close-'

/**
 * 收口里的一句展示。整行原样给出，不在词中间截断。
 *
 * <p>历史版本曾把检查原因按固定字数切开、后半段收进 {@code more}，会在
 * {@code aria-label} 这类英文 token 中间断开并让后文默认不可见；现在整句都在 {@code text}。
 */
export interface ClosingDisplayLine {
  /** 完整的一行文字（含「名称：」），不做二次截断 */
  text: string
  /**
   * 成员展示名（只把名字加粗）。
   *
   * <p>新收口结构直接给出名字；旧扁平 {@code text} 按「名称：」前缀切开。
   * 认不出名字时为空，整行按原样展示。
   */
  name?: string
  /** 名字之后的部分（以「：」开头）；没有名字时等于 `text` */
  rest?: string
}

/**
 * 收口卡内的一条展示线路。
 *
 * <p>真两路时带「线路 N」标题；单线 / 旧计划 / 假多路只有一段，标题为空串。
 * 空线路在投影阶段已经丢弃，不会露出空标题。
 */
export interface ClosingLaneView {
  /** 线路标题（如「线路 1」）；空串表示这一段不画标题 */
  label: string
  /** 本线路的行（与 {@link MaRoundMessage.closingLines} 是同一批对象） */
  lines: ClosingDisplayLine[]
}

/**
 * 收口里「名称」的最大长度：超过这个长度就不当名字切，避免把整句正文误判成名字。
 * 计划成员的展示名上限与后端一致（40），这里取同一个数。
 */
const CLOSING_NAME_LIMIT = 40

/**
 * 把平台拼好的收口正文拆成默认可见的句子。
 *
 * <p>不改落库 JSON，只决定这一张卡怎么摆：每一句结论、每一句检查都原样进 {@code text}，
 * 不按字数二次截断，也不把后半段藏到别的控件里。检查句的「通过：／不通过：」与原因
 * 始终在同一行。同时把「名称：」里的名称单独标出来（只用于加粗），整行文字仍原样保留。
 *
 * @param text 组装器给出的纯文本
 * @return 按原顺序的展示行；空行丢掉
 */
export function closingDisplayLines(text: string): ClosingDisplayLine[] {
  const lines: ClosingDisplayLine[] = []
  for (const raw of (text || '').split('\n')) {
    const line = raw.trim()
    if (!line) {
      continue
    }
    lines.push(closingDisplayLineOf(line))
  }
  return lines
}

/**
 * 单行收口展示：整行原样保留（不按字数切开），只切出可加粗的成员名。
 *
 * @param line 已经去掉首尾空白的一行
 * @param name 已知的成员展示名（新收口结构里有）；旧扁平 text 不传，按前缀切
 * @return 展示行
 */
function closingDisplayLineOf(line: string, name?: string): ClosingDisplayLine {
  const label = (name || '').trim()
  // 结构里给了名字：名字一定在行首，把它之后的部分原样留作正文（含「：」）
  if (label && line.startsWith(label)) {
    return { text: line, name: label, rest: line.slice(label.length) }
  }
  const at = line.indexOf('：')
  // 旧扁平 text：只在「冒号前是一段名字」时切开；短收口「本轮已完成。」没有冒号，整行原样
  if (at <= 0 || at > CLOSING_NAME_LIMIT) {
    return { text: line, rest: line }
  }
  return { text: line, name: line.slice(0, at), rest: line.slice(at) }
}

/**
 * 从助手块上读出的一份收口；下载地址要等整轮块齐了再对。
 */
interface RoundClosing {
  planId: string
  text: string
  participantName: string
  artifacts: MaRoundArtifact[]
  /** 线路结构（各线路与其中成员的名称、结论）；旧扁平 text 没有，为空数组 */
  lanes: ClosingLaneSource[]
  /**
   * 模型综述成功时的综述正文；没开开关、模型失败或历史轮次为空串。
   *
   * <p>它与平台正文挂在同一张收口卡上，不另起成员卡；非空时平台拼接不再渲染。
   */
  modelSummary: string
  /** 本次综述调用自己的思考；与 {@link modelSummary} 同生同灭，空串表示不画思考折叠 */
  modelThinking: string
}

/** 收口 JSON 里的一条线路原样结构 */
interface ClosingLaneSource {
  /** 线路标题；平铺 / 单线时为空串 */
  label: string
  members: { name: string; conclusion: string }[]
}

/**
 * 认出方案收口块。
 *
 * <p>只认「收口身份 + roundClosing JSON」。普通成员正文、方案短交接的 route 句
 * 都不是这张卡。解析失败就当没看见，不能把 JSON 原文塞进某位成员的正文。
 *
 * @param block 当前块
 * @return 收口；不是收口时 undefined
 */
function readRoundClosing(block: AssistantBlock): RoundClosing | undefined {
  if (block.kind !== 'assistant') {
    return undefined
  }
  const id = (block.participantId || '').trim()
  const kind = (block.participantKind || '').trim()
  // 直播助手帧往往不带种类，只带 beginParticipant 记下的 id；回放两种都有
  if (!id.startsWith(ROUND_CLOSING_PARTICIPANT) && kind !== 'scheme-main') {
    return undefined
  }
  const raw = (block.text || '').trim()
  if (!raw.startsWith('{')) {
    return undefined
  }
  const parsed = parseClosingObject(raw)
  if (!parsed || parsed.roundClosing !== true) {
    return undefined
  }
  const planId = typeof parsed.planId === 'string' ? parsed.planId.trim() : ''
  if (!planId) {
    return undefined
  }
  const text = typeof parsed.text === 'string' ? parsed.text.trim() : ''
  return {
    planId,
    text,
    participantName: (block.participantName || '').trim(),
    artifacts: artifactsOf(parsed.artifacts),
    lanes: closingLanesOf(parsed.lanes),
    modelSummary: typeof parsed.modelSummary === 'string' ? parsed.modelSummary.trim() : '',
    modelThinking: typeof parsed.modelThinking === 'string' ? parsed.modelThinking.trim() : ''
  }
}

/**
 * 解析收口 JSON，容忍尾部被粘上正文的旧数据。
 *
 * <p>历史会话里两个同参与者的助手事件曾被拼成一块，收口 JSON 后面跟着一句
 * 「某某已完成」。直接 {@code JSON.parse} 会整块失败，结束汇总就消失。
 * 这里在整体解析失败时只取第一个配平的对象再解析，正文仍由调用方决定是否展示。
 *
 * @param raw 去空白后的块正文
 * @return 解析出的对象；不是合法对象时为 undefined
 */
function parseClosingObject(raw: string): {
  roundClosing?: unknown
  planId?: unknown
  text?: unknown
  artifacts?: unknown
  lanes?: unknown
  modelSummary?: unknown
  modelThinking?: unknown
} | undefined {
  try {
    return JSON.parse(raw) as Record<string, unknown>
  } catch {
    // 继续尝试只解析第一个配平对象
  }
  const first = balancedObjectAt(raw, 0)
  if (!first) {
    return undefined
  }
  /*
   * 直播快照会把平台汇总与随后补的综述按「同一参与者 + 正文」并成一条，
   * 变成两个 JSON 对象首尾相接。第一个对象已给出平台正文；若它没有综述 / 思考字段，
   * 再往后找一个对象补上，刷新时不至于把综述与思考丢掉。
   */
  const extra = balancedObjectAt(raw, first.end)
  if (extra) {
    for (const key of ['modelSummary', 'modelThinking'] as const) {
      const found = extra.value[key]
      if (first.value[key] == null && typeof found === 'string') {
        first.value[key] = found
      }
    }
  }
  return first.value
}

/**
 * 从 {@code from} 起找第一个配平的花括号对象并解析。
 *
 * <p>字符串里的花括号与转义不参与配平；解析失败返回 undefined，由调用方决定是否放弃。
 *
 * @param raw  去空白后的块正文
 * @param from 起始下标
 * @return 解析出的对象与对象结束后的下标
 */
function balancedObjectAt(
  raw: string,
  from: number
): { value: Record<string, unknown>; end: number } | undefined {
  let depth = 0
  let inString = false
  let escaped = false
  let start = -1
  for (let index = Math.max(0, from); index < raw.length; index++) {
    const ch = raw[index]
    if (inString) {
      if (escaped) {
        escaped = false
      } else if (ch === '\\') {
        escaped = true
      } else if (ch === '"') {
        inString = false
      }
      continue
    }
    if (ch === '"') {
      inString = true
    } else if (ch === '{') {
      if (depth === 0) {
        start = index
      }
      depth++
    } else if (ch === '}') {
      depth--
      if (depth === 0 && start >= 0) {
        try {
          const value = JSON.parse(raw.slice(start, index + 1)) as Record<string, unknown>
          if (value && typeof value === 'object') {
            return { value, end: index + 1 }
          }
          return undefined
        } catch {
          return undefined
        }
      }
    }
  }
  return undefined
}

/**
 * 把 JSON 里的线路结构收成投影用的分组。缺名称或缺结论的成员行丢掉；空线路不保留，
 * 免得露出「线路 N」空标题。旧扁平收口没有这个字段，返回空数组。
 *
 * @param raw JSON 的 lanes 字段
 * @return 线路结构；没有时为空数组
 */
function closingLanesOf(raw: unknown): ClosingLaneSource[] {
  if (!Array.isArray(raw)) {
    return []
  }
  const lanes: ClosingLaneSource[] = []
  for (const item of raw) {
    if (!item || typeof item !== 'object') {
      continue
    }
    const row = item as { label?: unknown; members?: unknown }
    if (!Array.isArray(row.members)) {
      continue
    }
    const members: { name: string; conclusion: string }[] = []
    for (const member of row.members) {
      if (!member || typeof member !== 'object') {
        continue
      }
      const one = member as { name?: unknown; conclusion?: unknown }
      const name = typeof one.name === 'string' ? one.name.trim() : ''
      const conclusion = typeof one.conclusion === 'string' ? one.conclusion.trim() : ''
      if (!name || !conclusion) {
        continue
      }
      members.push({ name, conclusion })
    }
    if (!members.length) {
      continue
    }
    lanes.push({ label: typeof row.label === 'string' ? row.label.trim() : '', members })
  }
  return lanes
}

/**
 * 把 JSON 里的产物指针收成清单。没有文件名的项丢掉；下载地址先空着，投影时再对文件块。
 *
 * @param raw JSON 的 artifacts 字段
 * @return 清单；没有时为空数组
 */
function artifactsOf(raw: unknown): MaRoundArtifact[] {
  if (!Array.isArray(raw)) {
    return []
  }
  const list: MaRoundArtifact[] = []
  for (const item of raw) {
    if (!item || typeof item !== 'object') {
      continue
    }
    const row = item as { fileName?: unknown; size?: unknown; participantId?: unknown; participantName?: unknown }
    const fileName = typeof row.fileName === 'string' ? row.fileName.trim() : ''
    if (!fileName) {
      continue
    }
    list.push({
      fileName,
      size: typeof row.size === 'number' && Number.isFinite(row.size) ? row.size : 0,
      participantId: typeof row.participantId === 'string' ? row.participantId.trim() : '',
      producer: typeof row.participantName === 'string' ? row.participantName.trim() : '',
      downloadUrl: ''
    })
  }
  return list
}

/**
 * 用同轮已有的文件块补下载地址。文件名和写出者都对上才算同一份，避免同名文件串到别人身上。
 *
 * @param turn          本轮助手消息
 * @param fileName      文件名
 * @param participantId 写出者 id
 * @return 下载地址；对不上时为空串
 */
function downloadUrlOf(turn: ChatTurn, fileName: string, participantId: string): string {
  for (const block of turn.blocks || []) {
    if (block.kind !== 'file' || !block.file || block.file.fileName !== fileName) {
      continue
    }
    const owner = (block.participantId || '').trim()
    if (participantId && owner && owner !== participantId) {
      continue
    }
    return block.file.downloadUrl || ''
  }
  return ''
}

/**
 * 收口卡正文：优先按 JSON 里的线路结构分组，旧扁平 text 兜底成一段不带标题的平铺。
 *
 * <p>结构里的每条成员行按「名称 + 结论」拼成整行并原样展示（不再二次截断），
 * 名字单独留在 {@code name} 上供加粗；「：」与结论不进 {@code name}。
 * 返回的 {@code lines} 是平铺后的同一批行对象，{@code lanes} 只做展示分桶，不是第二份正文。
 *
 * @param closing 已解析的收口
 * @return 展示分段与平铺行（平铺行同时驱动卡片答案顺序）
 */
function closingBodyOf(closing: RoundClosing): {
  lanes: ClosingLaneView[]
  lines: ClosingDisplayLine[]
} {
  // 新收口：结构为准，真两路才有线路标题
  if (closing.lanes.length) {
    const lanes: ClosingLaneView[] = []
    const lines: ClosingDisplayLine[] = []
    for (const lane of closing.lanes) {
      const laneLines: ClosingDisplayLine[] = []
      for (const member of lane.members) {
        const shown = closingDisplayLineOf(`${member.name}：${member.conclusion}`, member.name)
        laneLines.push(shown)
        lines.push(shown)
      }
      // 空线路不露标题：后端已过滤，这里再挡一次脏数据
      if (laneLines.length) {
        lanes.push({ label: lane.label, lines: laneLines })
      }
    }
    if (lines.length) {
      return { lanes, lines }
    }
  }
  // 旧扁平 text：按原顺序展示，不事后猜线路；名称仍按「名称：」前缀切出来加粗
  const lines = closingDisplayLines(closing.text)
  return { lanes: lines.length ? [{ label: '', lines }] : [], lines }
}

/**
 * 方案收口卡。署名用方案真实名称，「方案」只是标签。
 *
 * <p>两种形态共用同一张卡、同一个顺序：
 * <ul>
 *   <li>综述成功：卡片从上到下是「模型思考 → 综述正文 → 产物」，平台按环节拼接的正文
 *       不渲染（JSON 里仍保留，供降级与旧读取路径使用）；思考进共享参与者卡的折叠区，
 *       与成员卡同一套；没有思考文本时从综述正文开始，不留空折叠。</li>
 *   <li>开关关闭 / 模型不可用：仍是原来的平台拼接收口，下面是产物。</li>
 * </ul>
 * 产物不进 {@code card.files}，只放在 {@code artifacts}，成员卡上的文件还在，
 * 下面用同一套文件卡引用它们。
 *
 * @param planId   本轮计划 id
 * @param mainName 方案展示名
 * @param closing  已解析的收口
 * @param turn     本轮助手消息（用来对下载地址）
 * @param lookOf   形象解析
 * @return 排在成员之后的收口消息
 */
function closingMessageOf(
  planId: string,
  mainName: string,
  closing: RoundClosing,
  turn: ChatTurn,
  lookOf?: (name: string) => ExpertLookView,
  ownProcess: AssistantBlock[] = []
): MaRoundMessage {
  const title = (mainName || '').trim() || '方案'
  const artifacts = closing.artifacts.map((item) => ({
    ...item,
    downloadUrl: downloadUrlOf(turn, item.fileName, item.participantId)
  }))
  const summary = (closing.modelSummary || '').trim()
  const thinking = summary ? (closing.modelThinking || '').trim() : ''
  /*
   * 思考折叠的来源按优先级取：
   * 1. 收口 JSON 里的 modelThinking —— 综述那一次调用自己的思考，落库后直播 / 刷新 / 回放同源；
   * 2. 这条收口身份自己真实到达的 reasoning 块 —— 思考先以增量块到、或旧数据没有该字段时兜底。
   * 两者都没有就不画折叠：不补假文案，也不留空框。
   * 工具块不并进收口卡的折叠：收口阶段没有工具调用，混进来只会重复别的卡的胶囊。
   */
  const streamed = summary
    ? simpleProcessSteps(ownProcess).filter((step) => step.type === 'reasoning')
    : []
  const steps: ProcessStep[] = thinking
    ? [{ type: 'reasoning', title: '推理', text: thinking }]
    : streamed
  /*
   * 综述成功时不再建平台拼接行：卡片正文只放模型写的这段，思考挂在卡片 steps 上。
   * 没有综述时完全沿用原投影，平台拼接与旧扁平 text 的行为不变。
   */
  const built = summary ? { lanes: [] as ClosingLaneView[], lines: [] as ClosingDisplayLine[] } : closingBodyOf(closing)
  const visible = summary || built.lines.map((line) => line.text).join('\n\n')
  return {
    key: `ma-closing:${closing.planId || planId}`,
    kind: 'handoff',
    title,
    streaming: false,
    artifacts,
    closingLines: summary ? undefined : built.lines,
    closingLanes: summary ? undefined : built.lanes,
    modelSummary: summary || undefined,
    modelThinking: thinking || undefined,
    card: {
      key: `ma-closing-card:${closing.planId || planId}`,
      // conclusion：正文不进四行「展开全文」。角标仍由 roleLabel「方案」决定
      kind: 'conclusion',
      title,
      roleLabel: '方案',
      lines: [],
      // 思考折叠与成员卡同一套；没有思考文本时不塞空 step，组件不会画空折叠行
      steps,
      answer: visible,
      errors: [],
      files: [],
      look: lookOf?.(title) || fallbackLook(title),
      pending: false,
      isFinal: true
    }
  }
}

function handoffMessageOf(
  planId: string,
  mainName: string,
  part: string,
  text: string,
  lookOf?: (name: string) => ExpertLookView,
  steps: ProcessStep[] = []
): MaRoundMessage {
  return {
    key: `ma-handoff:${planId}:${part}`,
    kind: 'handoff',
    title: mainName,
    // 交接是已经说定的一句话，不参与流式跟滚与四行限高
    streaming: false,
    card: {
      key: `ma-handoff-card:${planId}:${part}`,
      kind: 'actor',
      title: mainName,
      roleLabel: '方案',
      lines: [],
      // 方案主规划 / 判定过程挂在开场交接下方；空时保持原样，不画空思考框
      steps,
      answer: text,
      errors: [],
      files: [],
      look: lookOf?.(mainName) || fallbackLook(mainName),
      pending: false,
      isFinal: true
    }
  }
}

/**
 * 主纠错短句的三类文案：只有这三句代表方案主真的做过一次判定。
 *
 * <p>用户停下的机械收口、跨段说明同样由 {@code scheme-main} 推出，
 * 但那一刻没有判定，不能被当成「判定思考缺失」或塞进线路块。
 *
 * <p>口径与回放层共用同一份（{@link isMainJudgmentLine}）：同一句文案不能在这里算判定、
 * 在回放那里算机械交接，否则直播与刷新会把同一条消息挂到不同的人名下。
 */
function isMainJudgmentText(text: string | undefined): boolean {
  return isMainJudgmentLine(text || '')
}

/**
 * 是不是「交给下一位」的对齐判定短句（无严重偏离，交给 X）。
 *
 * <p>与 {@link isMainJudgmentText} 分开：交回 / 再补一轮点名的就是刚交卷的这位，
 * 后面不会紧接一位新成员，因此只有这一种构成「下一位上场前的交接」。
 *
 * @param text 短句正文
 * @return true 表示这是一次对齐判定，已经把话交给下一位
 */
function isAlignedHandoffText(text: string | undefined): boolean {
  return (text || '').trim().startsWith('无严重偏离')
}

/**
 * 从主纠错短句里取出被交接的展示名，不校验它是否在本轮计划名单里。
 *
 * <p>三种文案固定：「无严重偏离，交给 X」「存在严重偏离，交回 X」「仍有严重偏离，请 X 再修复一轮」。
 * 旧回放里可能是「再补一轮」，解析时一并认，避免历史轮次认不出交回对象。
 *
 * <p>与 {@link mainJudgmentTargetOf} 分开：那边要拿结果去锚成员访次，必须确认名字真在计划里；
 * 「返工步骤路由行」只需要和紧前判定比「是不是同一个人」，名单里对不上时也不能漏认。
 *
 * @param text 短句正文
 * @return 被交接的展示名；不是三类判定短句时为空串
 */
function mainJudgmentNameOf(text: string | undefined): string {
  const matched = (text || '').trim()
    .match(/^(?:无严重偏离，交给|存在严重偏离，交回|仍有严重偏离，请)(.+?)(?:再(?:补|修复)一轮)?$/)
  return (matched?.[1] || '').trim()
}

/**
 * 从主纠错短句里取出被交接的成员展示名。
 *
 * <p>只认本轮计划里真实存在的展示名，对不上就返回 undefined，不拿它当线路 / 交接依据。
 *
 * @param text   短句正文
 * @param titles 本轮计划内的成员展示名
 * @return 被交接的成员展示名；认不出时 undefined
 */
function mainJudgmentTargetOf(text: string | undefined, titles: string[]): string | undefined {
  const name = mainJudgmentNameOf(text)
  return name && titles.includes(name) ? name : undefined
}

/**
 * 这一条 route 是不是「返工那一步自己在成员上场前推出的路由行」。
 *
 * <p>后端把同一位成员再次带上场修复偏离时，会给这一步单独推一条固定文案
 * 「存在严重偏离，交回 X」：不论第几次返工都用第一版措辞，且在成员 begin 之前到达，
 * 帧上沿用着前一条方案主判定结束帧的身份，于是被画成方案主卡片。
 *
 * <p>它和「方案主真的又判了一次」的区别不在文案，而在这条路由行的位置：
 * 真正的判定一定等这位成员交卷后才做，中间隔着成员的正文 / 思考，
 * 紧前那条方案主短句早已被清掉。所以判据是三件事同时成立：
 * <ol>
 *   <li>紧前的方案主短句还在待认领状态（中间没有任何成员内容）；</li>
 *   <li>它是一次严重偏离判定（交回 / 再修复一轮），不是对齐交接；</li>
 *   <li>这一帧正是按同一个人拼出的第一版交回句。</li>
 * </ol>
 *
 * <p>为什么不能只比较文案全等：第一次返工时判定句与路由行都是第一版措辞，能对上；
 * 第二次起判定句是「仍有严重偏离，请 X 再修复一轮」，路由行仍用第一版，文案就不同了。
 * 也不能把「存在严重偏离」开头的一律去掉：真正的判定、点名别人的路由行都必须保留。
 *
 * @param pending 紧前那条方案主短句；undefined 表示中间已经出过成员内容
 * @param line    当前 route 拆出的短句
 * @return true 表示这是返工步骤自己的路由行，按同一条判定处理
 */
function isReworkStepRouteEcho(pending: MainNoteEvent | undefined, line: string): boolean {
  if (!pending) {
    return false
  }
  const previous = (pending.text || '').trim()
  // 对齐交接不登记返工，紧跟其后的同文路由行也不是返工步骤的路由行
  if (!isMainJudgmentText(previous) || isAlignedHandoffText(previous)) {
    return false
  }
  const target = mainJudgmentNameOf(previous)
  // 返工步骤固定用第一版措辞重新带上同一位；点名别人或换措辞都不算
  return !!target
    && line.startsWith('存在严重偏离，交回')
    && mainJudgmentNameOf(line) === target
}

/**
 * 一条方案主短句的「签署落点」：这一处算不算已经由方案主署过话。
 *
 * <p>它决定机械交接补不补，不决定短句画在哪里。对齐判定（「无严重偏离，交给 X」）的
 * 显示位置另见 {@link alignedDisplayAnchorOf}：签署口径要覆盖接收方第一次上场之前那一处，
 * 显示口径要跟着这一次实际交卷走，两者分开，机械交接的有无才不会跟着显示位置变。
 *
 * <p>为什么不能直接用块到达时的 {@code lastVisit}：直播里判定短句与「被它带上场的下一位」
 * 是两条独立帧，下一位的路由行 / STEP 有可能先到一步；按「最近有内容的那位」锚，
 * 短句就会被排到下一位交卷之后，机械交接也会先一步投影出来（先闪一句再被短句顶掉）。
 *
 * <p>签署口径：交卷成员 → 短句 → 被点名的下一位。这里按「接收方第一次上场的下标」回收，
 * 不把 {@code dependsOn} 当唯一依据：续跑后的计划帧（停等恢复重放的那一版）会丢 {@code dependsOn}，
 * 只认依赖时短句会留在接收方一侧，直播中段看着对、整轮结束 / 刷新 / 回放就反成
 * 「先看到下一位交卷、再看到交给下一位」。
 *
 * <p>所以这里故意保留「接收方第一次上场之前」这一处：它表达的是「这一段已经署过话」，
 * 与短句最终画在哪一位之后无关；同一道检查被第二次交给时，显示位置由
 * {@link alignedDisplayAnchorOf} 另算，两边不互相改写。
 *
 * <p>不认识的短句（用户停下的机械收口等）保持原锚点，不在这里改顺序。
 *
 * @param note   短句事件
 * @param plan   本轮计划；没有时不改
 * @param visits 已按事件顺序排好的访次
 * @param titles 本轮计划内的成员展示名
 * @return 该短句应紧随的访次；null 表示没有可用落点
 */
function judgedNoteAnchorOf(
  note: MainNoteEvent,
  plan: TrialPlanView,
  visits: MemberBucket[],
  titles: string[]
): MemberBucket | null {
  const anchor = note.anchor || null
  const text = (note.text || '').trim()
  const target = isMainJudgmentText(text) ? mainJudgmentTargetOf(text, titles) : undefined
  if (!target || !visits.length) {
    return anchor
  }
  /*
   * 这条短句自己已经把「交回 / 再补一轮」登记成新访次（见 note.splitVisit）：
   * 落点就是交回前那一版，不能再按「短句晚到、被锚到返工访次」退回更早一版——
   * 那样短句与新卡会一起挪到上一版前面，读起来像「还没交回就先返工」。
   */
  if (note.splitVisit) {
    return anchor
  }
  const targetAt = visits.findIndex((visit) => visit.title.trim() === target)
  const anchorAt = anchor ? visits.indexOf(anchor) : -1
  /*
   * 「无严重偏离，交给 X」的签署口径：这一处（接收方第一次上场之前的同路交卷方）
   * 已经由判定署过话，机械交接不再补。
   *
   * <p>不能先认「块到达时的最近一条成员消息」：两路交错时它经常是另一条线的人，
   * 短句会被画进错误的线路块，读起来就是「实现那条线里冒出一句交给文案审核」。
   * 本轮计划的直接前置才是同路前后手，先按它回收；只有依赖确实为空（续跑重放丢了
   * dependsOn）时，才退回原锚点 / 接收方前一位。
   */
  if (isAlignedHandoffText(text)) {
    const deps = dependencyTitlesOf(plan, target)
    if (targetAt < 0) {
      // 接收方还没上场：仍按同路交卷方回收；找不到依赖时才保留原锚点
      for (let i = visits.length - 1; i >= 0; i--) {
        if (deps.includes(visits[i].title.trim())) {
          return visits[i]
        }
      }
      return anchor
    }
    for (let i = targetAt - 1; i >= 0; i--) {
      if (deps.includes(visits[i].title.trim())) {
        return visits[i]
      }
    }
    if (!deps.length && anchor && anchorAt >= 0 && anchorAt < targetAt) {
      return anchor
    }
    // 有依赖但交卷方尚未进场：先不锚，末尾按接收方第一次上场插回，避免落到别的线
    if (deps.length) {
      return null
    }
    return targetAt > 0 ? visits[targetAt - 1] : null
  }
  /*
   * 「存在严重偏离，交回 X」「仍有严重偏离，请 X 再补一轮」：点名的就是刚交卷的这位，
   * 落点该在他的这一版之后、返工那一版之前。短句晚到被锚到返工访次（同一成员第 2 版）时
   * 退回上一版，不能排到返工正文后面。
   */
  if (!anchor || anchor.title.trim() !== target) {
    return anchor
  }
  const sameTitle = visits.filter((visit) => visit.title.trim() === target)
  const at = sameTitle.indexOf(anchor)
  return at > 0 ? sameTitle[at - 1] : anchor
}

/**
 * 对齐判定短句（「无严重偏离，交给 X」）这一次真正该画在哪一位交卷成员之后。
 *
 * <p>为什么不沿用 {@link judgedNoteAnchorOf} 的落点：那里按「接收方第一次上场的下标」
 * 往前回收交卷方。同一道检查被第二次交给时（它已经上场过），那条口径会越过这一次交卷，
 * 回到接收方首秀之前那一位，于是后来的判定被插到第一次判定旁边，读起来像
 * 「这一次还没交卷就先被判了」。
 *
 * <p>这里只认这一次：先取不晚于短句到达位置的最近一位直接前置（就是这一次的交卷方），
 * 短句留在它后面；短句晚到、锚点已经落在接收方自己身上时，插在这一次上场之前；
 * 接收方在这次交卷之后还有一次上场时，留在那一次之前。都不成立才保持原锚点。
 *
 * <p>只决定「画在哪里」，不参与「要不要藏机械交接」：那一侧仍用
 * {@link judgedNoteAnchorOf} 的口径，两件事分开，机械交接的有无与改前一致。
 *
 * @param note   短句事件
 * @param plan   本轮计划
 * @param visits 已按事件顺序排好的访次
 * @param titles 本轮计划内的成员展示名
 * @return 该短句这一次应紧随的访次；null 表示没有可用落点（由兜底按位置插回）
 */
function alignedDisplayAnchorOf(
  note: MainNoteEvent,
  plan: TrialPlanView,
  visits: MemberBucket[],
  titles: string[]
): MemberBucket | null {
  const anchor = note.anchor || null
  const text = (note.text || '').trim()
  const target = isAlignedHandoffText(text) ? mainJudgmentTargetOf(text, titles) : undefined
  // 认不出接收方 / 还没有任何访次：不做位置纠正，保持块到达时的锚点
  if (!target || !visits.length) {
    return anchor
  }
  const deps = dependencyTitlesOf(plan, target)
  /*
   * 短句到达时最近一次发言的位置。这一次的交卷方不会排在它之后，
   * 所以只在它（含）之前找交卷方，不能再看接收方第一次上场之前。
   */
  const anchorAt = anchor ? visits.indexOf(anchor) : -1
  const until = anchorAt >= 0 ? anchorAt : visits.length - 1
  // 1) 这一次的交卷方：直接前置里最晚发言的那一位，短句就留在它后面
  for (let i = until; i >= 0; i -= 1) {
    if (deps.includes(visits[i].title.trim())) {
      return visits[i]
    }
  }
  // 2) 短句晚到、锚点已经是接收方本人：插在这一次上场之前，不能排到他正文后面
  if (anchor && anchor.title.trim() === target) {
    return until > 0 ? visits[until - 1] : null
  }
  // 3) 接收方在这次交卷之后还会再上场：留在那一次上场之前
  for (let i = until + 1; i < visits.length; i += 1) {
    if (visits[i].title.trim() === target) {
      return i > 0 ? visits[i - 1] : null
    }
  }
  // 4) 没有更多依据：保持原锚点，短句仍留在这一次交卷之后
  return anchor
}

/**
 * 方案主「主及时纠错」的短交接消息。
 *
 * <p>与机械交接同一套外形（kind=handoff、署名方案主），差别只有两点：
 * 文案来自后端判定（不在这里拼），判定思考放 card.steps 挂在这条短句下面。
 *
 * @param planId   本轮计划 id
 * @param mainName 方案主展示名
 * @param note     该条交接
 * @param index    第几条（key 稳定，刷新不重建 DOM）
 * @param lookOf   形象解析
 * @return 交接消息
 */
function mainNoteMessageOf(
  planId: string,
  mainName: string,
  note: MainNoteEvent,
  index: number,
  lookOf?: (name: string) => ExpertLookView
): MaRoundMessage {
  /*
   * 判定思考只用后端真实推回来的块：模型没返回思考、或走了失败降级时 blocks 为空，
   * 这里就是空 steps——页面只留判定短句，不折叠、也不拿平台说明句占这个折叠。
   */
  const steps = simpleProcessSteps(note.blocks)
  // 这一版名单随短句一起来；已答复时只把「准备补上」改成「已补上 / 未补上」，不改名单本身
  const answerText = mainNoteAnswerOf(note)
  return {
    key: `ma-main-handoff:${planId}:${index}`,
    kind: 'handoff',
    title: mainName,
    streaming: false,
    card: {
      key: `ma-main-handoff-card:${planId}:${index}`,
      kind: 'actor',
      title: mainName,
      roleLabel: '方案',
      lines: [],
      steps,
      answer: answerText,
      // 动态补人的确认卡挂在同一条短句下面：名单先出，卡片紧随其后
      choice: note.choice,
      errors: [],
      files: [],
      look: lookOf?.(mainName) || fallbackLook(mainName),
      pending: false,
      isFinal: true
    },
    ...(note.choice ? { choice: note.choice } : {}),
    // 补人提议短句：重排路线小行要挂在同一条上，不能回到方案头卡片
    ...(note.participantId.includes(ADD_PROPOSE_KEY) ? { addProposal: true } : {})
  }
}

/**
 * 这一版名单的答复口径：只改「准备补上」的标签，名单顺序与成员不动。
 *
 * <p>确认前保持「准备补上」；用户点了「补上并继续」改成「已补上」，点了「不补」改成
 * 「未补上」。短句本身是方案主当时的原话，不在这里改写；答复回执由选项卡那一行给出。
 *
 * @param note 方案主短句
 * @return 展示用正文
 */
function mainNoteAnswerOf(note: MainNoteEvent): string {
  const text = rosterTaggedText(note)
  const reason = (note.reason || '').trim()
  // 依据直接跟在短句下面空一行；没有依据时保持一句短交接，不塞空段落
  return reason ? `${text}\n\n${reason}` : text
}

/**
 * 把一条方案主 route 正文拆成「短句」与「判定依据」。
 *
 * <p>后端在严重偏离时把依据接在短句后面空一行下发（直播与落库同一段正文），
 * 这里只按第一个空行拆一次：短句继续用于落点 / 是否机械交接的判定，
 * 依据只作为短句下面的一段文字展示，不参与任何路由认人。
 *
 * @param raw route 正文
 * @return 短句与依据；没有依据时 reason 为空串
 */
function splitMainNoteText(raw: string): { text: string; reason: string } {
  const value = (raw || '').trim()
  /*
   * 只拆主纠错三类短句：动态补人的提议句也走同一条 route，正文里带名单空行，
   * 若一律按第一个空行拆，名单会被当成「依据」搬走，回执就找不到「（准备补上）」。
   */
  if (!isMainJudgmentText(value)) {
    return { text: value, reason: '' }
  }
  const at = value.indexOf('\n\n')
  if (at < 0) {
    return { text: value, reason: '' }
  }
  return { text: value.slice(0, at).trim(), reason: value.slice(at + 2).trim() }
}

function rosterTaggedText(note: MainNoteEvent): string {
  const text = note.text || ''
  const reply = (note.choice?.reply || '').trim()
  if (!reply || !text.includes('（准备补上）')) {
    return text
  }
  return text.replace(/（准备补上）/g, reply.includes('不补') ? '（未补上）' : '（已补上）')
}

/**
 * 确认补人之后、下一位成员还没上场。
 *
 * <p>回执挂在提议短句上。从已画出的消息往回看，中间没有成员卡、又遇到一条已确认的补人提议，
 * 说明下一句若再按新计划依赖拼「已完成，交给」，会把补人之前就交付的人说成刚刚完成。
 * 回执已经点明下一位。还在等选择、或用户选了不补，都不是这一拍。
 *
 * @param messages 已经按发生顺序放入的消息
 * @return true 表示下一条依赖交接不该再补
 */
function resumesAfterConfirmedAdd(messages: MaRoundMessage[]): boolean {
  for (let i = messages.length - 1; i >= 0; i -= 1) {
    const message = messages[i]
    if (message.kind === 'member') {
      return false
    }
    if (!message.addProposal) {
      continue
    }
    const reply = (message.choice?.reply || message.card.choice?.reply || '').trim()
    if (!reply || reply.includes('不补')) {
      return false
    }
    return true
  }
  return false
}

/**
 * 这一处按依赖拼出来的「已完成，交给」要不要跳过。
 *
 * <p>两处跳过，其余照旧：
 * 确认补人的回执已经紧挨在前面；单线里直接前置并不是刚刚交卷的那位
 * （中间已经有别人上场，这句会把更早结束的人说成刚刚完成）。
 * 认得出多路时上一条经常是另一路的人，交接仍按直接前置写，不在这里跳。
 *
 * @param messages       已经画出的消息
 * @param deps           这一位的直接前置展示名
 * @param renderedMember 上一位已经画进对话的成员；还没有时为空
 * @param laneMeta       线路元数据；单线为 undefined
 * @return true 表示不要补这句依赖交接
 */
function skipProjectedDepHandoff(
  messages: MaRoundMessage[],
  deps: string[],
  renderedMember: MaRoundMessage | undefined,
  laneMeta: MaLanePlanMeta | undefined
): boolean {
  if (!deps.length) {
    return false
  }
  if (resumesAfterConfirmedAdd(messages)) {
    return true
  }
  if (laneMeta || !renderedMember) {
    return false
  }
  return !deps.includes((renderedMember.title || '').trim())
}

/**
 * 把一张选项卡挂到方案主的短句上。
 *
 * <p>用来承载「动态补人确认卡」：它问的是要不要补人，不占成员访次，必须跟着
 * 「准备补谁 + 这一版名单」那条短句一起出现。
 *
 * <p>一条短句只保留自己那次询问（含回执）。若短句上已经写着回执、又来了一个未答复的新卡，
 * 那是用户拒绝补人后重新挂回的到顶询问：它问的是被停住的那位成员，落回上一位交卷成员卡，
 * 既不顶掉回执，也与现网位置一致。
 *
 * @param note      方案主短句；没有时返回 false（调用方按原口径丢弃）
 * @param choice    待挂选项卡
 * @param lastVisit 最近一位上场的成员访次（回落用）
 * @return true 表示已处理（调用方不再走成员归属分支）
 */
function attachChoiceToNote(
  note: MainNoteEvent | undefined,
  choice: TrialChoiceView,
  lastVisit: MemberBucket | undefined
): boolean {
  if (!note) {
    return false
  }
  const current = note.choice
  if (current && (current.reply || '').trim() && !(choice.reply || '').trim() && lastVisit) {
    lastVisit.choice = choice
    lastVisit.started = true
    return true
  }
  note.choice = choice
  return true
}

/**
 * 从闸门成员消息上认这一次检查的实际结论。
 *
 * <p>优先看平台拼的结论句（`通过：…` / `不通过：…`），没有结论时再看正文首行。
 * 认不出返回 undefined，调用方用中性交接句，不能默认写成「未通过」。
 *
 * @param message 闸门成员消息
 * @return 'pass' / 'fail' / undefined
 */
function gateVerdictOf(message: MaRoundMessage): 'pass' | 'fail' | undefined {
  const sources = [message.card.conclusion, message.card.answer]
  for (const raw of sources) {
    const text = (raw || '').trim()
    if (!text) {
      continue
    }
    // 只看句首，避免正文里引用「不通过」把已通过的检查误判成失败
    const match = /^(不通过|未通过|通过)\s*[：:，,]?/.exec(text)
    if (match) {
      return match[1] === '通过' ? 'pass' : 'fail'
    }
  }
  return undefined
}

/**
 * 方案主的短交接文案：按「上一位职责 → 下一成员」机械生成。
 *
 * <p>补课 / 复检不另编一套文案：后端交回时已经给出「未通过检查，交回 X」与
 * 「修复完成，交给 Y 复检」，这里原样复用；老数据缺这两句时按角色兜底。
 * 点选续跑时带上用户选的那一项；不为此再调一次模型，也不用路由卡充当交接。
 *
 * @param previous 上一位成员消息（含选项回执）
 * @param next     下一位成员消息
 * @param nextBucket 下一位的访次桶（补课 / 复检带 visit > 1）
 * @param prevGate 上一位是否闸门角色
 * @return 可展示的一句话
 */
function handoffTextOf(
  previous: MaRoundMessage,
  next: MaRoundMessage,
  nextBucket: MemberBucket,
  prevGate: boolean
): string {
  if (nextBucket.visit > 1) {
    const line = (nextBucket.routeText || '').trim()
    const verdict = prevGate ? gateVerdictOf(previous) : undefined
    /*
     * 这一次检查实际通过时，短句不能继续写「未通过」。
     * 机械复检句（「修复完成，交给…复检」/「重新检查 · …」）本身不写结论，保留原样；
     * 只有明说未通过的短句与这次结论冲突，才按实际结论改写。
     */
    if (verdict === 'pass') {
      if (line && isReworkHandoffLine(line) && !/未通过|不通过/.test(line)) {
        return line
      }
      return `检查通过，交给${next.title}`
    }
    // 打回 / 复检直接复用后端那句（同一套机械交接口径），老数据缺句时按角色兜底
    if (line && isReworkHandoffLine(line)) {
      return line
    }
    /*
     * 老数据缺机械句时不能凭「交棒方是检查」就写未通过：
     * 这一次检查可能实际是通过，短句与正文必须同口径。按闸门消息上的结论认。
     */
    if (prevGate) {
      if (verdict === 'fail') {
        return `未通过检查，交回${next.title}`
      }
      return `交给${next.title}继续`
    }
    return `修复完成，交给${next.title}复检`
  }
  const reply = (previous.choice?.reply || '').trim()
  const tail = reply ? `（${reply}）` : ''
  /*
   * 上一位已经失败 / 中止：不能再写「已完成」。
   * 现口径允许「有产物但终答失败仍往下交」（部分失败继续），但交接句必须写明未完成与原因，
   * 不能让同一屏出现「模型调用失败」的卡和「已完成，交给…」的交接。
   */
  const failure = (previous.card.errors || []).map((item) => (item || '').trim()).find((item) => !!item)
  if (failure) {
    return `${previous.title}未完成（${failure}），交给${next.title}`
  }
  // 有选项说明上一位是在等用户确认，用「已确认」；否则按普通完成处理
  const done = previous.choice ? '已确认' : '已完成'
  return `${previous.title}${done}${tail}，交给${next.title}`
}

/**
 * 这一轮是不是「方案本轮计划」的对话轮，而不是单 Agent P&E / 工作流。
 *
 * <p>三个来源，任一命中即算：
 * 1) 计划已带成员或光标（方案轮的正常形状）；
 * 2) 块上已经有方案身份（{@code scheme} / {@code scheme-main}）；
 * 3) 步骤块带 {@code planId}（方案派工坐标）。
 *
 * <p>为什么不能只看 {@code plan.cursor}：直播里方案身份帧先到、光标要等第一位成员开跑才到，
 * 只认光标会让这段空窗什么都不画。单 Agent / 工作流没有上面三条，仍走原有渲染。
 *
 * @param turn 本轮助手消息
 * @param plan 本轮计划；可空
 * @return true 表示走方案对话投影
 */
export function isMaRoundConversation(turn?: ChatTurn, plan?: TrialPlanView): boolean {
  if (!turn || turn.role !== 'assistant') {
    return false
  }
  if (plan && (plan.cursor || (plan.members || []).length > 0)) {
    return true
  }
  for (const block of turn.blocks || []) {
    const kind = block.participantKind || ''
    if (kind === 'scheme' || kind === 'scheme-main') {
      return true
    }
    if (block.step && block.step.planId) {
      return true
    }
  }
  return false
}

/**
 * 冻结快照里的 STEP 状态 → 规划条展示态。
 *
 * <p>冻结那一刻还没走完的成员就停在原来的位置：RUNNING / RETRYING 仍是进行中，
 * 没有 STEP 的仍算等待，不会被后面的复检、回修换成已完成。
 *
 * @param state 成员步骤状态；缺省表示还没有任何 STEP
 * @return 规划条展示态
 */
function frozenProgressStateOf(state?: string): MaRoundProgressStep['state'] {
  switch ((state || '').trim().toUpperCase()) {
    case 'DONE':
      return 'done'
    case 'FAILED':
      return 'error'
    case 'RUNNING':
    case 'RETRYING':
      return 'current'
    default:
      return 'pending'
  }
}

/**
 * 第一轮规划条的投影：确认补人后读冻结快照，确认之前按开场计划自己的进度显示。
 *
 * <p>序号恒按开场顺序 1..N：补上的人被挡在外面，不能因为它占了最新成员表里的位置
 * 就把后面的人顶成 1、3。确认补人那一刻的状态已经冻结，之后不再跟着执行改。
 *
 * @param plan          最新计划帧合并后的视图
 * @param ordered       按最新成员表排好的首次上场桶（计划顺序）
 * @param addedTitleSet 动态补上的成员展示名
 * @param stateOf       单个成员的进度态判定（与重排路线共用）
 * @return 规划条步骤
 */
function openingProgressOf(
  plan: TrialPlanView,
  ordered: MemberBucket[],
  addedTitleSet: Set<string>,
  stateOf: (bucket?: MemberBucket) => MaRoundProgressStep['state']
): MaRoundProgressStep[] {
  const frozen = plan.openingBar
  if (frozen?.stepStates && frozen.members?.length) {
    /*
     * 确认补人之后：人数、顺序、序号、状态全部停在确认那一刻。
     * 状态按成员 key 读（大小写不敏感兜底），不读最新光标 / 最新访次。
     */
    const lower = new Map<string, string>()
    for (const [key, value] of Object.entries(frozen.stepStates)) {
      lower.set(key.trim().toLowerCase(), value)
    }
    return frozen.members
      .map((member, index) => {
        const key = (member.key || '').trim()
        return {
          seq: index + 1,
          title: (member.title || key).trim(),
          state: frozenProgressStateOf(frozen.stepStates?.[key] ?? lower.get(key.toLowerCase()))
        }
      })
      .filter((step) => !!step.title)
  }
  // 确认补人之前：仍按开场计划自己的进度显示；补上的人不画，序号按开场顺序重排
  return ordered
    .filter((bucket) => !addedTitleSet.has(bucket.title))
    .map((bucket, index) => ({
      seq: index + 1,
      title: bucket.title,
      state: stateOf(bucket)
    }))
}

/**
 * 构建方案本轮计划的对话投影。
 *
 * <p>返回 undefined 表示这一轮不是方案计划（没有方案身份 / 没有成员），
 * 调用方应继续走原有渲染，单 Agent P&E 与工作流因此完全不受影响。
 * 直播里计划帧可能晚于方案身份帧到达：这一段没有开场交接句，先不产出方案主卡，
 * 计划到了再原位补进度行与成员卡，绝不画一张只有头像与「方案」标签的空卡。
 *
 * @param input 本轮助手消息、计划与形象解析
 * @return 对话投影；非方案计划时 undefined
 */
export function buildMaRoundConversation(input: MaRoundConversationInput): MaRoundConversation | undefined {
  const { turn, plan } = input
  if (!turn || turn.role !== 'assistant') {
    return undefined
  }
  /*
   * 方案运行页（虚拟根）没有方案身份块：调用方用 expectScheme 补「这一轮一定是方案轮」。
   * 只放宽准入，不跳过下面的名单 / 入口名判定，绝不凭空造一张头。
   */
  if (!isMaRoundConversation(turn, plan) && input.expectScheme !== true) {
    return undefined
  }
  const titles = plan ? memberTitlesOf(plan) : []
  // 计划在、但既没有成员也没有步骤：不是方案轮，交回原有渲染
  if (plan && !titles.length) {
    return undefined
  }
  /*
   * 计划带步骤却没有成员名单：单 Agent P&E / 工作流的步骤计划，
   * 即使同一轮里出现了方案身份块也不投影，仍走原来的计划卡与执行步骤。
   */
  if (plan && !(plan.members || []).length) {
    return undefined
  }
  /*
   * 中栏分块门槛：新本轮计划、且按 dependsOn 算出的线路里真有并行支路时才写线路标记。
   * 一条先后链 / dependsOn 没写全的假多路在这里已收成一段主轴，
   * 单线、旧计划、单 Agent、工作流都拿不到 laneMeta，后续渲染与改前一致。
   */
  const laneMeta = plan ? laneMetaOf(plan) : undefined
  const memberTitles = new Set(titles)
  const gateTitles = new Set<string>()
  for (const member of (plan && plan.members) || []) {
    const title = (member.title || '').trim()
    if (title && (member.role || '').toUpperCase() === 'GATE') {
      gateTitles.add(title)
    }
  }
  /*
   * 本名只认真实署名，顺序固定：
   * 1) 方案身份块 / 主交接块上的 Agent 名；
   * 2) 「路由到 X」里不属于名单成员的方案外壳名；
   * 3) 虚拟根试跑时，入口帧上的名字（仅当入口身份与计划同属一个方案）。
   * 都不用角色词「方案主」充数；全取不到时留空，由卡片按名字兜底，不能拿错名字顶上。
   */
  const schemeName =
    displayNameOf(input.mainName || '')
    || schemeMainNameOf(turn.blocks || [], memberTitles)
  const mainName =
    schemeName
    || (plan
      ? (entryIsOwnScheme(turn, plan, schemeName) ? displayNameOf(turn.entryParticipantName || '') : '')
      : displayNameOf(turn.entryParticipantName || ''))
  /*
   * 连方案名都认不出来、计划也还没到（只有网关身份）：等下一帧，不硬造一张空头。
   * 计划已在时即使这一帧的存储里没留下方案身份块，也照常投影：
   * 标题留空好过整段方案对话消失（成员卡与进度仍要在原位）。
   */
  if (!mainName && !plan) {
    return undefined
  }
  /*
   * 计划还没到时没有步骤号可对齐：用轮 key 兜底，保证这一拍出来的方案头
   * 与随后的计划帧不会因为 key 变化把整行卸载重建。
   */
  const planId = ((plan && plan.planId) || '').trim() || `ma-live:${turn.key}`
  /** 每位成员的第一次上场桶（计划顺序；进度行与开场拿它） */
  const primary = new Map<string, MemberBucket>()
  /** 每位成员的全部访次（按创建顺序；末位即当前这一次） */
  const visitsByTitle = new Map<string, MemberBucket[]>()
  /** 真正上过场的访次（按事件顺序；交回 / 复检会插在同一位成员的后面） */
  const visits: MemberBucket[] = []
  const ordered: MemberBucket[] = []
  titles.forEach((title, index) => {
    const bucket = newBucket(title, index + 1, 1, gateTitles.has(title))
    primary.set(title, bucket)
    visitsByTitle.set(title, [bucket])
    ordered.push(bucket)
  })

  // 当前说话人：身份块 / 路由行决定；正文、工具、选项按它归属
  let owner = ''
  /** 当前访次：同一成员第二次上场时切到新桶，正文才不会并回第一次的消息 */
  let currentVisit: MemberBucket | undefined
  /** 最近一次真正说过话的成员：没有身份的零散错误挂到它身上，避免丢内容 */
  let lastVisit: MemberBucket | undefined
  /** 连成员都归不上的失败（计划刚开始就出错）：单独挂一条方案主说明，不能吞掉 */
  const looseErrors: string[] = []
  /** 方案主「主及时纠错」的短交接（按事件顺序） */
  const mainNotes: MainNoteEvent[] = []
  /**
   * 已出现的判定短句：参与者 id → 短句。
   *
   * <p>判定思考与短句是两条独立帧，并行时中间可能插进另一路的正文 / 路由；
   * 只靠「紧随其后」认领会把思考丢掉。按 id 回认，短句晚到或中间被别的块打断时仍能挂上。
   */
  const mainNoteById = new Map<string, MainNoteEvent>()
  /** 正在接收思考的那条主交接；下一条交接或成员块到达时断开 */
  let pendingMain: MainNoteEvent | undefined
  /**
   * 一张选项卡该挂到哪条方案主短句（固定三步顺序，命中即返回）。
   *
   * <p>1) 成员访次由调用方的成员分支先命中：成员自己的卡挂成员卡，不在这里往后兜底；
   * 2) 短句精确身份：直播 / 回放里卡与短句共用身份时直接对上；短句块丢了身份时，
   *    紧随其后的那条短句（{@link pendingMain}）也算精确认领；
   * 3) 提议短句兜底：卡借到父方案身份、或整条身份帧都没带上时，回落到
   *    「读到这张卡为止已经出现、还没有选项的加人提议短句」——父方案归属帧插在
   *    提议短句与确认卡之间，也必须能挂回这条短句。
   *
   * @param block 选项块
   * @return 命中的短句；三步都不成立时 undefined（调用方按原口径丢弃）
   */
  const noteOfChoice = (block: AssistantBlock): MainNoteEvent | undefined => {
    // 2) 精确身份：同一 id 的短句（903 这种卡借到短句自己身份的形状）
    const id = (block.participantId || '').trim()
    const exact = id ? mainNoteById.get(id) : undefined
    if (exact) {
      return exact
    }
    // 短句块丢了身份、卡紧随其后到达：沿用现有的「紧随其后」认领口径
    if (pendingMain) {
      return pendingMain
    }
    /*
     * 3) 只有还在等人选的待选卡才兜底：点选回执（无选项、带答复）不是待选卡，
     * 既不能另挂一张，也不能把已有回执挪走。
     */
    if (!block.choice || block.choice.waiting !== true) {
      return undefined
    }
    /*
     * 从后往前取最后一条提议短句：mainNotes 只收已经读到的短句，所以「已经出现」按
     * 读到这张卡为止算，不拿整轮最后一条倒挂。最后一条提议上已经有选项时不再往前找旧提议，
     * 避免把卡挂到上一版提议上。
     */
    for (let i = mainNotes.length - 1; i >= 0; i -= 1) {
      const note = mainNotes[i]
      if (!(note.participantId || '').includes(ADD_PROPOSE_KEY)) {
        continue
      }
      return note.choice ? undefined : note
    }
    return undefined
  }
  /**
   * 「交回 / 再补一轮」判定之后，等待兑现的新访次：成员展示名 → 登记信息。
   *
   * <p>为什么不读到短句就开卡：短句只是判定，这位成员未必再上场（整轮被停下 / 用户取消），
   * 先开卡会凭空多一张空卡。只有真又收到他自己的内容时才切开。
   * 也不能靠成员自己的上场行：直播里同一 id 不会再发 begin（出站层按 id 去重），
   * 重新上场时那条「存在严重偏离，交回 X」路由帧还常与短句同文被去重，访次切不出来。
   */
  const pendingReworkVisits = new Map<string, {
    /** 交回 / 再补一轮的原句，作为新访次的机械交接行 */
    routeText: string
    /** 把活交回来的那位（同路最近一次上场），沿用机械交接口径 */
    cameFrom: string
    /** 登记时这位成员所在的那一版；中途已有新访次说明机械上场行先切过，不再重复切 */
    from: MemberBucket
    /**
     * 方案主判定短句；机械打回行（「未通过检查，交回 X」）没有对应短句，故可空。
     * 真正切开时给它打标，落点固定在交回前那一版。
     *
     * <p>返工步骤的开场交回路由会再登记同一次待切开的访次，必须把这个指针留下。
     * 丢掉之后切不开标，投影会把锚在同一成员后一次上场的这句判定当成晚到，退回上一版。
     */
    note?: MainNoteEvent
    /**
     * 这一处返工已经由方案主判定短句署过话：切出的新访次不再补同文机械交接。
     *
     * <p>返工步骤自己的路由行会在成员 begin 前再登记一次同一个目标（固定用第一版措辞，
     * 第二次起与判定句不同文）。它没有新的判定，不能把这条「已署话」标记冲掉，
     * 否则切出的新访次前面会多出一张「存在严重偏离，交回 X」的无依据方案卡。
     *
     * <p>与 {@link note} 分开：短句的显示落点仍只看它第一次登记的那一版，
     * 不因为路由行重复登记而改写。
     */
    signedByNote?: boolean
  }>()
  /**
   * 前面已经由方案主署过话、不能再补机械交接的访次。
   *
   * <p>两种来源走同一套抑制：交回 / 再补一轮切开的下一版，以及已经交过卷的成员
   * 被对齐判定再次派工时新开的那一版。多路交错时上一条渲染出来的可能是另一条线的人，
   * 只按「上一条消息」判断会漏掉这层抑制，于是补出「修复完成，交给复检」这种并没有发生的句子。
   */
  const splitVisitBuckets = new Set<MemberBucket>()
  /** 本轮计划收口；同一轮只留最后一张，且必须对得上当前计划 */
  let closing: RoundClosing | undefined
  /**
   * 方案主自己的过程块（规划 / 分流判定）。
   *
   * <p>只归方案头卡：入口交出后、第一位成员上场前，无成员归属的 reasoning / tool
   * 都是方案主这一层的思考；不能丢，也不能并进成员卡。
   */
  const schemeBlocks: AssistantBlock[] = []
  /**
   * 各参与者自己的过程块（参与者 id → 块）。
   *
   * <p>只给收口卡兜底用：综述的思考若以 reasoning 块先到（直播增量 / 旧数据里没有
   * {@code modelThinking} 字段），收口卡仍要能放出「思考与工具执行过程」。
   * 兜底只用这里真实收到的块，没有就保持无折叠，不补文案。
   */
  const processById = new Map<string, AssistantBlock[]>()
  /** 收口身份的参与者 id；用来把它的过程块找回来 */
  let closingParticipantId = ''
  /**
   * 是否已经进入方案层。
   *
   * <p>正常入口轮要等方案身份行到达才打开；直接对方案开跑时入口身份就是方案自己，
   * 时间线里没有独立的方案身份行，从一开始就归方案主。
   */
  let schemeOpen = entryIsOwnScheme(turn, plan, schemeName)

  /**
   * 把访次登记进事件顺序。
   *
   * @param bucket 访次桶
   * @return 同一个桶
   */
  const ensure = (bucket: MemberBucket): MemberBucket => {
    if (!visits.includes(bucket)) {
      visits.push(bucket)
    }
    return bucket
  }

  /**
   * 该成员当前那一次上场。
   *
   * @param title 成员展示名
   * @return 末位访次；成员不存在时 undefined
   */
  const lastVisitOf = (title: string): MemberBucket | undefined => {
    const list = visitsByTitle.get(title)
    return list && list.length ? list[list.length - 1] : undefined
  }

  /**
   * 按参与者 id 找最近一次上场。
   *
   * <p>为什么还要这一路：补课 / 复检时后端不再重发 begin 帧（同一 id 已登记），
   * 直播里只推一条归属帧，块上可能只带 id、没带展示名。只按名字认人时，
   * 这类块会退回「上一条路由指向的人」，把第二次上场的思考错挂到别人身上。
   * 同一位成员多次上场共用同一个 id，因此取访次最大的那一次。
   *
   * @param participantId 参与者 id（可空）
   * @return 命中的访次；没有时 undefined
   */
  const visitOfParticipantId = (participantId: string): MemberBucket | undefined => {
    const id = (participantId || '').trim()
    if (!id) {
      return undefined
    }
    let hit: MemberBucket | undefined
    for (const list of visitsByTitle.values()) {
      for (const bucket of list) {
        if (bucket.participantId === id && (!hit || bucket.visit >= hit.visit)) {
          hit = bucket
        }
      }
    }
    return hit
  }

  /**
   * 目标成员所在线路里最近一次上场的访次。
   *
   * <p>二次上场的交棒方要从「这一路」里找，而不是投影里紧挨着的上一条消息：
   * 直播两路并行时，另一路的成员块可能正好插在交回句前面。同路里最后上场的那位
   * 才是真正把活交回来的人（打回是闸门，复检是刚修复完的成员）。
   *
   * @param title 即将再次上场的成员名
   * @return 同路最近访次；单线 / 认不出线路时 undefined
   */
  const laneMateBeforeOf = (title: string): MemberBucket | undefined => {
    const lane = laneMeta?.byTitle.get((title || '').trim())?.index
    if (lane === undefined) {
      return undefined
    }
    let hit: MemberBucket | undefined
    for (const visit of visits) {
      if (laneMeta?.byTitle.get(visit.title)?.index === lane) {
        hit = visit
      }
    }
    return hit
  }

  /**
   * 为同一成员开一个新访次（补课 / 复检）。
   *
   * @param title     成员展示名
   * @param routeText 机械交接行（可为空）
   * @param cameFrom  把活交回来的那位（同路最近一次上场；可空）
   * @return 新访次桶
   */
  const openVisit = (title: string, routeText: string, cameFrom = ''): MemberBucket => {
    const list = visitsByTitle.get(title)
    const base = list && list.length ? list[0] : undefined
    const bucket = newBucket(title, base ? base.seq : 0, list ? list.length + 1 : 1, base?.gate === true)
    if (routeText) {
      bucket.routeText = routeText
    }
    if (cameFrom) {
      bucket.cameFrom = cameFrom
    }
    if (base?.participantId) {
      // 同一 route_key 的参与者 id 稳定；沿用后卡片的排查口径不变
      bucket.participantId = base.participantId
    }
    if (list) {
      list.push(bucket)
    } else {
      visitsByTitle.set(title, [bucket])
    }
    return ensure(bucket)
  }

  for (const block of turn.blocks || []) {
    if (block.kind === 'plan' || block.kind === 'step') {
      continue
    }
    /*
     * 方案收口是一条助手 JSON，身份 id 以 ma-close- 开头（直播助手帧不带种类）。
     * 对得上当前计划才留下；对不上的（别的层）直接吃掉，不能挂进成员正文。
     * 成员卡上的文件块不在这里处理，仍按原路径进各自的卡。
     */
    const roundClosing = readRoundClosing(block)
    if (roundClosing) {
      const currentPlanId = ((plan && plan.planId) || '').trim()
      if (!currentPlanId || roundClosing.planId === currentPlanId) {
        closing = roundClosing
        // 收口卡的思考兜底要按这条身份取块：JSON 里没有 modelThinking 时用它
        closingParticipantId = (block.participantId || '').trim()
      }
      continue
    }
    /*
     * 按参与者 id 留一份过程块副本：收口身份（ma-close-…）的思考可能先以 reasoning 块
     * 到达，本函数后面会把这些块的归属吞掉；收口卡在 modelThinking 为空时要靠它们
     * 补出折叠（只认真实到达的块，没有就不画）。
     */
    {
      const ownerId = (block.participantId || '').trim()
      if (ownerId && (block.kind === 'reasoning' || block.kind === 'tool')) {
        const kept = processById.get(ownerId)
        if (kept) {
          kept.push(block)
        } else {
          processById.set(ownerId, [block])
        }
      }
    }
    /*
     * 方案主自己的判定过程不挂成员卡：方案头只呈现身份、名单进度、开场交接与规划思考。
     * 入口判定过程归入口段，不在这里收编；方案层内没有成员归属的过程块见下面的
     * schemeBlocks 分支，不会凭空造成员消息，也不会把整段直播让成空白。
     */
    /*
     * 直播里下一位成员的派工行（「本轮计划 N/M · X」「动态补人 3/3 · X」）偶尔会沿用上一条方案主身份到达。
     * 它（以及交回 / 复检 / 重新检查这类机械交接行）不是方案主的话，而是成员上场行：
     * 这里把身份摘掉，让下面的普通路由分支按正文认人，避免在判定短句后再多出第二条方案主消息。
     *
     * <p>判定短句本身（「无严重偏离，交给 X」等）必须留在这条分支里：那三句才是方案主的话，
     * 摘掉身份会被当成成员二次上场，判定思考也就挂不回去了。
     */
    const handoffLine = block.kind === 'route' && isMemberHandoffLine(block.text || '')
    const dispatchLine = block.kind === 'route' && isChildDispatchLine(block.text || '')
    const misattributedDispatch = handoffLine
      && !isMainJudgmentLine(block.text)
      && (block.participantKind || '') === 'scheme-main'
    const participantKind = misattributedDispatch ? '' : (block.participantKind || '')
    const blockParticipantName = misattributedDispatch ? '' : (block.participantName || '').trim()
    const blockParticipantId = misattributedDispatch ? '' : (block.participantId || '').trim()
    /*
     * 主及时纠错的短交接：后端用一个独立的参与者类型（scheme-main）推出「短句 + 判定思考」。
     * 它不建成员访次、不改进度行；先按类型拦下，不能让下面按「交回…」认人的分支
     * 把它当成闸门打回而另起访次。思考只收同一 id 的块，前后两条交接不会串。
     *
     * <p>直播里这条 route 偶尔会丢身份：begin 帧与短句帧挨得太近、或下一位的派工行
     * 抢了上一条方案主身份，块上就没有 participantKind。三类判定文案里只有
     * 「无严重偏离，交给 X」不与成员自己的路由行撞车：成员上场行只会是「路由到 …」
     * 「本轮计划 N/M · …」，打回 / 复检行是「交回 …」「… 再补一轮」，那两句本身就是
     * 成员访次的上场行，必须留给下面的机械分支认人。因此只把对齐短句按正文兜一层：
     * 开关开着时这句判定绝不能因为块上缺身份就退化成机械交接。
     */
    const judgmentRoute = block.kind === 'route'
      && !dispatchLine
      && isAlignedHandoffText(block.text)
    /*
     * 判定思考归口：紧随判定短句到达的过程块，只要没有别人的参与者 id（空 id，或与短句同一个 id），
     * 就是这条短句的判定思考。直播里短句块偶尔丢身份、思考块却仍带短句的 id：只看块上的 kind
     * 会把这段思考一起丢掉，直播与回放就不一致了。
     */
    if ((block.kind === 'reasoning' || block.kind === 'tool') && blockParticipantId) {
      /*
       * 先按参与者 id 回认：并行时另一路的正文 / 路由可能插在短句与思考之间，
       * 仅靠 pendingMain 的「紧随其后」会在这里断开。id 是后端为每条判定单独生成的，
       * 对得上就一定是这条短句的思考，不会串到成员或相邻判定。
       */
      const ownerNote = mainNoteById.get(blockParticipantId)
      if (ownerNote) {
        ownerNote.blocks.push(block)
        continue
      }
    }
    if (pendingMain && (block.kind === 'reasoning' || block.kind === 'tool')
      && (participantKind === 'scheme-main'
        || !blockParticipantId || blockParticipantId === pendingMain.participantId)) {
      /*
       * 判定思考只收同一 id 的块，前后两条交接不会串；但直播里思考帧偶尔沿用方案主
       * 自己的 id（不是短句 id），只按 id 对会把这段真实思考丢给方案头。方案主判定类型
       * 是短句专用的，仍在待认领状态时按「紧随短句」挂回这条短句。
       */
      pendingMain.blocks.push(block)
      continue
    }
    if (participantKind === 'scheme-main' || judgmentRoute) {
      const text = (block.text || '').trim()
      /*
       * 动态补人的确认卡与短句同一归属：它就是这条短句下面的一次停等，直接挂回短句，
       * 不造成员访次。身份可能借到父方案，按 {@link noteOfChoice} 的三步归口认。
       */
      if (block.kind === 'choice' && block.choice) {
        attachChoiceToNote(noteOfChoice(block), block.choice, lastVisit)
        continue
      }
      if (block.kind === 'route') {
        if (text) {
          /*
           * 后端在严重偏离时把判定依据接在短句后面空一行下发；这里先拆开：
           * 短句继续用于落点 / 机械交接判定，依据只放在短句下面展示。
           */
          const noteParts = splitMainNoteText(text)
          const noteLine = noteParts.text
          /*
           * 同一句方案主短句紧跟着又来一次：不另起第二张方案卡。
           *
           * <p>为什么会出现：后端在「严重偏离」时把判定短句同时当成返工那一步自己的路由行下发，
           * 两帧文案只差后面那段依据。回放里成员身份帧先到，后一条按成员交接落地并被折叠
           * （见 {@link isMemberHandoffLine} 分支）；直播里这条路由早于成员身份帧到达，
           * 身份仍挂在判定卡上，就走到这里被画成第二张方案卡。同一句判定只该出现一次，
           * 所以两帧之间还没有任何成员内容（{@link pendingMain} 仍是这张判定卡，且没有被
           * 后面的成员块清掉）时，把后一条当成同一句的重复帧：依据缺了才补，卡片不新建。
           *
           * <p>第二次及以后的返工，判定句换成「仍有严重偏离，请 X 再修复一轮」，
           * 返工步骤的路由行却仍用第一版「存在严重偏离，交回 X」，文案对不上但不是新判定。
           * {@link isReworkStepRouteEcho} 按「紧前判定还没被成员内容清掉 + 同一个人 + 第一版措辞」
           * 认出这一步，同样不新建卡片；真正的第二次判定前面一定隔着正文或思考，不会命中。
           *
           * <p>对齐交接（「无严重偏离，交给 X」）不会紧跟同文路由行，也不受影响。
           */
          if (pendingMain && (pendingMain.text === noteLine
            || isReworkStepRouteEcho(pendingMain, noteLine))) {
            if (!pendingMain.reason && noteParts.reason) {
              pendingMain.reason = noteParts.reason
            }
            const dupOwnerId = (block.participantId || '').trim()
            if (dupOwnerId && !pendingMain.participantId) {
              pendingMain.participantId = dupOwnerId
              mainNoteById.set(dupOwnerId, pendingMain)
            }
            continue
          }
          /*
           * 落点口径：交回 / 再补一轮点名的就是刚交卷的这位；对齐交接的落点是本轮计划里的
           * 直接前置。两路交错时「最近一条有内容的消息」可能是另一条线的人，不能直接拿它当锚，
           * 否则短句会跟错线路块，后面的机械交接抑制也会跟着失效。
           */
          const noteTarget = isMainJudgmentText(noteLine) ? mainJudgmentTargetOf(noteLine, titles) : undefined
          let noteAnchor = lastVisit
          if (noteTarget && isAlignedHandoffText(noteLine) && plan) {
            const deps = dependencyTitlesOf(plan, noteTarget)
            const depVisit = deps.length
              ? [...visits].reverse().find((visit) => deps.includes(visit.title.trim()))
              : undefined
            if (depVisit) {
              noteAnchor = depVisit
            }
          } else if (noteTarget) {
            // 交回 / 再补：点名的这位刚刚交卷，锚点按他找，不能停在另一条线
            noteAnchor = lastVisitOf(noteTarget) || lastVisit
          }
          const note: MainNoteEvent = {
            anchor: noteAnchor,
            text: noteLine,
            ...(noteParts.reason ? { reason: noteParts.reason } : {}),
            blocks: [],
            participantId: (block.participantId || '').trim()
          }
          mainNotes.push(note)
          if (note.participantId) {
            mainNoteById.set(note.participantId, note)
          }
          /*
           * 交回 / 再补一轮点名的就是刚交卷的这位：他接下来说的话属于同一人的下一版。
           * 这里只登记，不立刻开卡——短句可能只是判定、这位未必再上场，先开卡会多一张空卡；
           * 真正切开要等后面确实收到他自己的内容（见循环里的待兑现分支）。
           * 「无严重偏离，交给 X」是交给下一位，不登记，不能因此把同一位再切一版。
           * 上一版没有内容时也不登记：他本来就该继续用第一版，不凭空多一张卡。
           */
          if (noteTarget && !isAlignedHandoffText(noteLine)) {
            const from = lastVisitOf(noteTarget)
            if (from && hasContent(from)) {
              pendingReworkVisits.set(noteTarget, {
                routeText: noteLine,
                cameFrom: (laneMateBeforeOf(noteTarget)?.title || '').trim(),
                from,
                note,
                // 这一版已经由这条判定署过话：切出的新访次不再补同文机械交接
                signedByNote: true
              })
            }
          }
          /*
           * 紧随其后的过程块先认领成这条短句的判定思考，真正的归属由上面的归口按参与者 id 核；
           * 下一位成员的思考带的是他自己的 id，不会被搬到短句下面。
           */
          pendingMain = note
        }
        continue
      }
      // 其余过程块已由上面的判定思考归口处理；这里只吞掉不属于任何短句的方案主过程帧
      continue
    }
    pendingMain = undefined
    /*
     * 方案身份行到达即打开方案层：此后无成员归属的思考归方案主。
     * 用 participantKind 判定而不是正文，回放里方案身份帧不带「路由到」也能认出来。
     */
    if (participantKind === 'scheme' && !memberTitles.has(blockParticipantName)) {
      schemeOpen = true
    }
    if (block.kind === 'route') {
      const routeText = (block.text || '').trim()
      /*
       * 补课 / 复检：方案主把同一位成员再次带上场。
       * 这一行在直播里没有参与者身份、在回放里是独立 route 事件，所以先按文案认人，
       * 再只在「上一访次已有内容」时另起一条消息——回放 begin 占位不会造成重复切分。
       */
      const handoffTarget = gateHandoffTargetOf(routeText, titles)
      if (handoffTarget) {
        const last = lastVisitOf(handoffTarget)
        // 交棒方从「这一路」里取，不能拿事件流里紧挨着的上一条（可能是另一路的成员）
        const cameFrom = (laneMateBeforeOf(handoffTarget)?.title || '').trim()
        // 登记前的待兑现记录：同一次返工的路由行会再来一次，沿用短句指针和已署话标记
        const previousPending = pendingReworkVisits.get(handoffTarget)
        if (last && hasContent(last)) {
          /*
           * 只登记待兑现，不在这里开卡。
           *
           * <p>这一行只是「方案主把活交回这位」，本身不是他的新一版；立刻开卡会先出现
           * 一张只有头像和名字的空卡，等正文 / 思考到达才填上。直播里这中间还有几十个
           * token 的时长，看着就像「打回后这位什么都没说」；他这次其实没再上场（整轮被
           * 停下 / 闸门改判）时，空卡还会一直留到回放里。
           *
           * <p>真正的切分点放在他自己的内容到达时（见下方 pendingReworkVisits 分支）：
           * 有正文就有卡，没正文就没卡，直播与回放读同一份块得到同一条顺序。
           * 交回前的机械交接文案仍记在 routeText 上，切出来的新访次照旧配一条短交接。
           */
          /*
           * 同一次返工的步骤路由行：判定短句已经登记过「下一访」，这一行只是成员上场前
           * 再带一次开场交回措辞。同一访次上必须把短句指针和「已为下一访签过字」一起留下。
           *
           * <p>指针丢掉之后，真正切开下一访时打不上 {@code splitVisit}。投影会把锚在
           * 同一成员后一次上场的这句判定当成晚到，退回上一版：两句判定挨到一起，
           * 它后面的两次交付都排到两句后面。留下指针只为了切开时给原短句打标，
           * 不改它的正文，也不把这条路由行另画成方案卡。
           * 访次已经换过（{@code from} 对不上）则不沿用，避免把更早一句绑到后一次返工上。
           */
          const samePendingVisit = previousPending?.from === last
          pendingReworkVisits.set(handoffTarget, {
            routeText,
            cameFrom,
            from: last,
            ...(samePendingVisit && previousPending?.note ? { note: previousPending.note } : {}),
            ...(samePendingVisit && previousPending?.signedByNote === true
              ? { signedByNote: true }
              : {})
          })
        } else if (last) {
          // 这一版还没留下任何内容：直接沿用，它就是这一行要带上场的那次
          if (routeText) {
            last.routeText = routeText
          }
          if (blockParticipantId && !last.participantId) {
            last.participantId = blockParticipantId
          }
          if (block.closed) {
            last.closed = block.closed
          }
          const conclusion = (block.conclusion || '').trim()
          if (conclusion) {
            last.conclusion = conclusion
          }
          ensure(last)
          currentVisit = last
          lastVisit = last
        }
        // 后续块按名字认这位成员；内容到达时才真正切成新访次
        owner = handoffTarget
        // 成员已上场：后续无主过程块不能再当成方案主规划思考
        schemeOpen = false
        continue
      }
      /*
       * 派工行被误贴方案主身份时，名字已经从块上摘掉，这里只按正文认人；
       * 正常行仍优先用身份帧带的展示名。
       */
      const name = blockParticipantName || memberNameOfRoute(routeText)
      owner = name && memberTitles.has(name) ? name : ''
      const hit = owner ? lastVisitOf(owner) : undefined
      /*
       * 这一位上一访已经交过卷，这条又是新的上场行（「本轮计划 N/M · X」/「路由到 X」）。
       *
       * <p>对齐判定（「无严重偏离，交给 X」）只决定短句画在哪一次交卷后面，不负责开访次。
       * 若这里继续复用同名的最后一访，这次执行的思考、工具和正文会接到这个成员更早一次上场的末尾。
       * 上一访还没交卷时仍复用：计划预建的第一访、同一次上场里 begin 占位刚写上终态、
       * 或刚刚切开而正文还没到的空桶，都不能再开一张。终态单独不算交卷。
       *
       * <p>交回 / 复检已经把下一访登记在 {@link pendingReworkVisits} 里时，不在这里开。
       * 正文到达时由那条登记切开，机械交接文案才能留在新卡前面；这里再开会把复检句丢掉，
       * 或把还没执行的空访当成又一次上场。
       * 空路由、只带终态的收口帧不是上场行，落到下面的复用，把失败原因留在已有正文那一访。
       */
      if (hit && visitDelivered(hit) && isMemberEntryLine(routeText)) {
        const pending = pendingReworkVisits.get(owner)
        if (!(pending && pending.from === hit)) {
          const split = openVisit(owner, '', (laneMateBeforeOf(owner)?.title || '').trim())
          if (blockParticipantId) {
            split.participantId = blockParticipantId
          }
          if (block.closed) {
            split.closed = block.closed
          }
          const splitConclusion = (block.conclusion || '').trim()
          if (splitConclusion) {
            split.conclusion = splitConclusion
          }
          // 对齐判定已经把话交过来了：这一访不再补「修复完成，交给复检」
          splitVisitBuckets.add(split)
          currentVisit = split
          lastVisit = split
        }
        schemeOpen = false
        continue
      }
      if (hit) {
        hit.started = true
        // 首次上场的访次也要按事件顺序登记：否则补课 / 复检的新访次会排到它前面
        ensure(hit)
        if (blockParticipantId) {
          hit.participantId = blockParticipantId
        }
        if (block.closed) {
          hit.closed = block.closed
        }
        const conclusion = (block.conclusion || '').trim()
        if (conclusion) {
          hit.conclusion = conclusion
        }
        currentVisit = hit
        lastVisit = hit
        // 成员的派工路由已到：方案主规划段结束
        schemeOpen = false
      }
      continue
    }
    const name = blockParticipantName || owner
    /*
     * 方案主判定「交回 X / 请 X 再补一轮」之后，X 的下一次内容必须另起一张卡。
     *
     * <p>为什么在这里切：直播里同一 id 不会再发 begin（出站层按 id 去重），重新上场时那条
     * 而同文路由帧又常被当成重复帧吞掉，访次切不出来；按这位成员自己的内容到达来切，
     * 直播、收尾合并、刷新回放读同一份块就得到同一条顺序。
     * 只在「还停在交回前那一版」时切：中途若机械上场行已经开过新访次，不再切第二刀。
     * 「无严重偏离，交给 X」不登记，不会走到这里。
     */
    /*
     * 认人顺序：块上带的展示名 → 参与者 id → 「刚被交回的那一位」（交回行已把 owner 指过去）。
     * 最后一档兜的是「直播过程块连 id 都丢了」的脏帧：那一帧本来就按 owner 归给这位成员，
     * 不在这里认出来，返工内容就会并回交回前那一版，新卡又是空的。
     */
    const reworkTitle = (name && memberTitles.has(name))
      ? name
      : (visitOfParticipantId(blockParticipantId)?.title
        || (owner && pendingReworkVisits.has(owner) ? owner : ''))
    const pendingRework = reworkTitle ? pendingReworkVisits.get(reworkTitle) : undefined
    if (pendingRework && reworkTitle) {
      pendingReworkVisits.delete(reworkTitle)
      if (lastVisitOf(reworkTitle) === pendingRework.from) {
        const split = openVisit(reworkTitle, pendingRework.routeText, pendingRework.cameFrom)
        if (pendingRework.note) {
          pendingRework.note.splitVisit = true
        }
        /*
         * 由判定短句署过话的这一版，渲染时不再补同文机械交接。
         * 短句指针用来在切开时给原判定打上「已为下一访签字」；已署话标记挡住同文机械卡。
         * 返工步骤的开场交回路由必须把两样都留下。只剩标记时仍不补机械卡。
         */
        if (pendingRework.note || pendingRework.signedByNote) {
          splitVisitBuckets.add(split)
        }
        // 当前这一块就属于新访次：下面的归属解析要落到新卡，不能并回交回前那一版
        currentVisit = split
        lastVisit = split
      }
    }
    /*
     * 归属先按名字，再按参与者 id：打回后的补课 / 复检，后端不会重发 begin 帧，
     * 直播里的过程块可能只带 id、没带展示名。只按名字认人时这类块会被丢给
     * 「上一条路由指向的人」，第二次上场的思考就挂错了地方（或整个没了）。
     */
    const bucket = (name ? lastVisitOf(name) : undefined) || visitOfParticipantId(blockParticipantId)
    if (!bucket) {
      /*
       * 动态补人的确认卡挂在方案主的提议短句下：它问的是「要不要补人」，不占任何成员访次
       * （新人确认前还没上场）。身份可能借到父方案（提议短句与卡之间插了一条父方案归属帧），
       * 按 {@link noteOfChoice} 的三步归口认回来，加人环节才读成
       * 「准备补谁 → 这一版名单 → 补不补」，而不是飘到上一位交卷成员卡里。
       */
      if (block.kind === 'choice' && block.choice
        && attachChoiceToNote(noteOfChoice(block), block.choice, lastVisit)) {
        continue
      }
      /*
       * 方案层过程块：回放里思考事件没有参与者身份，直播里方案主的过程块署名是方案名，
       * 都归不到成员访次。这些是方案主自己的规划 / 判定推理，必须挂回方案头卡；
       * 入口层的推理不在此列（入口段单独投影，schemeOpen 在方案身份行到达前是 false）。
       */
      if (schemeOpen && (block.kind === 'reasoning' || block.kind === 'tool')) {
        schemeBlocks.push(block)
        continue
      }
      // 无主错误不凭空造成员卡：挂到最近一位已经上场的成员；一位都没有时留给方案主说明
      if (block.kind === 'error') {
        const text = (block.text || '').trim()
        if (text) {
          if (lastVisit) {
            // 同一句失败说明只留一行：中断时参与者终态与整轮 ERROR 都会带「已中断」
            if (!lastVisit.errors.includes(text)) {
              lastVisit.errors.push(text)
            }
          } else if (!looseErrors.includes(text)) {
            looseErrors.push(text)
          }
        }
      }
      continue
    }
    currentVisit = bucket
    // 已经认出成员：其后的过程块都归成员，方案主规划段到此结束
    schemeOpen = false
    // 第一次真正说话就登记访次：顺序由块到达时间决定，不能只靠计划步骤号补位
    ensure(bucket)
    if (blockParticipantId && !bucket.participantId) {
      bucket.participantId = blockParticipantId
    }
    if (block.kind === 'reasoning' || block.kind === 'tool') {
      bucket.processBlocks.push(block)
      bucket.started = true
      lastVisit = bucket
      continue
    }
    if (block.kind === 'assistant') {
      // 保留分段原文（含自身的换行/空格）：拼接后还原模型实际输出，不在这里造换行
      const text = block.text || ''
      if (text.trim()) {
        bucket.answers.push(text)
        bucket.started = true
        lastVisit = bucket
      }
      const conclusion = (block.conclusion || '').trim()
      if (conclusion) {
        bucket.conclusion = conclusion
        bucket.started = true
        lastVisit = bucket
      }
      continue
    }
    if (block.kind === 'file' && block.file) {
      const at = bucket.files.findIndex((file) => file.fileName === block.file?.fileName)
      if (at >= 0) {
        bucket.files[at] = block.file
      } else {
        bucket.files.push(block.file)
      }
      bucket.started = true
      lastVisit = bucket
      continue
    }
    if (block.kind === 'choice' && block.choice) {
      /*
       * 同一访次里可能先后有多次询问：每次都留在自己的位置。
       * 只记最后一条会让前一次的「您的选择」回执被后一次的等待卡顶掉。
       */
      const list = bucket.choices || (bucket.choices = [])
      list.push(block.choice)
      bucket.choice = block.choice
      bucket.started = true
      lastVisit = bucket
      continue
    }
    if (block.kind === 'error') {
      const text = (block.text || '').trim()
      if (text) {
        // 参与者终态与整轮 ERROR 可能各写一条「已中断」：同一句只保留一行
        if (!bucket.errors.includes(text)) {
          bucket.errors.push(text)
        }
        // 有失败说明这位已经上场过：即使没有正文，也要留下一条署名消息
        bucket.started = true
        lastVisit = bucket
      }
    }
  }

  /*
   * 事件顺序里补齐「光标已推进、但这一位没有任何块」的成员：
   * 按计划步骤号插到正确位置，既不丢人，也不把多次上场的顺序打乱。
   * 计划帧还没到时没有步骤号可依，只按事件顺序排列（方案头先行，见下方早退分支）。
   */
  const orderedVisits: MemberBucket[] = [...visits]
  for (const bucket of ordered) {
    if (!plan || orderedVisits.includes(bucket) || !memberStarted(bucket, plan)) {
      continue
    }
    const at = orderedVisits.findIndex((visit) => visit.seq > bucket.seq)
    if (at < 0) {
      orderedVisits.push(bucket)
    } else {
      orderedVisits.splice(at, 0, bucket)
    }
  }

  /** 每位成员的最后一次上场：进度行仍是一人一行，按最后一次的状态展示 */
  const latestBySeq = new Map<number, MemberBucket>()
  for (const visit of orderedVisits) {
    latestBySeq.set(visit.seq, visit)
  }
  /** 每位成员的总访次：旧访次据此收口，不跟当前这一次一起转圈 */
  const maxVisitByTitle = new Map<string, number>()
  for (const [title, list] of visitsByTitle) {
    maxVisitByTitle.set(title, list.length ? list[list.length - 1].visit : 1)
  }

  const messages: MaRoundMessage[] = []
  /*
   * 开场：计划一生成，先由方案主点名第一位成员，再让成员自己上场。
   * 与相邻交接是同一套机械文案（不调模型、不借用路由卡）；刷新后 key 不变，
   * 开场这一条仍在原位，不会因为重投影消失。
   *
   * 入口把话交给本方案这件事不写在这里：入口段是同一行上面的独立渲染单元，
   * 方案头只写自己的本名与「先交给 X」；计划帧还没到时这句为空，
   * 此时**不先画一张只有头像和「方案」标签的空卡**。
   */
  const openingTitles = openingTitlesOf(plan, titles)
  const openingText = openingHandoffTextOf(openingTitles)
  if (openingText) {
    const opening = handoffMessageOf(
      planId,
      mainName,
      'open',
      openingText,
      input.lookOf,
      // 规划思考与短交接同卡：先出可折叠的思考，再出「先交给 X」
      simpleProcessSteps(schemeBlocks)
    )
    // 方案头标记：名单进度挂在它的名字下面（不是上方另起一行）
    opening.head = true
    messages.push(opening)
  }
  /*
   * 计划帧还没到：这一拍没有开场句（第一位成员还不知道），先不交任何方案主卡。
   *
   * <p>这就是「发出后、第一位成员开跑前」的空窗；空白的方案主卡比晚一点出现更糟，
   * 计划一到由下面的分支原位补进度行与成员卡，直播、刷新、回放同一条口径。
   */
  if (!plan) {
    const visible = insertBroughtContentMessages(messages.filter(handoffHasContent), turn, undefined)
    return {
      planId,
      mainName,
      progress: [],
      messages: visible,
      sections: sectionsOf(visible, undefined),
      parallel: false
    }
  }
  /**
   * 已由主交接署过话的成员访次：这一段不再补机械交接，避免同一处出现两条。
   *
   * <p>这是「签署」口径（见 {@link judgedNoteAnchorOf}），与短句画在哪里分开：
   * 对齐判定换成按这一次交卷方显示后，抑制范围仍与改前一致，
   * 机械交接的有无不跟着显示位置变。
   */
  const noteAnchors = new Set<MemberBucket>()
  /**
   * 对齐判定短句（「无严重偏离，交给 X」）的签署落点。
   *
   * <p>与 {@link noteAnchors} 分开：这一处已经由判定给出交接，机械交接一律不再补，
   * 即使后端短句里的接收方与计划展示名没逐字对上（角色名改写 / 名单后缀），
   * 也不能退回关开关时的「A 已完成，交给 X」。
   * 它只管「补不补机械交接」，显示位置见 {@link noteAnchorByNote}。
   */
  const alignedNoteAnchors = new Set<MemberBucket>()
  /**
   * 对齐判定短句的锚点成员展示名。
   *
   * <p>抑制机械交接时用它按「直接前置」核：并行交错时上一条渲染出来的成员可能已经是
   * 另一条线的人，不能只按「刚渲染过的那一位」判断这一处是否已经署过话。
   */
  const alignedAnchorTitles = new Set<string>()
  /**
   * 每条短句画在哪一位之后（显示落点）。
   *
   * <p>对齐判定按「这一次实际交卷的那一位」回收，见 {@link alignedDisplayAnchorOf}：
   * 直播短句晚到时也不会排到下一位后面，同一道检查被第二次交给时也不会被拉回收方首秀前。
   * 交回 / 再补一轮仍用 {@link judgedNoteAnchorOf} 的落点。
   */
  const noteAnchorByNote = new Map<MainNoteEvent, MemberBucket | null>()
  /** 已经由判定短句「交给 / 交回」点名过的成员：他上场前不再补一条机械交接 */
  const judgedTargets = new Set<string>()
  /**
   * 机械交接的「上一条消息」兜底是否安全。
   *
   * <p>只有认不出真两路（`laneMeta` 为空）时才安全：此时整份名单会收成一段主轴，
   * 上一条成员就是真正的同路前任。一旦按路分块，上一条常常是另一条线的人，
   * 拿它补「A 已完成，交给 B」会跨路点名、还会被甩到主轴尾。
   */
  const canFallbackGenericHandoff = !laneMeta
  /*
   * 先整体扫一遍短句、再逐位渲染：机械交接的抑制与顺序都只依赖「有哪些判定」，
   * 不依赖「短句块比下一位的块早到还是晚到」。晚到时先出机械交接、过一会儿才补短句，
   * 正是手测看到的「先闪一句再被顶掉」。
   */
  for (const note of mainNotes) {
    const target = isMainJudgmentText(note.text) ? mainJudgmentTargetOf(note.text, titles) : undefined
    if (target) {
      judgedTargets.add(target)
    }
    /*
     * 两套落点各管一件事，不要互相顶掉：
     * - 签署口径（{@link judgedNoteAnchorOf}）：决定这一处机械交接补不补，与改前逐字一致；
     * - 显示口径（{@link alignedDisplayAnchorOf}）：决定对齐判定画在哪一位交卷成员之后。
     * 换了显示位置也不能因此多出或少掉「修复完成，交给 X 复检」这类机械句。
     * 交回 / 再补一轮的显示落点不受影响，仍用签署口径。
     */
    const signing = judgedNoteAnchorOf(note, plan, orderedVisits, titles)
    noteAnchorByNote.set(note, isAlignedHandoffText(note.text)
      ? alignedDisplayAnchorOf(note, plan, orderedVisits, titles)
      : signing)
    if (signing) {
      noteAnchors.add(signing)
      if (isAlignedHandoffText(note.text)) {
        alignedNoteAnchors.add(signing)
        alignedAnchorTitles.add((signing.title || '').trim())
      }
    }
  }
  /** 已经渲染过的交接：锚点成员没进事件顺序时，最后再兜底补一次 */
  const renderedNotes = new Set<MainNoteEvent>()
  /** 上一条成员消息对应的访次：判断这一处是不是已经由主交接署过话 */
  let renderedBucket: MemberBucket | undefined
  /**
   * 上一条成员消息本身。
   *
   * <p>判定短句插进两位成员之间时，机械交接口径仍按上一位交卷成员算：
   * 短句的显示位置换了，这一处的机械交接要不要补不能跟着变，
   * 否则「修复完成，交给 X 复检」会因为前面多了一句判定而消失。
   */
  let renderedMember: MaRoundMessage | undefined
  /**
   * 每一版成员卡画进 messages 之后的位置。
   *
   * <p>对齐判定短句的锚点那一版没有画出来（只有卡头被跳过）时，兜底仍要插回
   * 这一次交卷的位置，不能退回接收方第一次上场之前；这就是它的位置坐标。
   */
  const bucketEndAt = new Map<MemberBucket, number>()
  for (const bucket of orderedVisits) {
    const superseded = bucket.visit < (maxVisitByTitle.get(bucket.title) || bucket.visit)
    const card = cardOf(bucket, plan, turn, superseded, input.lookOf)
    /*
     * 只有头像和名字的空卡不出：打回后重新上场的那一版没有任何正文、过程、产物、
     * 失败说明与选项，也不在跑（已收口 / 被中断 / 模型没开口）。它读不到任何信息，
     * 还会把上一条「交回 X」之后的位置占成一张空头像；跳过它，交接句直接跟到真正有内容的那一条。
     * 第一版成员卡与仍在跑的卡不参与这个判断（见 {@link isBlankMemberCard}）。
     */
    if (isBlankMemberCard(bucket, card)) {
      // 这一版没有画出来：位置仍记在这一点，判定短句兜底插回时按它排
      bucketEndAt.set(bucket, messages.length)
      continue
    }
    const message: MaRoundMessage = {
      key: bucket.visit <= 1
        ? `ma-member:${planId}:${bucket.seq}`
        : `ma-member:${planId}:${bucket.seq}:v${bucket.visit}`,
      kind: 'member',
      title: bucket.title,
      // 只有「整轮还在流、这一位仍在跑」才算流式；已收口的成员切成完成态
      streaming: turn.status === 'streaming' && card.pending === true,
      card,
      choice: bucket.choice
    }
    // 上一位已经发过言、这一位又上场了：中间补一条方案主短交接；
    // 这一处若已由主及时纠错署过话，就不再补机械交接
    const previous = messages[messages.length - 1]
    if (plan.dependencyDispatch === true && bucket.visit <= 1) {
      /*
       * 依赖派工：交接对象只认这位成员的直接前置，不认「数组里的下一位」。
       * 两路并行时上一条消息可能是另一路的人，不能再拿它当交接对象。
       */
      const deps = dependencyTitlesOf(plan, bucket.title)
      /*
       * 主及时纠错已经点名把话交给这位时，不再补机械短句：
       * 判定短句可能锚在上一位成员上、中间又插了另一路的人，不能只看「上一条消息」；
       * 按「被点名的接收方」判断，同一处才不会既出「无严重偏离，交给 X」又出「A 已完成，交给 X」。
       * 接收方名字没对上名单时（角色名改写 / 名单后缀变化）按落点再兜一层：
       * 这一处确实落过对齐判定短句，就只留短句，不退回机械交接。
       *
       * 依赖帧丢了 dependsOn 时（续跑 / 停等恢复重放的那一版）没有 deps 可核，
       * 只按「上一位是不是对齐短句的锚点」兜底判断；开关关着时该集合为空，
       * 不会误抑制机械棒。这是开关两侧隔离的关键：抑制只认「真的有判定短句」。
       */
      const judgedNext = !!renderedBucket
        && (deps.length === 0 || deps.includes((renderedBucket.title || '').trim()))
        && alignedNoteAnchors.has(renderedBucket)
      /*
       * 并行交错时上一条渲染出来的成员可能是另一条线的人，renderedBucket 靠不住；
       * 再按「这位成员的直接前置是否已经署过对齐判定」核一次，避免同一处又补机械棒。
       */
      const judgedByLaneMate = deps.length > 0
        && deps.some((dep) => alignedAnchorTitles.has(dep))
      const noteSigned = judgedTargets.has((bucket.title || '').trim()) || judgedNext || judgedByLaneMate
      if (!noteSigned) {
        /*
         * 依赖帧丢 dependsOn 是续跑重放的真实形态（members 仍在、依赖为空）：
         * 不能因为「按依赖派工」就把这一处整段吞掉。开关关着没有任何判定短句兜底，
         * 必须退回「上一条成员消息」补机械棒，否则交卷与下一成员之间会整根消失。
         * 开关开着时 noteSigned 已按判定接收方 / 对齐落点拦住，不会把判定短句顶掉。
         *
         * <p>只有「整份计划都认不出多路」才走这条兜底。真两路里某位起点成员
         * 的 dependsOn 本来就是空，他不是任何人的同路后手，不能拿上一条（常常是另一路）
         * 伪造「A 已完成，交给 B」。
         */
        const previousTitle = previous && previous.kind === 'member' ? previous.title : ''
        /*
         * 确认回执后面、或单线里前置并不是刚刚交卷的那位：不再按新计划依赖拼
         * 「已完成，交给」。跳过时也不能退回「上一条成员已完成」，否则同一拍会换一句机械交接。
         * 方案主后来真正写下的交接，以及二次上场的「修复完成，交给…复检」，不走这个分支。
         */
        const skipDepHandoff = skipProjectedDepHandoff(messages, deps, renderedMember, laneMeta)
        const depText = deps.length && !skipDepHandoff
          ? `${deps.join('、')}已完成，交给${bucket.title}`
          : ''
        const genericText = !skipDepHandoff && !depText && canFallbackGenericHandoff
          && previous && previous.kind === 'member'
          ? handoffTextOf(previous, message, bucket,
            gateTitles.has(bucket.visit > 1 && bucket.cameFrom ? bucket.cameFrom : previous.title)
              || gateTitles.has(previous.title))
          : ''
        const handoffText = depText || genericText
        if (handoffText) {
          const handoff = handoffMessageOf(
            planId,
            mainName,
            depText ? `dag:${bucket.seq}` : `dag-fallback:${bucket.seq}`,
            handoffText,
            input.lookOf
          )
          /*
           * 交接前后两位在同一路时，把这句机械交接一起放进该线路块；
           * 分属两路则不带 laneIndex，仍留主轴，不能把一路的交接塞进另一路。
           * 依赖缺失时没有线路元数据可依，按交棒双方兜底；认不出就留主轴。
           */
          const ownLane = laneMeta?.byTitle.get((bucket.title || '').trim())?.index
          const depLanes = deps.map((dep) => laneMeta?.byTitle.get(dep)?.index)
          if (depText && ownLane !== undefined && depLanes.length
            && depLanes.every((index) => index === ownLane)) {
            handoff.laneIndex = ownLane
          } else if (!depText) {
            const laneIndex = sameLaneOfHandoff(laneMeta,
              bucket.visit > 1 && bucket.cameFrom ? bucket.cameFrom : previousTitle, bucket.title)
            if (laneIndex !== undefined) {
              handoff.laneIndex = laneIndex
            }
          }
          messages.push(handoff)
        }
      }
    } else if (renderedMember && !splitVisitBuckets.has(bucket)
      && !(renderedBucket && noteAnchors.has(renderedBucket))) {
      /*
       * 交棒方：二次上场（打回 / 复检）用这一路里最近上场的那位，其余仍用上一条消息。
       * 两路并行时另一路的成员块可能正好插在交回句前面；拿「上一条」当交棒方，
       * 会把这一路内部的返工误判成跨路交接，交接句就掉到主轴尾。
       *
       * <p>这里读的是上一位交卷成员本身（{@link renderedMember}），不是「messages 末条」：
       * 判定短句插进两位成员之间时，补不补机械交接必须与短句换显示位置之前一致。
       */
      const fromTitle = bucket.visit > 1 && bucket.cameFrom ? bucket.cameFrom : renderedMember.title
      const prevGate = gateTitles.has(fromTitle) || gateTitles.has(renderedMember.title)
      const handoffText = handoffTextOf(renderedMember, message, bucket, prevGate)
      // 没有交接文案就不出方案主卡：空卡只有头像和「方案」标签，用户读不到任何信息
      if (handoffText) {
        const handoff = handoffMessageOf(
          planId,
          mainName,
          `${renderedMember.card.key}-${message.card.key}`,
          handoffText,
          input.lookOf
        )
        /*
         * 打回 / 复检这类二次上场也按「交棒双方是否同路」归类：
         * 上一刀只在首次 dependsOn 分支写了 laneIndex，这里漏了，交回句就掉到主轴尾、
         * 堆在输入框上面。同路就插回该线路块（检查 → 实现修复 → 再检查之间），
         * 跨路仍不带 laneIndex 留主轴；单线没有线路元数据，同样留主轴。
         * 这里不区分「是不是打回 / 复检」文案，只看两位成员的计划线路归属。
         */
        const laneIndex = sameLaneOfHandoff(laneMeta, fromTitle, bucket.title)
        if (laneIndex !== undefined) {
          handoff.laneIndex = laneIndex
        }
        messages.push(handoff)
      }
    }
    messages.push(message)
    renderedBucket = bucket
    renderedMember = message
    // 主纠错短交接紧跟刚交卷的成员：判定思考挂在这一条下面，正文仍是短句
    for (const note of mainNotes) {
      if (noteAnchorByNote.get(note) === bucket) {
        renderedNotes.add(note)
        const noteMessage = mainNoteMessageOf(planId, mainName, note,
          mainNotes.indexOf(note), input.lookOf)
        /*
         * 真两路时这句跟着交卷成员进他自己的线路块：留在主轴会被排到全部线路之后，
         * 读起来就像「短句跑到下一成员交卷后面」。
         * 只认三类判定短句——用户停下的机械收口仍留在主轴（那是整轮收口，不是某一路的交接）；
         * 认不出线路（单线 / 脏数据）同样留主轴。
         */
        const anchorLane = isMainJudgmentText(note.text)
          ? laneMeta?.byTitle.get((bucket.title || '').trim())?.index
          : undefined
        if (anchorLane !== undefined) {
          noteMessage.laneIndex = anchorLane
        }
        messages.push(noteMessage)
      }
    }
    // 这一版（含它名下的判定短句）画完，兜底按这个位置插回
    bucketEndAt.set(bucket, messages.length)
  }
  /*
   * 锚点成员没有进事件顺序（例如它这一访次一个字都没出，卡头被跳过）时，交接也不能丢。
   *
   * <p>对齐判定按「这一次交卷的位置」插回：锚点那一版即使没画出来，位置也记在
   * {@link bucketEndAt} 里。不能退回「接收方第一次上场之前」，否则后来的判定又会被
   * 拉回第一张判定旁边的老位置。认不出接收方时仍按原口径插到接收方第一次上场之前。
   */
  /** 同一点位兜底插入多条短句时的偏移：保持它们在事件顺序里的先后 */
  const insertedAt = new Map<number, number>()
  for (const note of mainNotes) {
    if (renderedNotes.has(note)) {
      continue
    }
    renderedNotes.add(note)
    const noteMessage = mainNoteMessageOf(planId, mainName, note,
      mainNotes.indexOf(note), input.lookOf)
    const target = isMainJudgmentText(note.text) ? mainJudgmentTargetOf(note.text, titles) : undefined
    const aligned = isAlignedHandoffText(note.text)
    const displayAnchor = noteAnchorByNote.get(note) || null
    /*
     * 判定短句跟交卷成员一起进线路块：漏了这一步它会落到主轴尾（全部线路之后），
     * 读起来同样像「短句排到下一成员交卷后面」。
     * 落线优先跟这一次的交卷方（与循环里渲染同一口径），认不出交卷方时才退回
     * 被点名的接收方；对齐判定不能因为落点换到交卷方就换到另一条线路过去。
     */
    const anchorLane = aligned && displayAnchor
      ? laneMeta?.byTitle.get((displayAnchor.title || '').trim())?.index
      : undefined
    const resolvedAnchor = displayAnchor || note.anchor
    const fallbackLane = isMainJudgmentText(note.text)
      ? (anchorLane ?? (target
          ? laneMeta?.byTitle.get(target)?.index
          : (resolvedAnchor ? laneMeta?.byTitle.get((resolvedAnchor.title || '').trim())?.index : undefined)))
      : undefined
    if (fallbackLane !== undefined) {
      noteMessage.laneIndex = fallbackLane
    }
    // 锚点那一版占的位置：它没画出来，短句仍插在这一点，不回接收方第一次上场之前
    const slot = aligned && displayAnchor ? bucketEndAt.get(displayAnchor) : undefined
    if (slot !== undefined) {
      const shifted = slot + (insertedAt.get(slot) || 0)
      insertedAt.set(slot, (insertedAt.get(slot) || 0) + 1)
      messages.splice(shifted, 0, noteMessage)
      continue
    }
    if (!target) {
      messages.push(noteMessage)
      continue
    }
    /*
     * 「交给 X」落在 X 这一次上场之前；「交回 X」点名的就是刚交卷的这位，
     * 要落在他最近一次交卷之后——插到第一次上场之前会把顺序读成「没交卷就先被判」。
     */
    let at = -1
    if (aligned) {
      at = messages.findIndex((item) => item.kind === 'member'
        && (item.title || '').trim() === target)
    } else {
      for (let i = messages.length - 1; i >= 0; i--) {
        const item = messages[i]
        if (item.kind === 'member' && (item.title || '').trim() === target) {
          at = i + 1
          break
        }
      }
    }
    if (at >= 0) {
      messages.splice(at, 0, noteMessage)
    } else {
      messages.push(noteMessage)
    }
  }

  /*
   * 打回句兜底：登记了「未通过检查，交回 X」，但 X 这次再没开口（整轮被停 / 闸门改判）。
   *
   * <p>这种情况不建那一版空卡（只有头像和名字，读不到任何信息），但这句闸门真的说过的话
   * 不能凭空消失：它落在全部成员之后、收口之前，读起来就是「检查判了不通过，把活交回了 X」。
   * 有内容时切出的新访次已经把登记兑现（那句交回由新访次前的机械交接负责），这里不再补。
   */
  for (const pendingRework of pendingReworkVisits.values()) {
    const routeText = (pendingRework.routeText || '').trim()
    if (!routeText) {
      continue
    }
    // 同一句已经出现过（例如另一位成员的内容触发了同文交接）：不重复写。
    // 判定短句正文可能带「短句 + 空行 + 判定依据」，比较时只取主短句，否则会误判成没出现过。
    if (messages.some((item) => splitMainNoteText(item.card.answer || '').text === routeText)) {
      continue
    }
    messages.push(handoffMessageOf(planId, mainName,
      `rework-fallback:${pendingRework.from.seq}:${routeText}`, routeText, input.lookOf))
  }

  /*
   * 一位成员都还没上场就失败：单挂一条方案主说明，保证对话里能看到失败，
   * 又不把失败画成某位专家的正文（它会误导成「谁写的」）。
   */
  if (looseErrors.length) {
    messages.push({
      key: `ma-loose-errors:${planId}`,
      kind: 'handoff',
      title: mainName,
      streaming: false,
      card: {
        key: `ma-loose-errors-card:${planId}`,
        kind: 'actor',
        title: mainName,
        roleLabel: '方案',
        lines: [],
        steps: [],
        answer: '',
        errors: looseErrors,
        files: [],
        look: input.lookOf?.(mainName) || fallbackLook(mainName),
        pending: false,
        isFinal: true
      }
    })
  }
  // 收口放在全部成员和短交接之后：文件仍在成员卡上，这里只列同一批产物
  if (closing) {
    const ownProcess = closingParticipantId ? (processById.get(closingParticipantId) || []) : []
    messages.push(closingMessageOf(planId, closing.participantName || mainName, closing, turn,
      input.lookOf, ownProcess))
  }

  /** 动态补上的成员展示名：第一轮规划条据此把补上的人挡在外面。 */
  const addedKeySet = new Set((plan.addedKeys || [])
    .map((key) => (key || '').trim().toLowerCase())
    .filter(Boolean))
  const addedTitleSet = new Set<string>()
  if (addedKeySet.size) {
    for (const member of plan.members || []) {
      if (member && addedKeySet.has((member.key || '').trim().toLowerCase())) {
        const title = (member.title || '').trim()
        if (title) {
          addedTitleSet.add(title)
        }
      }
    }
  }

  /**
   * 成员的当前进度态：第一轮规划条与重排路线共用同一套判定。
   *
   * <p>路线里可能出现还没进计划成员表的补人候选（提议阶段），没有访次就保持 pending，
   * 不能凭后端路线提前把谁标成已完成。
   */
  const progressStateOf = (bucket?: MemberBucket): MaRoundProgressStep['state'] => {
    if (!bucket) {
      return 'pending'
    }
    const last = latestBySeq.get(bucket.seq)
    let state: MaRoundProgressStep['state'] = 'pending'
    if (last) {
      const status = memberStatusOf(last, plan, turn)
      const stepState = memberStateOf(plan, bucket.title)
      if (status === 'done' || status === 'cancelled') {
        state = 'done'
      } else if (status === 'error') {
        state = 'error'
      } else if (stepState === 'DONE') {
        state = 'done'
      } else if (stepState === 'FAILED') {
        state = 'error'
      } else if (stepState === 'RUNNING' || stepState === 'RETRYING') {
        // 并行时允许多位同时是 current；不要再用唯一光标把另一路压成 pending
        state = 'current'
      } else if (plan.dependencyDispatch === true) {
        /*
         * 并行计划没有该成员的 STEP 就不再拿 cursor 推断：
         * 已上场但尚未出 STEP 的显示为 current，其余保持等待，不能凭光标偏后标成 done。
         */
        state = status === 'running' ? 'current' : 'pending'
      } else if (plan.cursor?.state === 'DONE') {
        state = 'done'
      } else if (plan.cursor && bucket.seq < plan.cursor.stepIndex) {
        state = 'done'
      } else if (plan.cursor && bucket.seq === plan.cursor.stepIndex) {
        state = 'current'
      } else if (last.closed === 'done') {
        state = 'done'
      }
    }
    return state
  }

  /*
   * 第一轮规划条只画开场那份计划：确认补人后读冻结快照（人数 / 顺序 / 序号 / 状态都停在
   * 确认那一刻），确认之前按开场计划自己的进度显示。补上的人一律挡在外面。
   */
  const progress: MaRoundProgressStep[] = openingProgressOf(plan, ordered, addedTitleSet, progressStateOf)

  /*
   * 模型这次给出的计划不挂方案头：只认最新一条补人提议短句，把那一小行挂在它自己身上，
   * 开场方案卡因此始终只有第一轮规划条。顺序只来自后端字段，前端不改。
   */
  const replannedProgress: MaRoundProgressStep[] = (plan.replannedRoute || [])
    .map((member, index) => {
      const title = (member.title || member.key || '').trim()
      return {
        seq: index + 1,
        title,
        state: progressStateOf(primary.get(title))
      }
    })
    .filter((step) => !!step.title)

  const visible = insertBroughtContentMessages(messages.filter(handoffHasContent), turn, laneMeta)
  if (replannedProgress.length) {
    // 从后往前找最新一条提议：同一 planId 多次补人时，只有最后一份路线是最新展示顺序
    for (let i = visible.length - 1; i >= 0; i -= 1) {
      if (visible[i].addProposal) {
        visible[i].replannedProgress = replannedProgress
        break
      }
    }
  }
  return {
    planId,
    mainName,
    progress,
    messages: visible,
    // 门槛写死：只有新两路计划才把方案段拆成线路块 + 主轴
    sections: sectionsOf(visible, laneMeta),
    parallel: !!laneMeta
  }
}
