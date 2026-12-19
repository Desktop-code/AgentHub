/**
 * RAG 解析文本的按需归一化索引。所属域：rag。
 *
 * 打开文档时只保存原文。第一次切片定位才扫出归一化文本；
 * 原文下标映射按定位实际用到的区间补齐，避免解析文本一变化就给每个字符建完整 map。
 * 归一化口径与原先逐字符实现完全一致：连续空白折叠、行首 Markdown 记号跳过。
 */

/** 按需索引：定位时再取归一化文本和原文下标 */
export interface LazyParseIndex {
  /** 原解析文本 */
  raw: string
  /**
   * 归一化全文。第一次定位时才扫描原文，不附带逐字符 map。
   *
   * @return 折叠空白并去掉行首记号后的文本
   */
  text: () => string
  /**
   * 归一化下标对应的原文下标。只把 map 补到本次用到的位置。
   *
   * @param normIndex 归一化文本下标；等于 text 长度时返回原文长度
   * @return 原文下标
   */
  originAt: (normIndex: number) => number
}

/**
 * 行首 Markdown 记号的长度（只含记号本身，不含其后的空白）。
 *
 * @param text 原文本
 * @param i    行首下标
 * @return 需要跳过的字符数；不是记号返回 0
 */
export function lineMarkerLength(text: string, i: number): number {
  const first = text[i]
  if (first === '#') {
    let n = 0
    while (text[i + n] === '#') {
      n++
    }
    const next = text[i + n]
    return n <= 6 && (next === undefined || /\s/.test(next)) ? n : 0
  }
  if (first === '-' || first === '*' || first === '+') {
    return /\s/.test(text[i + 1] ?? '') ? 1 : 0
  }
  if (/\d/.test(first)) {
    let n = 0
    while (/\d/.test(text[i + n] ?? '')) {
      n++
    }
    const punct = text[i + n]
    return punct && '.、)'.includes(punct) && /\s/.test(text[i + n + 1] ?? '') ? n + 1 : 0
  }
  return 0
}

/**
 * 扫描原文，产出归一化文本；需要时同步写入原文下标。
 *
 * @param raw     解析文本
 * @param fillMap true 时写入 map
 * @param mapNeed 需要的 map 长度（含末位时可传到 text.length+1）；Infinity 表示全量
 * @return 归一化文本，以及可选的已填 map
 */
function scanNormalized(
  raw: string,
  fillMap: boolean,
  mapNeed: number
): { text: string; map: number[] } {
  let text = ''
  const map: number[] = []
  let pendingSpace = -1
  let lineStart = true
  let finished = true
  for (let i = 0; i < raw.length; i++) {
    // 只补前缀映射时可以提前停；末位原文长度必须等全文扫完再写
    if (fillMap && Number.isFinite(mapNeed) && map.length >= mapNeed && text.length >= mapNeed) {
      finished = false
      break
    }
    const ch = raw[i]
    if (ch === '\n') {
      lineStart = true
    }
    if (lineStart) {
      const marker = lineMarkerLength(raw, i)
      if (marker > 0) {
        i += marker - 1
        continue
      }
    }
    if (/\s/.test(ch)) {
      if (text.length > 0 && pendingSpace < 0) {
        pendingSpace = i
      }
      continue
    }
    lineStart = false
    if (pendingSpace >= 0) {
      if (fillMap) {
        map.push(pendingSpace)
      }
      text += ' '
      pendingSpace = -1
    }
    if (fillMap) {
      map.push(i)
    }
    text += ch
  }
  if (fillMap && finished && map.length === text.length) {
    map.push(raw.length)
  }
  return { text, map }
}

/**
 * 一次性构建完整归一化视图。仅给对照测试使用；文档页打开时不要走这条路径。
 *
 * @param raw 解析文本
 * @return 归一化文本与逐字符原文下标
 */
export function normalizeWithIndex(raw: string): { raw: string; text: string; map: number[] } {
  const built = scanNormalized(raw, true, Number.POSITIVE_INFINITY)
  return { raw, text: built.text, map: built.map }
}

/**
 * 为一段解析文本建立按需索引。
 *
 * @param raw 解析文本
 * @return 懒索引；空串也可建立，定位时再决定是否扫描
 */
export function createLazyParseIndex(raw: string): LazyParseIndex {
  /** 归一化文本；null 表示还没扫过 */
  let normalized: string | null = null
  /** 已补齐的原文下标；按定位需要增长 */
  let map: number[] = []

  return {
    raw,
    text() {
      if (normalized == null) {
        // 检索只需要字符串，这一步仍不分配逐字符 map
        normalized = scanNormalized(raw, false, Number.POSITIVE_INFINITY).text
      }
      return normalized
    },
    originAt(normIndex: number) {
      const text = this.text()
      const clamped = Math.max(0, Math.min(Math.floor(normIndex) || 0, text.length))
      // 末位要带到原文长度；中间下标只补到当前定位点
      const need = clamped >= text.length ? text.length + 1 : clamped + 1
      if (map.length < need) {
        map = scanNormalized(raw, true, need).map
      }
      return map[clamped] ?? raw.length
    }
  }
}
