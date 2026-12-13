/**
 * 路由事件正文的参与者解析。所属域：runtime（前端展示）。
 *
 * <p>为什么单独一个文件：这条解析同时被「思考分块」（`trialMessages`）和
 * 「工作台消息流投影」（`workbenchParticipantFeed`）使用。放在无别名、无第三方依赖的
 * 纯模块里，两条链路才能共用同一套口径，也不会给 Node 直跑的单测引入 `@/` 解析问题。
 *
 * <p>必须同时认两种真实写法：
 * <ul>
 *   <li>判路由 / 路由后串行：`路由到 名称（key），依据：…`；</li>
 *   <li>固定模板 / 竞争选优：`固定并行 1/2 · 名称（key）`。</li>
 *   <li>方案按依赖并行派工：`本轮计划 2/5 · 名称（key）`。</li>
 * </ul>
 * 只认一种，就会让另一类参与者在消息流里彻底隐身。
 */

/**
 * 固定 / 串行模板的子块标题前缀（含序号与作者）；「本轮计划」是方案按依赖派工的同一形状。
 *
 * <p>「动态补人」是补人确认后派给新成员的同一形状上场行（`动态补人 3/3 · 文稿起草（key）`）：
 * 它同样只表示「这一位开始」,不是方案主说的话。漏掉它时，回放会把这条派工行当成
 * 方案主的又一条短句，补人之后的过程全并回上一位成员卡。
 */
const CHILD_TITLE_PATTERN = /^(固定并行|固定串行|路由后串行|竞争选优|本轮计划|动态补人)\s*\d+\s*\/\s*\d+\s*·\s*([\s\S]+)$/

/**
 * 解析「固定并行 1/2 · 名称（key）[ · 同题作答][ · ★ 选中]」。
 *
 * @param raw 路由事件正文
 * @return 作者名与 route_key；不是这类标题时为空
 */
export function parseChildTitle(raw: string): { name: string; key: string } | undefined {
  const matched = CHILD_TITLE_PATTERN.exec((raw || '').trim())
  if (!matched) {
    return undefined
  }
  // 尾部状态词是模板自己加的说明，不属于名字
  const rest = (matched[2] || '')
    .replace(/\s*·\s*★\s*选中\s*$/, '')
    .replace(/\s*·\s*同题作答\s*$/, '')
    .trim()
  const keyed = /^(.+?)[（(]([^）)]*)[）)]$/.exec(rest)
  if (keyed) {
    return { name: (keyed[1] || '').trim(), key: (keyed[2] || '').trim() }
  }
  return { name: rest, key: '' }
}

/**
 * 是否是「下一位成员上场」的派工行（固定并行 1/2 · X / 本轮计划 2/5 · X …）。
 *
 * <p>这类行只表示成员开始，不是方案主说的话。直播里它偶尔会沿用上一条方案主身份
 * （scheme-main）到达；调用方据此把它按普通派工处理，不能变成第二条方案主消息。
 *
 * @param raw 路由事件正文
 * @return true 表示成员派工 / 上场行
 */
export function isChildDispatchLine(raw: string): boolean {
  return CHILD_TITLE_PATTERN.test((raw || '').trim())
}

/**
 * 从一条路由事件正文里取参与者名与 route_key。
 *
 * <p>消息流按名字分块、正文与文件按名字归位都靠它。
 *
 * @param raw 路由事件正文
 * @return 参与者名与 route_key；决策块 / 方案结论 / 说明句返回空
 */
export function parseRouteParticipant(raw: string): { name: string; key: string } | undefined {
  const text = (raw || '').trim()
  if (!text || text.startsWith('路由决策') || text.startsWith('方案结论')) {
    return undefined
  }
  const child = parseChildTitle(text)
  if (child?.name) {
    return child
  }
  const matched = /^路由到\s*(.+?)(?:（([^）]*)）)?(?:，依据[：:]\s*(.*))?$/s.exec(text)
  if (!matched) {
    return undefined
  }
  const name = (matched[1] || '').trim().replace(/，$/, '')
  if (!name) {
    return undefined
  }
  return { name, key: (matched[2] || '').trim() }
}

/**
 * 方案主「机械交回」语句的特征词。所属域：runtime（前端展示）。
 *
 * <p>平台只在三类动作上写这种句子：闸门不通过把活交回原成员、修复后再交给闸门复检、
 * 缺结论停等后用户点「让检查重新检查」。它们是「同一位成员又上场」的交接，
 * 不是主及时纠错；中栏投影据它开新访次，回放据它把后续正文贴回真正的说话人。
 *
 * <p>只认这三个机械词，不按某两句完整中文写死：文案由后端按角色拼，
 * 句中前后缀会变（「未通过检查，交回 X」「修复完成，交给 Y 复检」）。
 */
const REWORK_HANDOFF_PATTERN = /(交回|复检|重新检查)/

/**
 * 这一行是不是把同一位成员再次带上场的机械交接。
 *
 * @param raw 路由块正文
 * @return true 表示交回 / 复检 / 重新检查
 */
export function isReworkHandoffLine(raw: string): boolean {
  const text = (raw || '').trim()
  if (!text || !REWORK_HANDOFF_PATTERN.test(text)) {
    return false
  }
  /*
   * 普通派工行的「依据」里可能顺带出现这些词（「依据：上一轮交回…」），
   * 它们不是交接句本身，不能据此换人 / 开新访次。
   */
  return !text.startsWith('路由到') && !text.startsWith('路由后串行') && !text.startsWith('本轮计划')
}

/**
 * 这一行是不是方案主自己说的判定短句（「无严重偏离，交给 X」这类）。
 *
 * <p>为什么单独一个判定：这三句既像「交给某位成员」，又确实是方案主的话。
 * 回放给块贴身份、投影决定它算交接还是算成员上场行时，都必须先把它排除在
 * 「机械交接行」之外，否则会把方案主的判定当成成员二次上场。
 *
 * @param raw 路由块正文
 * @return true 表示主及时纠错的判定短句
 */
export function isMainJudgmentLine(raw: string): boolean {
  return /^(?:无严重偏离|存在严重偏离|仍有严重偏离)/.test((raw || '').trim())
}

/**
 * 这一行是不是「方案主把活交给某位成员」的机械行（派工 / 交回 / 复检 / 重新检查）。
 *
 * @param raw 路由块正文
 * @return true 表示成员上场行
 */
export function isMemberHandoffLine(raw: string): boolean {
  return isChildDispatchLine(raw) || isReworkHandoffLine(raw)
}

/**
 * 从机械交接行里认领被交回的成员。
 *
 * <p>取候选名单里**被这句话包含的最长名字**：同名前缀（「游戏实现」与
 * 「游戏实现检查」）互相抢人时，长名优先，短名不会误吃。
 *
 * @param raw   路由块正文
 * @param names 候选成员名（计划名单 / 回放里已登记的身份名）
 * @return 被交回的成员名；不是机械交接行或没点到候选名时为空串
 */
export function reworkHandoffTargetOf(raw: string, names: Iterable<string>): string {
  if (!isReworkHandoffLine(raw)) {
    return ''
  }
  const text = (raw || '').trim()
  let hit = ''
  for (const name of names) {
    const title = (name || '').trim()
    if (title && text.includes(title) && title.length > hit.length) {
      hit = title
    }
  }
  return hit
}
