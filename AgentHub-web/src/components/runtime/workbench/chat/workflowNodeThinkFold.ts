/**
 * 工作流节点「思考与工具执行过程」的默认开合。所属域：runtime（前端展示）。
 *
 * <p>只服务工作流节点内部那一块思考折叠。方案参与者卡、单 Agent、智能网关仍走
 * {@code isThinkOpenByDefault}，这里不改它们的判定。
 *
 * <p>口径与 MA 已定显示对齐：直播里思考还在输出时保持展开；工具开始调用不因此收起
 * 还在写的思考；正文、报错或产物出现后收起。刷新时打开节点工具已经在上面，保持收起。
 * 节点结束、回放默认收起。纯计算，不碰 DOM，也不依赖 {@code @/} 别名，便于单测直接引用。
 */

/** 节点思考折叠判定只读这些字段，不绑整份卡片。 */
export interface WorkflowNodeThinkFoldShape {
  /** AGENT / TOOL / …；图上 TOOL 节点本身就算已经出现工具 */
  type?: string
  /** PENDING / RUNNING / SUCCESS / FAILED / … */
  status?: string
  /** 节点正文；有字即视为结果已出现 */
  output?: string
  /** 节点写出的文件；有文件即视为产物已出现 */
  files?: unknown[]
  /** 节点过程步；TOOL 步表示工具已经开始或已经返回 */
  steps?: Array<{ type?: string }>
}

/**
 * 这个节点是否已经出现工具调用。
 *
 * <p>图上 TOOL 节点本身就是一次工具；AGENT 节点内部工具落在 {@code steps} 的 TOOL 步。
 * 工具一开始（running）就算出现，不必等结果。
 *
 * @param node 节点视图（只需种类与过程步）
 * @return true 表示已经有工具
 */
export function wfNodeHasTool(node: WorkflowNodeThinkFoldShape): boolean {
  if ((node.type || '').toUpperCase() === 'TOOL') {
    return true
  }
  const steps = Array.isArray(node.steps) ? node.steps : []
  return steps.some((step) => step.type === 'TOOL')
}

/**
 * 这个节点的真实结果是否已经出现：正文、失败报错或文件产物。
 *
 * <p>思考还在写、工具还在跑时，这些都还没有，折叠不能因为工具出现就收。
 * 失败态即使正文还没写上，也按报错收起，避免失败节点一直撑开思考。
 *
 * @param node 节点视图（只需状态、正文、文件）
 * @return true 表示结果已出现，思考应默认收起
 */
export function wfNodeThinkResultShown(node: WorkflowNodeThinkFoldShape): boolean {
  if ((node.status || '').toUpperCase() === 'FAILED') {
    return true
  }
  if ((node.output || '').trim()) {
    return true
  }
  return Array.isArray(node.files) && node.files.length > 0
}

/**
 * 节点思考区是否应该默认展开。
 *
 * <p>直播：这一节点还在跑、思考还在写时保持展开。工具开始和工具返回都不收起，
 * 字继续写在展开的框里。正文、报错或产物出现后收起。
 *
 * <p>刷新：打开这个节点时工具已经在上面（{@code toolsAlreadyThere}），
 * 即使节点仍在跑，也保持收起。工具是看着它后出现的，不走这一支。
 *
 * <p>本轮不再流式、或节点已经不在跑（结束 / 回放）时，一律收起。
 *
 * @param running            这一节点是否仍在运行
 * @param streaming          本轮是否仍在流式输出
 * @param hasTool            这一节点是否已经出现工具
 * @param resultShown        这一节点的正文 / 报错 / 产物是否已经出现
 * @param toolsAlreadyThere  打开这个节点时工具是否已经在上面
 * @return true 表示默认展开思考区
 */
export function wfNodeThinkOpenByDefault(
  running: boolean,
  streaming: boolean,
  hasTool: boolean,
  resultShown: boolean,
  toolsAlreadyThere = false
): boolean {
  // 回放、本轮结束、节点已不在跑：默认收起，点开仍能看思考
  if (!streaming || !running) {
    return false
  }
  // 正文 / 报错 / 产物出现：思考这一段结束，按原口径收起
  if (resultShown) {
    return false
  }
  // 刷新时工具已经在节点上：不因为节点仍在跑就把已经落下的思考再展开
  if (toolsAlreadyThere && hasTool) {
    return false
  }
  // 仍在跑且还没有结果：展开。直播里已有工具也走这里，不因工具收起
  return true
}
