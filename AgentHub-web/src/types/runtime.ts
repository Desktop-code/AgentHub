/**
 * 试跑页契约。所属域：runtime。摘要已经在服务端截断。
 */
import type { ObsSpan } from '@/types/obs'
import type { OrchestrationLaneEvent, OrchestrationLaneModel } from '@/utils/orchestrationLane'

export interface TrialAgent {
  id: number
  name: string
  code: string
  runMode: string
  /** 是否已绑定可用的 VISION 模型。false 时上传图片按钮置灰 */
  visionEnabled?: boolean
  /** 是否已绑定可用的 ASR（语音识别）模型。false 时「说话」按钮置灰并说明原因 */
  asrEnabled?: boolean
  /** 是否已绑定可用的 TTS（语音合成）模型。false 时朗读降级浏览器，不禁用 */
  ttsEnabled?: boolean
}

export interface TrialSession {
  id: number
  /** 绑根会话的 Agent；虚拟根会话为空（没有 root Agent） */
  agentId: number | null
  agentName?: string
  /** 虚拟根会话归属的方案；绑根可空 */
  maId?: number
  /** 方案编码 / 名称：左栏与页头在虚拟根下用它兜底 */
  maCode?: string
  maName?: string
  /** 会话所属方案是否打开「本轮计划」；true 时右栏在计划帧到达前就只留计划卡 */
  roundPlanEnabled?: boolean
  runMode: string
  userId: number
  status: string
  startTime?: string
  endTime?: string
  messageCount?: number
  /** 会话标题：后端首轮结束后异步写入（模型摘要 ≤10 字），或用户手改。空表示尚未生成 */
  sessionTitle?: string
  /** 标题来源：AUTO 自动生成 / MANUAL 用户手改 */
  titleSource?: string
  /** 首轮提问的短预览，作为副标题；不参与标题覆盖 */
  lastMsgPreview?: string
  errorSummary?: string
  /** 最近变更。左栏相对时间优先用它 */
  updateTime?: string
  /**
   * 本次运行使用的沙箱隔离形态：CONTAINER 容器隔离 / DIRECTORY 目录隔离。
   *
   * <p>由后端按会话最近一次文件/执行调用的实际后端回显；只用于调试页展示，
   * 不参与对话交互，也不代表知识库的数据分池模式。
   */
  sandboxMode?: 'CONTAINER' | 'DIRECTORY'
}

export interface TrialEvent {
  id: number
  sessionId: number
  seq: number
  eventType: string
  summary?: string
  /** 展示正文。助手是 Markdown，推理是思考片段，工具是结果 */
  contentText?: string
  tokenPrompt?: number
  tokenCompletion?: number
  createTime?: string
}

export interface TrialMessageResult {
  sessionId: number
  status: string
  assistantPreview?: string
  errorSummary?: string
  events: TrialEvent[]
}

/**
 * 入口预处理步骤快照。与后端 {@code PreprocessView} / SSE `preprocess` 同形。
 * 直播、内存快照、落库回放共用这一份，前端不要另拼。
 */
export interface TrialPreprocessView {
  status: string
  tasks: string[]
  hint?: string
  summary?: string
  text?: string
}

/** 助手卡片里的一块。没有引擎中间步时不会出现 reasoning。 */
/**
 * 平台冲突选项卡「选完之后」的一份改名结果。所属域：runtime（前端）。
 *
 * <p>来自会话事件正文（{@code workspace_conflict}）或解除接口的返回值；
 * 与 `WorkspaceConflictRenameView` 同形，但下载地址由前端按会话主键 + {@code entryId} 现拼。
 */
export interface TrialWorkspaceConflictRename {
  /** 改名前的短逻辑路径（历史产物行上仍显示的名字） */
  fromPath: string
  /** 改名后的正式逻辑路径（与磁盘、回执一致） */
  toPath: string
  /** 清单主键；下载按它精确取当时这一份 */
  entryId: number
  /** 字节数，用于和历史产物行对齐 */
  size: number
  /** 成员显示名；可空 */
  displayName?: string | null
  /** 下载地址；回放时按会话主键现拼，缺省表示不可下载 */
  downloadUrl?: string
}

/**
 * 平台冲突选项卡的回执（会话事件 {@code workspace_conflict} 的正文）。
 *
 * <p>它不是成员选项：不触发停等 / HOLD，也不阻塞结束汇总。回放时按它把回执
 * 留在作出选择的那一轮，并把当轮改名后的正式名一起画回来。
 */
export interface TrialWorkspaceConflictView {
  /** 冲突组展示路径（历史产物行上的短名） */
  logicalPath: string
  /** 冲突组签名：同一路径在新一轮再次冲突时是另一个签名 */
  signature: string
  /** 解除方式：ADOPT / KEEP_BOTH */
  action: string
  /** 一句给用户看的回执文案 */
  receipt: string
  /** 分别改名后的正式文件；采用一份时为空数组 */
  renames: TrialWorkspaceConflictRename[]
}

export interface AssistantBlock {
  /**
   * 块级稳定 id（前端态，随会话快照一起持久化）。
   *
   * <p>只用于渲染身份，不参与任何落库/回放语义。为什么必须要有：
   * 视觉块与编排调度卡是 {@code unshift} 插到块列表队首的，若用数组下标当 {@code v-for} 的 key，
   * 一插队就让后面所有块的 key 整体位移，Vue 只能整块卸装重建——DOM 重挂、Markdown 槽缓存全失效、滚动跳动。
   */
  id?: string
  kind:
    | 'reasoning'
    | 'tool'
    | 'assistant'
    | 'route'
    | 'plan'
    | 'step'
    | 'system'
    | 'error'
    | 'vision'
    /**
     * 入口 Router 在意图前的附件预处理（识图 / 抽文件 / 转写）。
     * 结构化视图在 {@link AssistantBlock.preprocess}；没有附件时不会出现。
     */
    | 'preprocess'
    | 'file'
    /**
     * 结构化选项块（后端 CHOICE 事件 / SSE `choice` 帧）。
     *
     * <p>它不参与正文拼接：正文里不出现任何 JSON，chips 只按这一块渲染。
     * 老会话里模型写在正文中的 ```agenthub-choice 围栏仍按正文解析，作为历史兼容。
     */
    | 'choice'
    /**
     * 工作流执行卡片块（SSE `workflow` 帧 / 落库 WORKFLOW 事件）。
     *
     * <p>它不是正文：`text` 留空，结构化视图在 {@link AssistantBlock.workflow}。
     * 消息流据此把工作流单独成一块（角标「工作流 WF」），不再拆成多个专家块。
     */
    | 'workflow'
    /**
     * 平台冲突选项卡的回执块（后端 {@code WORKSPACE_CONFLICT} 事件）。
     *
     * <p>不是正文、不是成员选项：`text` 为空，结构化视图在
     * {@link AssistantBlock.workspaceConflict}。消息流按它把回执留在作出选择的那一轮，
     * 不用页面内存，也不会把平台处置画成成员停等卡。
     */
    | 'workspace_conflict'
    /**
     * 前端态：Router 试跑的编排调度卡。
     * 只存在于本地时间线与刷新快照，禁止当业务消息落库、禁止从 agent_run_event 回放。
     */
    | 'ROUTER_TRACE'
  text: string
  /**
   * 收口后默认露出的一句话。只出现在设计 / 实现 / 检查的交卷上。
   *
   * <p>来自助手事件摘要里的 memberConclusion，或参与者终态帧。
   * 旧数据没有这个字段时保持空，展示层不从正文截一句。
   */
  conclusion?: string
  /** 入口预处理快照；仅 kind='preprocess' */
  preprocess?: TrialPreprocessView
  /** 工具结果。和调用行相同或为空时不展示 */
  detail?: string
  /**
   * 工具块状态（仅 kind='tool' 使用）。
   *
   * <p>`running`：引擎已开始执行、结果还没回来 → 前端画成蓝色「正在调用」胶囊；
   * `done` / `error`：结果已到 → 绿 / 红胶囊，点开看入参出参。
   * 缺省（无此字段）表示历史数据：直接当已完成处理。
   */
  toolState?: 'running' | 'done' | 'error'
  /** 工具名（仅 kind='tool'）：胶囊文案与匹配同一次调用用 */
  toolName?: string
  /** 工具入参展示行（仅 kind='tool'）：点开胶囊时的「入参」段 */
  toolArgsText?: string
  /**
   * 这次工具调用是否实际走容器后端（仅 kind='tool'）。
   *
   * <p>缺省＝目录隔离或旧回放未采集：一律不显示【容器】，禁止按会话 sandboxMode 补。
   */
  sandbox?: 'container'
  /** plan 块的结构化视图；正文另外存一份 JSON 供回放 */
  plan?: TrialPlanView
  /** step 块的单步视图 */
  step?: TrialStepView
  /** file 块的产物视图；下载卡片据此渲染 */
  file?: TrialFileView
  /**
   * choice 块的结构化选项；`text` 是一句话问题。
   *
   * <p>与后端 CHOICE 事件正文、SSE `choice` 帧字段完全一致，前端只做渲染，
   * 不再从自然语言里猜列表（猜法一轮一轮对不上，已经下线）。
   */
  choice?: TrialChoiceView
  /**
   * 工作流执行卡片的实时 / 终态视图（仅 kind='workflow'）。
   *
   * <p>同一轮收到多次帧时**原位覆盖**：卡片是状态快照不是增量，
   * 追加会让刷新时看到一串互相矛盾的旧状态。
   */
  workflow?: TrialWorkflowView
  /**
   * 平台冲突选项卡的回执（仅 kind='workspace_conflict'）。
   *
   * <p>来自会话正本，不是页面快照：回执按它锚回作出选择的那一轮；
   * 分别改名后的正式名也随之带回来，后续短名重新落盘清空「当前改名」接口也不影响历史轮。
   */
  workspaceConflict?: TrialWorkspaceConflictView
  /**
   * 该块属于哪一位参与者（SSE `participant` 身份帧给的 id）。
   *
   * <p>为什么必须带上：并行 / 交错时「最后一条 route 文案」不能可靠代表当前说话人；
   * 带着 id，时间线可以按身份归块，而不是靠文案猜归属。历史数据没有该字段，走旧口径。
   */
  participantId?: string
  /** 该块的参与者展示名（与 participantId 同时写入，便于正文 / 文件 / 报错归属） */
  participantName?: string
  /**
   * begin 帧上的 kind（gateway / scheme / agent / workflow / conclusion）。
   *
   * <p>归属只认这一项，不拿候选池类型去猜谁是方案、谁是工作流。
   * 历史块没有该字段时不回填，也不再退回点名归组。
   */
  participantKind?: string
  /**
   * begin 帧上的嵌套层级。入口为 0；更深的 scheme 是父块。
   *
   * <p>缺省表示这条块没有 depth（旧会话）。没有 depth 就不认父，不靠候选池补一层。
   */
  participantDepth?: number
  /**
   * true＝这条 route 块只是「这一步开始」时补的占位行（只有名字与 route_key，没有依据）。
   *
   * <p>真实路由行随后到达时**原位补全**这条块，不另起一条，避免同一参与者出现两块。
   */
  begin?: boolean
  /**
   * 这条 route 块来自哪一条落库事件的主键（仅刷新回放写入，直播为空）。
   *
   * <p>回放里同一句机械交接可能来自两条不同事件（先交回一次、没过多久又交回一次）。
   * 只按正文去重会把后一条当成重复帧吞掉，第二次上场的访次边界随之消失；
   * 凭本字段才能区分「同一条事件被处理了两次」与「后来又出现一句同样的交接」。
   */
  sourceEventId?: number
  /**
   * 该参与者是否已经结束：done / failed / aborted（SSE `participant` 终态帧写入）。
   *
   * <p>为什么挂在 route 块上：进行态是按参与者算的，而身份就写在这条块上。
   * 没有它，投影只能拿「整轮是否还在流式」当进行态，一位已经跑完的专家仍会被画成
   * 「正在作答」，一直转到整轮结束。
   */
  closed?: 'done' | 'failed' | 'aborted'
}

/**
 * 一个可点选项。id 由后端给出（工具参数 / 整理结果），label 是服务端权威展示文案。
 */
export interface TrialChoiceOption {
  /** 稳定短标识：点击时回传后端定位（label 以服务端为准，不信客户端） */
  id: string
  /** 展示文案 */
  label: string
}

/**
 * 需要用户拍板的结构化选项。
 *
 * <p>三条来源同形（工具调用 / 后端整理 / SSE 与落库事件），前端只有一套渲染：
 * 一句话问题 + 2~6 个选项，渲染成 chips，正文里不出现裸 JSON。
 */
export interface TrialChoiceView {
  /** 一句话问题；模型没给时为空串（只出 chips，不硬凑问句） */
  question: string
  options: TrialChoiceOption[]
  /** 用户已答复的展示文案；未答复为空。方案停等续跑后只留它，选项清空 */
  reply?: string
  /**
   * true 表示这条询问对应的方案运行正停在这位子专家处等用户。
   * 回执已写下、仍在等下一条内容时，reply 与 waiting 会同时有值。
   */
  waiting?: boolean
  /**
   * 这条选项落库后的 CHOICE 事件主键（直播「已答复」帧携带）。
   *
   * <p>同一轮可能有多张选项卡，只靠「哪位专家」无法定位被点的是哪一张；
   * 前端用它精确收口。旧帧没有该字段，按位置兼容。
   */
  eventId?: number
}

/**
 * Agent 产出的可下载文件。
 * fileName 是相对工作区根的名字（可带子目录），与后端 GeneratedFileMarker 的字段一致。
 */
export interface TrialFileView {
  fileName: string
  /** 字节数；< 0 表示服务端取不到体积，展示为「大小未知」 */
  size: number
  /** 下载地址。后端拼好，前端不再自己编码文件名 */
  downloadUrl: string
}

/**
 * 工作流执行卡片里的一个真实节点。
 *
 * <p>START / END 在投影时已剔除：它们是边界标记，不是用户需要看到的「一步」。
 * 字段与后端 `WorkflowRunView.Node` 一一对应，前端不补造状态。
 */
export interface TrialWorkflowNodeView {
  /** 节点编码（业务唯一）；可能为空 */
  code: string
  /**
   * 展示用节点编码（子图内部节点才有）。
   *
   * <p>子图节点运行在父运行里，`code` 是带范围前缀的稳定键；用户看到的仍是原图里的编码。
   */
  displayCode?: string
  /** 节点展示名（取配置名；后端已按编码兜底） */
  name: string
  /** AGENT / TOOL / CONDITION / HUMAN / PARALLEL_FORK / PARALLEL_JOIN / SUBGRAPH / LOOP */
  type: string
  /** PENDING / RUNNING / SUCCESS / FAILED / SKIPPED / WAITING_HUMAN / WAITING_REPLY / CANCELLED */
  status: string
  /** 一句状态说明（执行中 / 已完成 / 失败原因 / 等待前置节点）；后端已脱敏 */
  note?: string
  /**
   * 该节点自己的正文（AGENT 节点；等待回复时是问句）。
   *
   * <p>本刀起节点输出挂在节点内部，不再整段堆在卡片下面。旧数据没有该字段，
   * 前端回落卡级 answer，回放不丢正文。
   */
  output?: string
  /** 该节点自己的思考与工具，按发生顺序；与 output 一起进四行窗口 */
  steps?: TrialWorkflowStepView[]
  /** 该节点写出的真实文件（一行一个，不计入四行窗口） */
  files?: TrialFileView[]
  /**
   * 用户对这一节点询问的回复。
   *
   * <p>只挂在被答复的询问节点上：等待回复时不出现；续跑后选项清掉、节点收成完成态，
   * 这里记下这次选择（如「HTML/CSS/JavaScript 单页」）。它不落成新的用户消息。
   */
  reply?: string
  /**
   * 同一节点的第几轮。缺省按第 1 轮；循环再次进入时每一轮各占一条。
   */
  attempt?: number
  /**
   * 所属框的编码；不在任何框里为空串。
   *
   * <p>只用于把框内节点圈进同一个框，不参与调度：循环体节点指向循环编码，
   * 子图内部节点指向父图 SUBGRAPH 节点编码。框自己嵌套在别的框里时，
   * 这一项指向<b>外层</b>框编码。
   */
  group?: string
  /** 循环节点已经进入的第几轮；非循环节点为 0 */
  loopRound?: number
  /** 循环节点配置的总次数；非循环节点为 0 */
  loopTotal?: number
  /** 循环节点最近一次判定：BODY / EXIT / PASS / FAIL；非循环节点为空串 */
  loopDecision?: string
}

/**
 * 工作流节点自己的过程步。
 *
 * <p>只保留展示需要的字段：思考正文与工具结果都已在后端脱敏 / 截断，
 * 前端不再解析原始事件，也不把工具入参拼回正文。
 */
export interface TrialWorkflowStepView {
  /** REASONING（思考） / TOOL（工具调用） */
  type: 'REASONING' | 'TOOL'
  /** 工具名；思考为空 */
  name?: string
  /** 思考正文，或工具结果摘录 */
  content?: string
  /** 工具状态：running / done / error；思考为空 */
  state?: 'running' | 'done' | 'error'
}

/**
 * 工作流执行卡片视图。
 *
 * <p>来源只有现网真实运行事件（SSE `workflow` 帧 / 落库 WORKFLOW 事件），
 * 前端**不推算进度**：没有事件就没有节点，卡片也不会自己往前走。
 */
export interface TrialWorkflowView {
  /** 工作流展示名（配置名；可能为空，前端回落到编码） */
  name: string
  /** 工作流编码 */
  code: string
  /** CREATED / RUNNING / PAUSED_HUMAN / WAITING_REPLY / SUCCESS / FAILED / CANCELLED */
  status: string
  /** 终答正文；运行中按「节点完成」增量追加，不再是运行期恒空 */
  answer?: string
  /** 按图顺序的真实节点；可能为空表（事件还没到） */
  nodes: TrialWorkflowNodeView[]
  /**
   * 停等询问的可点选项（与 CHOICE 事件同形）。
   *
   * <p>只在工作流停在「等待你的回复」时出现；点选与输入框提交走同一条续跑写入。
   * 已结束 / 已中断的卡片不带宽选项字段。
   */
  choice?: TrialChoiceView
  /**
   * 运行时限（整段上限 / 当前节点上限与各自截止）。
   *
   * <p>后端只给「绝对截止时刻」：前端按同一个截止现场算剩余，
   * 刷新、离开再进、回放才不会各自从头计时。
   * 等待态（`waitingAt` 非空）以那一刻代替「现在」算，等待时长不扣剩余。
   */
  limits?: TrialWorkflowLimitsView
  /**
   * 仅回放兜底：事件正文残缺、无法解析时由前端合成的占位卡。
   *
   * <p>标记出来后只用于「画一张不误导的已结束卡片」，并允许它接管上一轮的等待卡；
   * 不参与实时帧，也不代表后端真实状态。
   */
  degraded?: boolean
}

/**
 * 工作流卡片上的时限视图。字段与后端 WorkflowRunView.Limits 一致。
 *
 * <p>单位统一是毫秒 + epoch 毫秒，展示时由前端格式化成「8 分钟」「1 分 20 秒」，
 * 不在界面上出现毫秒数或内部配置键。
 */
export interface TrialWorkflowLimitsView {
  /** 整段上限（毫秒）；<=0 表示未知 */
  runLimitMs?: number
  /** 整段截止（epoch 毫秒） */
  runDeadlineAt?: number
  /** 进入等待的时刻（epoch 毫秒）；为空表示正在跑 */
  waitingAt?: number
  /** 当前运行中节点编码；为空表示不展示节点行 */
  nodeCode?: string | null
  /** 当前运行中节点展示名 */
  nodeName?: string | null
  /** 当前节点上限（毫秒）；为空表示该节点未配置 */
  nodeLimitMs?: number | null
  /** 当前节点截止（epoch 毫秒） */
  nodeDeadlineAt?: number | null
}

/** 计划中的一步。seq 是名单位置，不是执行先后；执行先后看 member.dependsOn。 */
export interface TrialPlanStep {
  seq: number
  title: string
  detail: string
}

/** 方案本轮计划成员：key 必须是本方案候选的 route_key。 */
export interface TrialPlanMember {
  key: string
  title: string
  /** WORK = 执行，GATE = 闸门检查 */
  role: string
  /** 方案主写给这一位的一句话子任务；旧计划可能没有 */
  task?: string
  /** 本计划内的前置成员 key；空数组表示可以立即开跑 */
  dependsOn?: string[]
  /**
   * 是否串行屏障（询问 / 闸门 / 委托目标）。
   *
   * <p>屏障一次只派一位，开场交接不能把屏障与普通执行说成同时开跑；
   * 旧计划没有该字段，按普通成员处理。
   */
  barrier?: boolean
}

/**
 * 第一轮规划条的冻结快照：开场成员 + 确认补人那一刻的成员步骤状态。
 *
 * <p>由前端在计划帧到达时写入（{@code upsertPlan}）：名单取计划首帧，状态取成员表第一次
 * 出现补上的人那一帧的 STEP 状态。之后补人 / 重排 / 继续执行都不再改写它，
 * 方案头那条只读这份快照。只在内存里派生，不吃后端协议；刷新回放按同一串事件重算。
 */
export interface TrialPlanOpeningBar {
  /** 开场成员：首帧名单与顺序，不含之后补上的人 */
  members: TrialPlanMember[]
  /** 成员 key → 确认补人那一刻的 STEP 状态；确认补人之前没有这一份 */
  stepStates?: Record<string, string>
}

/** 闸门约定：本刀只落字段，回修执行器下一刀接。 */
export interface TrialPlanGate {
  gateKey: string
  reworkToKey: string
  maxRounds: number
  /** ACCEPT_CURRENT / STOP */
  onExhaust: string
}

/** 多路汇合约定：本刀单路串行仍写默认值。 */
export interface TrialPlanJoin {
  policy: string
  timeoutPolicy?: string
  partialPolicy?: string
}

/** 本轮计划光标：刷新后据此恢复第几步 / 第几轮。 */
export interface TrialPlanCursor {
  stepIndex: number
  currentKey: string
  round: number
  /** EXECUTING / DONE / FAILED / CANCELLED；方案计划不会出现 PENDING */
  state: string
}

/** 计划视图：PENDING / EXECUTING / REJECTED / DONE / FAILED / CANCELLED */
export interface TrialPlanView {
  planId: string
  state: string
  summary?: string
  steps: TrialPlanStep[]
  /** 业务方案本轮计划字段；单 Agent 计划为空 */
  version?: number
  members?: TrialPlanMember[]
  gates?: TrialPlanGate[]
  join?: TrialPlanJoin
  /**
   * 本轮计划是否按依赖派工。
   *
   * <p>旧计划 / 旧事件不写这个字段（undefined），计划卡仍按原来的单列清单展示；
   * 新计划为 true 时按 dependsOn 画多路，同一时刻允许多位成员在跑。
   */
  dependencyDispatch?: boolean
  /**
   * 成员 key → 该成员最近一次 STEP 状态（RUNNING / DONE / FAILED / RETRYING）。
   *
   * <p>由前端按 STEP 事件原位合并，不落库；刷新回放时按同一串事件重建。
   * 并行派工后光标只能代表最后开跑的一步，成员是否在跑要以这里为准。
   */
  stepStates?: Record<string, string>
  /**
   * 模型这次重新给出的执行计划（完整成员）；动态补人提议 / 确认时才有。
   *
   * <p>只挂在补人那句文字和它下面那一小行。顶部第一轮规划条不读这里。
   * 缺省时不画第二行。
   */
  replannedRoute?: TrialPlanMember[]
  /** 动态补上的成员 key：第一轮规划条据此把补上的人挡在外面 */
  addedKeys?: string[]
  /**
   * 第一轮规划条的冻结快照：开场成员 + 确认补人那一刻的成员步骤状态。
   *
   * <p>确认补人之前没有这一份，规划条仍按开场计划自己的进度显示；
   * 确认之后只读它，人数 / 顺序 / 序号 / 状态都不再跟着后面的执行改。
   */
  openingBar?: TrialPlanOpeningBar
  cursor?: TrialPlanCursor
}

/** 单步进度：RUNNING / RETRYING / DONE / FAILED */
export interface TrialStepView {
  seq: number
  title: string
  state: string
  text: string
  /** 时间线一行文案，服务端已拼好 */
  line?: string
  /** 方案级坐标：同一计划步骤、同一轮次的稳定派工身份 */
  planId?: string
  memberKey?: string
  round?: number
  dispatchId?: string
  /** 前置成员 key；空表示无依赖、可与同批成员并行 */
  dependsOn?: string[]
}

/** 一轮对话。用户是右侧气泡，助手是左侧宽卡片。 */
export interface ChatTurn {
  key: string
  role: 'user' | 'assistant'
  text: string
  /**
   * 用户消息附图，按发送顺序。相对地址或 data URI。
   * 助手轮不使用。刷新后由用户事件摘要还原，不另请求。
   */
  images?: string[]
  /**
   * 用户消息附件，按添加顺序，图和文件混排。相对地址或 data URI。
   * 刷新后由用户事件摘要还原。没有这个字段时仍用 images 画纯图片。
   */
  attachments?: Array<{
    kind: 'image' | 'file'
    url: string
    name?: string
    size?: number
  }>
  blocks: AssistantBlock[]
  phase: string
  status: 'streaming' | 'done' | 'error'
  startTime: number
  /**
   * 本轮停在「等待批准计划」：没有助手正文，只渲染计划卡与批准/取消按钮。
   * 批准或取消后该标记清掉，按钮随之消失。
   */
  planPending?: boolean
  /** 该轮对应计划的 planId；批准时用它定位要续跑的计划 */
  planId?: string
  /**
   * 入口参与者的身份 id（SSE `participant` 帧 kind=gateway 时给的 `gw-…`）。
   *
   * <p>为什么记在轮上：入口判定模型的推理是入口块（网关块）的思考，
   * 并行 / 嵌套时它可能被决策行、说明行挡在中间。投影层按这个 id 把它找回来，
   * 避免「入口只有判定句、没有思考框」。历史回放没有该字段，走位置口径。
   */
  entryParticipantId?: string
  /**
   * 入口参与者的展示名（与 {@link entryParticipantId} 同一帧 `kind=gateway` 的 `name`）。
   *
   * <p>为什么记在轮上：虚拟根试跑（直接运行某个业务方案）里，本轮方案自己就是入口，
   * 只有这一帧带它的名字，方案身份块不会出现。MA 中栏的协调人卡片标题据此兜底；
   * 主页对话的入口是「智能网关」，投影会按入口 id 与计划所属方案比对，绝不拿它冒充方案名。
   * 历史回放没有该字段时按空处理，标题仍先读方案身份块。
   */
  entryParticipantName?: string
  /**
   * 本轮是「点选项续作」，由同一位专家直接接着跑，**不走入口判定**。
   *
   * <p>为什么记在轮上：投影层要据此决定「先不出块、等入口报身份」这条拦截是否适用。
   * 续作轮本来就没有入口判定，若也去等身份，专家自己的思考会被误判成入口判定，
   * 或者在等不到身份时整块不画。历史回放没有该字段，按新问题（期待入口）处理。
   */
  continuation?: boolean
  /**
   * 本轮的块被「跨轮接管」改写过的次数（前端态）。
   *
   * <p>为什么需要它：续跑轮会把上一轮那张等待卡收走（见 {@code absorbWaitingWorkflowCards}），
   * 被改写的旧轮通常已经结算，投影缓存按「轮 key」记着旧的签名，改块后不会再重算。
   * 这个计数进入签名与缓存键，改一次就作废一次缓存，旧卡才会真的从页面上消失。
   */
  revision?: number
  /**
   * 块 id 的自增序号（前端态）。每分配一块 +1，随快照持久化。
   *
   * <p>为什么不放到模块级全局计数器：刷新恢复、切换会话、同页多轮并存时，
   * 只有「每轮各记各的」才能保证 id 不撞、也不因别的会话推进而跳号。
   */
  blockSeq?: number
  /**
   * 这一次上场的结论先到、正文还没进块时的暂存（前端态）。
   *
   * <p>只挂到边界之后新到的正文上，不回写更早一次。按事件重放时会重新算，
   * 不落库。afterId 是这次上场边界块的 id；空串表示从本轮开头算。
   */
  pendingVisitConclusion?: { afterId: string; text: string }
  /**
   * 方案停等「下一条再给内容」之后补上的用户消息。
   *
   * <p>位置固定在第一句回执后面，仍挂在原来的方案轮上，不另起助手轮。
   * 直播由发送路径写入；回放由落库 USER 事件折回这一轮。
   */
  followUpUsers?: Array<{
    key: string
    text: string
    images?: string[]
    attachments?: ChatTurn['attachments']
    afterChoiceEventId?: number
  }>
}

/**
 * 对话流内 Router 编排卡的数据。
 * 来源是 obs span 树（只读），不是试跑业务消息；不写库、不回放进 agent_run_event。
 */
export interface RouterTraceView {
  /** 泳道模型；null 表示本轮追踪数据还没出现 */
  model: OrchestrationLaneModel | null
  /** 中文事件列表（与泳道联动高亮）；无数据时为空数组 */
  events: OrchestrationLaneEvent[]
  /** 原始步骤：仅用于包络修正父区间，不参与泳道行 */
  spans: ObsSpan[]
  /** 最近一轮 trace 主键；用于「完整链路」 */
  traceId: string
  /** 试跑会话主键；链路抽屉的兜底展示 */
  sessionId: number | null
  /** 加载失败说明；空串表示正常 */
  error: string
  /** 是否正在加载 */
  loading: boolean
}
