/**
 * 工作台内容框的「中间过程 / 最终结果」判定。所属域：runtime（前端展示）。
 *
 * <p>为什么单独一个纯模块：这条判定同时决定「框要不要限高四行」「要不要在框内跟滚」
 * 「流式结束后要不要放开高度」，散在组件里既容易各处不一致，也没法在 node 里直接测。
 * 这里只做纯计算，不碰 DOM、不依赖 Vue 与 `@/` 别名。
 */

/** 中间过程内容框最多显示几行：超过就在框内滚动，不再往页面上铺 */
export const BOX_MAX_LINES = 4

/**
 * 含表格、且默认展开的结果框最高约占一屏。
 * 中间过程即使有表仍先收四行；只有本轮最后一份和综答才直接用这个高度。
 */
export const RESULT_TABLE_MAX_HEIGHT = '70vh'

/** 中间过程判定需要的字段（与 ParticipantCard 的展示相关字段同形） */
export interface ContentBoxShape {
  /** gateway＝入口块（名称读配置）；actor＝专家 / 方案；conclusion＝方案带结论 */
  kind: 'gateway' | 'actor' | 'conclusion'
  /** 「方案」角标 */
  roleLabel?: string
  /** 内容框里的成文正文（专家结论 / 方案汇总） */
  answer: string
  /**
   * 是否是整轮结束后的最后一条真正结论。
   *
   * <p>直播过程中投影不会打这个标记，每一张内容框都限高。
   * 整轮结束后只有这一张放开高度。由投影标记，组件不自己猜「谁在最后」。
   */
  isFinal?: boolean
}

/**
 * 这个内容框是否按「中间过程」处理：最高四行、框内滚动。
 *
 * <p>直播过程中每一张内容框都限高。整轮结束后，只有真正的收尾卡（`isFinal`）放开高度。
 * 流式中不得把「当前最后一张已经有正文的卡」当成终局：那会让先写完的一块先铺满整屏。
 *
 * <p>思考框不走这条判定（见 {@link isThinkOpenByDefault}），因此「思考仍约四行」不受影响。
 * 综答是否限高不走这里，见 {@link isUnlimitedAnswerBox}。
 *
 * @param card      内容框所属的参与者
 * @param streaming 本轮是否仍在流式输出；为 true 时一律限高
 * @return true 表示按中间过程限高
 */
export function isMidProcessBox(card: ContentBoxShape, streaming: boolean): boolean {
  if (streaming) {
    return true
  }
  return card.isFinal !== true
}

/**
 * 综答（方案汇总那一条独立记录）不收进四行。
 *
 * <p>过程里的入口、分流、专家结果仍按四行滚动。汇总正文是流式往下长的终稿，
 * 高度跟文字走，不给展开箭头。
 *
 * @param card 内容框所属的参与者
 * @return true 表示这段正文不限高
 */
export function isUnlimitedAnswerBox(card: ContentBoxShape): boolean {
  return card.kind === 'conclusion'
}

/** 结果正文的限高口径：普通文本四行；含表则整表进入可滚动结果框 */
export type AnswerClamp = 'lines' | 'table'

/**
 * 正文是否含一张已经成形的表（GFM 管道表或裸 HTML 表）。
 *
 * <p>只认表头 + 分隔行，或围栏外的 `&lt;table`。代码块里的示例表不算，
 * 避免一段普通说明因为围栏示例被拉成整屏滚动。半张还没写出分隔行的表仍按普通文本，
 * 分隔行一到就整段改走表格口径，直播与回放读的是同一份正文。
 *
 * @param source 结果正文原文（Markdown）
 * @return true 表示这里有一张不该被四行裁切的表
 */
export function answerContainsMarkdownTable(source: string): boolean {
  if (!source || !source.trim()) {
    return false
  }
  const lines = source.replace(/\uFF5C/g, '|').split(/\r?\n/)
  let inFence = false
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i]
    if (/^\s*```/.test(line)) {
      inFence = !inFence
      continue
    }
    if (inFence) {
      continue
    }
    if (/<table\b/i.test(line)) {
      return true
    }
    if (!line.includes('|')) {
      continue
    }
    let delimAt = i + 1
    let blanks = 0
    while (delimAt < lines.length && !lines[delimAt].trim() && blanks < 2) {
      delimAt += 1
      blanks += 1
    }
    if (delimAt < lines.length && isTableDelimiterLine(lines[delimAt])) {
      return true
    }
  }
  return false
}

/**
 * 这段结果正文里有没有表。有表不等于默认铺开。
 *
 * <p>中间过程仍按四行收，见 {@link tableFoldedByDefault}。
 * 只有本轮最后一份（投影 {@code isFinal}）和综答，才默认整表放进结果框，
 * 最高 {@link RESULT_TABLE_MAX_HEIGHT}。
 *
 * @param source 结果正文原文
 * @return `table` 表示正文里有成形的表
 */
export function answerClampOf(source: string): AnswerClamp {
  return answerContainsMarkdownTable(source) ? 'table' : 'lines'
}

/**
 * 含表的这一张，默认要不要仍收成四行。
 *
 * <p>口径跟投影的终态标记走，不看专家名字：
 * 直播中每一张都还不是终局；整轮结束后只有 {@code isFinal} 那一张放开。
 * 综答（方案汇总）本来就不收四行。单 Agent 跑完后自己就是最后一张，
 * 所以独立对话里的表不会被收回四行。方案框里的子专家不是最后一张，有表也先收四行。
 *
 * @param card      内容框所属的参与者（含投影打上的 isFinal）
 * @param streaming 本轮是否仍在流式输出
 * @return true 表示先按四行收，点开后再看全表
 */
export function tableFoldedByDefault(card: ContentBoxShape, streaming: boolean): boolean {
  if (isUnlimitedAnswerBox(card)) {
    return false
  }
  return isMidProcessBox(card, streaming)
}

/**
 * GFM 分隔行：至少一格 `---`，允许对齐冒号。
 *
 * @param line 候选行
 * @return true 表示这是表分隔行
 */
function isTableDelimiterLine(line: string): boolean {
  const trimmed = line.trim()
  if (!trimmed.includes('-') || !trimmed.includes('|')) {
    return false
  }
  const cells = trimmed.replace(/^\|/, '').replace(/\|$/, '').split('|')
  return cells.length > 0 && cells.every((cell) => /^\s*:?-{3,}:?\s*$/.test(cell))
}

/**
 * 记住这张卡第一次被看到时，工具是不是已经在上面。所属域：runtime（前端展示）。
 *
 * <p>直播先上场、工具后到：第一次没有工具，之后即使出现「正在调用」或工具结果，
 * 也仍然记成「当时没有」。刷新把已落库的工具结果和卡片一起投影上来，第一次就算有工具。
 * 同一个键只记一次，后面的增量不能把「当时没有」改成「当时就有」。
 *
 * @param memory    本页各卡的第一次记录（键＝轮 + 卡）
 * @param key       这一张卡的稳定键
 * @param hasToolNow 此刻这张卡上是否已经有工具调用或工具结果
 * @return true 表示打开这张卡时工具就已经在
 */
export function toolsAlreadyThereOnFirstSight(
  memory: Map<string, boolean>,
  key: string,
  hasToolNow: boolean
): boolean {
  const known = memory.get(key)
  if (known !== undefined) {
    return known
  }
  memory.set(key, hasToolNow)
  return hasToolNow
}

/**
 * 思考区是否应该默认展开。所属域：runtime（前端展示）。
 *
 * <p>直播：这一位还在写思考时保持展开。工具开始（「正在调用」）和工具返回之后继续写的思考
 * 都在同一张卡的同一个框里，不因为出现了工具就收起。正文、报错或产物出现后，再按原来的方式收起。
 * 本轮不再是流式（结束后的回放）时，无论有没有工具都收起。
 *
 * <p>刷新：打开页面时工具结果已经在这张卡上（{@code toolsAlreadyThere}），
 * 即使这一轮仍被标成流式，也保持现在的收起。工具是看着它后出现的，不走这一支。
 *
 * <p>为什么不能只看 `answer` 是否为空：没有成文正文时，投影可能用补位句填进 `answer`，
 * 但这一位其实还在跑。调用方用 `pending` 和 `resultShown` 分开「还在生成」与「真实结果已出现」。
 * 工具胶囊是否出现不读这个返回值：直播里思考展开的同时，胶囊仍要显示。
 *
 * @param card               内容框所属的参与者
 * @param streaming          本轮是否仍在流式输出
 * @param pending            这位参与者是否仍未交出结果
 * @param hasTool            这一块是否已经出现工具调用 / 工具结果
 * @param resultShown        这一块的真实结果是否已经出现（网关/方案的判定句、专家的正文/报错/产物）
 * @param toolsAlreadyThere  打开这张卡时工具是否已经在上面（刷新为 true，直播后到的工具为 false）
 * @return true 表示默认展开思考区
 */
export function isThinkOpenByDefault(
  card: ContentBoxShape,
  streaming: boolean,
  pending: boolean,
  hasTool = false,
  resultShown = false,
  toolsAlreadyThere = false
): boolean {
  if (!streaming) {
    return false
  }
  // 正文 / 报错 / 产物出现：思考这一段结束，按原口径收起
  if (resultShown) {
    return false
  }
  // 刷新时工具结果已经在卡上：不因为本轮仍在流式就把已经落下的思考再展开
  if (toolsAlreadyThere && hasTool) {
    return false
  }
  // 仍在跑，或还没有正文：展开。直播里已有工具也走这里，字继续写在展开的框里
  if (pending) {
    return true
  }
  return !(card.answer || '').trim()
}

/**
 * 是否画出「思考与工具执行过程」这一行。所属域：runtime（前端展示）。
 *
 * <p>只有两种情形出现这一行：
 * <ol>
 *   <li><b>真的有推理正文</b>：直播、收口、刷新回放都一直留着，点开就是全文；</li>
 *   <li><b>仍处在第一拍</b>（还没有工具、也没有结果）：先把这一行摆上，等推理跟出来。</li>
 * </ol>
 *
 * <p>为什么工具已经开始、推理却还没到时**不出**这一行：补课 / 复检 / 打回后的第二次上场，
 * 模型常常先发工具调用、后发推理，中间这一点时间差里若照旧出折叠行，点开就是一个空框——
 * 看起来像「思考内容没了」。等推理真正到了，第一分支再把它显示出来，内容不丢。
 *
 * @param hasThink    这一块是否已经有推理正文
 * @param streaming   本轮是否仍在流式输出
 * @param pending     这位参与者是否仍未交出结果
 * @param hasTool     这一块是否已经出现工具调用 / 工具结果
 * @param resultShown 这一块的真实结果是否已经出现
 * @return true 表示画出折叠行
 */
export function showsThoughtToggle(
  hasThink: boolean,
  streaming: boolean,
  pending: boolean,
  hasTool: boolean,
  resultShown: boolean
): boolean {
  // 有推理：一直在。标题、点开全文、收起只收思考的行为都不变
  if (hasThink) {
    return true
  }
  // 工具或结果已到：思考这一拍结束，没有推理就不留空行
  if (hasTool || resultShown) {
    return false
  }
  // 仍在跑且什么都没出来：先把这一行摆上，等推理跟出来
  return streaming && pending
}

/**
 * 折叠区当前是否展开。所属域：runtime（前端展示）。
 *
 * <p>口径：用户点过就以覆盖值为准，否则用默认态。
 *
 * <p><b>实现约束（别改回 hasOwnProperty）</b>：覆盖表是 Vue 的 `reactive` 对象，
 * 首次点击写入的是**新键**。`Object.prototype.hasOwnProperty.call(overrides, key)`
 * 读缺失键时不会建立依赖，写进去也不会触发重渲染——轮次结束后没有别的响应式更新，
 * 表现就是「点了没反应」。这里直接读值（缺失时读到 undefined 同样会被追踪），
 * 首次写入即可让视图重新求值。
 *
 * @param overrides   用户折叠覆盖表（键＝轮 + 区段）
 * @param key         折叠键
 * @param defaultOpen 用户没点过时的默认态
 * @return true 表示展开
 */
export function foldOpenOf(
  overrides: Record<string, boolean>,
  key: string,
  defaultOpen: boolean
): boolean {
  const value = overrides[key]
  return typeof value === 'boolean' ? value : defaultOpen
}

/**
 * 点击一次后的覆盖值：在「当前实际展开态」上取反。
 *
 * @param overrides   用户折叠覆盖表
 * @param key         折叠键
 * @param defaultOpen 用户没点过时的默认态
 * @return 要写入覆盖表的值
 */
export function nextFoldValue(
  overrides: Record<string, boolean>,
  key: string,
  defaultOpen: boolean
): boolean {
  return !foldOpenOf(overrides, key, defaultOpen)
}

/** 正文「展开全文 / 收起」按钮的三种态：不出现、展开、收起 */
export type BodyExpandAction = 'none' | 'expand' | 'collapse'

/**
 * 正文展开按钮当前该画哪一种。
 *
 * <p>只作用于正文文字，不作用于文件行，也不作用于思考框。
 * 思考框是四行内滚动，没有这颗按钮。
 * 没超过四行时不给按钮：否则点下去高度不变，看起来像没反应。
 *
 * <p><b>正文还在流时一律不给按钮</b>：四行限高与框内跟滚照旧，但「展开全文」此刻点开也只是
 * 半截还在长的字，会让人误以为已经能看到全文。判定必须看**这一段正文自己**是否落定
 * （成员卡 / 工作流步骤的 `pending`，或工作流卡自己的运行态），不能看整轮是否还在流：
 * 上一张已经收口的卡，在后面成员还在跑时，超四行仍应出现「展开全文」。
 *
 * @param limited     这一块正文是否按四行截断（中间过程，或工作流所属方案还没结束）
 * @param expanded    用户是否已经点过展开
 * @param overflowing 正文实际高度是否超过四行
 * @param settled     这一段正文是否已经落定（不再流式输出）
 * @return none / expand / collapse
 */
export function bodyExpandAction(
  limited: boolean,
  expanded: boolean,
  overflowing: boolean,
  settled: boolean
): BodyExpandAction {
  if (!limited) {
    return 'none'
  }
  // 还在流：先藏按钮。判定放在 expanded 之前，流式中残留的展开标记也不许露出「收起」
  if (!settled) {
    return 'none'
  }
  if (expanded) {
    return 'collapse'
  }
  return overflowing ? 'expand' : 'none'
}

/**
 * 内容框当前应当占的高度：中间过程四行，最终结论不设限（流式中也一样）。
 *
 * <p>返回 CSS `max-height` 的值；`null` 表示不设上限（完整展开）。
 * 四行按行高折算，padding 由调用方在 CSS 里另计——这里只给「四行」这个语义上限。
 *
 * @param card         内容框所属的参与者
 * @param streaming    本轮是否仍在流式输出；只为兼容旧调用保留，不参与判定
 * @param lineHeightPx 单行高度（含行高，默认 22px ≈ 14px × 1.6）
 * @return CSS 长度；null 表示不限高
 */
export function boxMaxHeight(
  card: ContentBoxShape,
  streaming: boolean,
  lineHeightPx = 22
): string | null {
  return isMidProcessBox(card, streaming) ? `${BOX_MAX_LINES * lineHeightPx}px` : null
}

/**
 * 思考折叠行上的耗时。只格式化已经量到的毫秒，不编造。
 *
 * <p>不足 1 秒写毫秒；10 秒以内保留一位小数（与演示稿 `1.2s` 同形）；再长取整秒。
 *
 * @param ms 已观察到的毫秒；非数字或负数视为没有
 * @return 如 `1.2s`；没有可展示的时长时为空串
 */
export function formatThoughtElapsed(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) {
    return ''
  }
  if (ms < 1000) {
    return `${Math.round(ms)}ms`
  }
  const seconds = ms / 1000
  if (seconds < 10) {
    return `${seconds.toFixed(1)}s`
  }
  return `${Math.round(seconds)}s`
}
