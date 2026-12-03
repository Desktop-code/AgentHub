/**
 * 单次工具调用的容器执行标记解析。所属域：runtime（前端展示）。
 *
 * <p>后端只在「本次调用实际走容器后端」时，把 {@link SANDBOX_CONTAINER_MARKER} 拼进结果正文；
 * 这里负责剔除标记并给出是否有标记。旧回放没有该标记时一律按「不显示」处理，
 * 绝不按页面打开时的会话 sandboxMode 回填——否则中途降级与旧会话都会被误标。
 *
 * <p>不依赖 Vue、不依赖 `@/` 别名，可在 node 里直接单测。
 */

/** 与后端 SandboxCallMarker.CONTAINER 一致的内部标记；只用于识别，不直接展示 */
export const SANDBOX_CONTAINER_MARKER = '[SANDBOX_CONTAINER]'

/** 扫描结果：清洗后的正文 + 是否命中容器标记 */
export interface SandboxMarkerScan {
  /** 已剔除所有标记的正文 */
  text: string
  /** true 表示本次调用走过容器后端 */
  container: boolean
}

/**
 * 剔除正文里的容器标记。
 *
 * @param raw 原始正文；可空
 * @return 清洗后的正文与是否命中容器标记
 */
export function readSandboxMarker(raw?: string | null): SandboxMarkerScan {
  const text = raw || ''
  if (!text.includes(SANDBOX_CONTAINER_MARKER)) {
    return { text, container: false }
  }
  return { text: text.split(SANDBOX_CONTAINER_MARKER).join(''), container: true }
}
