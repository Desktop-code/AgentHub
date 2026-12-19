/**
 * 工作流列表切回刷新标记。所属域：workflow。
 *
 * 列表与编辑页分属两个 KeepAlive 页签。编辑页发布、切换默认版本、保存草稿，
 * 以及列表侧新建 / 复制，都会让已缓存的列表过期。普通侧栏切回没有这些动作时保持原列表。
 */

/** 列表缓存是否已过期；切回列表时消费一次 */
let workflowListStale = false

/**
 * 标记工作流列表需要在下次激活时重拉。
 * 发布、删除、新建、复制、保存草稿、切换默认版本后调用。
 */
export function markWorkflowListStale() {
  workflowListStale = true
}

/**
 * 取出并清除列表过期标记。
 *
 * @return true 表示这次切回需要重拉列表
 */
export function consumeWorkflowListStale(): boolean {
  const stale = workflowListStale
  workflowListStale = false
  return stale
}
