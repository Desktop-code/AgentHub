/**
 * RAG 文档页切回刷新标记。所属域：rag。
 *
 * 知识库列表改名、改入库参数、重建或删除后，已缓存的文档页并不知情。
 * 这里只记「哪个库有已知变更」，文档页切回时再决定要不要重拉；
 * 不新增后端核对接口，也不按某一个知识库写特例。
 */

/** 有过已知变更的知识库 id；切回对应文档页时消费掉 */
const dirtyKbIds = new Set<number>()

/**
 * 记下某个知识库或其文档发生了已知变更。
 *
 * @param kbId 知识库主键；非法值忽略
 */
export function markRagDocsDirty(kbId: number) {
  if (typeof kbId === 'number' && Number.isFinite(kbId) && kbId > 0) {
    dirtyKbIds.add(kbId)
  }
}

/**
 * 取出并清除该库的变更标记。
 *
 * @param kbId 知识库主键
 * @return true 表示切回时需要按变更刷新
 */
export function consumeRagDocsDirty(kbId: number): boolean {
  if (!dirtyKbIds.has(kbId)) {
    return false
  }
  dirtyKbIds.delete(kbId)
  return true
}

/**
 * 当前列表里是否还有入库中或等待入库的文档。
 *
 * @param rows 文档行，至少带 status
 * @return true 表示切回后仍要刷新并恢复轮询
 */
export function hasIngestingDocs(rows: Array<{ status?: string | null }>): boolean {
  return rows.some((row) => row.status === 'RUNNING' || row.status === 'PENDING')
}
