/**
 * 工具胶囊的聚合规则。所属域：runtime（前端展示）。
 *
 * <p>为什么单独成纯模块：同一参与者、同一工具名可能被引擎并行扇出多路（`searchKnowledgeBase`
 * 一次打出 5 路很常见）。逐条并列会堆出一片蓝条 / 红条，真正的首错被淹没。
 * 这里把「按工具名聚合 + 首错优先」写成可单测的纯函数，组件只负责渲染。
 *
 * <p>不依赖 Vue、不依赖 `@/` 别名，可在 node 里直接测。
 */

import { readSandboxMarker } from '../sandboxMarker.ts'

/** 聚合所需的一步（与 ProcessStep 的展示字段同形，避免拉入整个类型模块） */
export interface ToolStepLike {
  type: string
  title?: string
  text?: string
  state?: 'running' | 'done' | 'error'
  /** 本次调用是否实际走容器后端；缺省＝目录隔离或旧数据 */
  sandbox?: 'container'
}

/** 聚合后的胶囊 */
export interface ToolPill {
  /** 参与者 key + 工具名，保证同轮同名只一条 */
  key: string
  name: string
  /** 还有 running → running；否则有失败 → error；否则 done */
  state: 'running' | 'done' | 'error'
  /** 调用总次数 */
  total: number
  /** running 中的次数 */
  running: number
  /** 失败次数 */
  failed: number
  /** 成功次数 */
  ok: number
  /** 首错短句（不含「撞限」之外的改写） */
  firstError: string
  /** 逐次入参 / 出参 + 首错 */
  detail: string
  /** 这一条胶囊的调用是否走容器；缺省＝目录隔离或旧数据 */
  sandbox?: 'container'
}

/**
 * 容器标记的展示后缀。集中在这里，方案卡与工作流卡共用同一口径。
 *
 * @param sandbox 本次调用是否走容器
 * @return 需要展示时为「 【容器】」，否则空串
 */
export function toolSandboxTag(sandbox?: 'container'): string {
  return sandbox === 'container' ? ' 【容器】' : ''
}

/**
 * 从工具结果正文里摘出后端附带的「首次失败原因」。
 *
 * @param text 工具结果正文
 * @return 一句话；没有该段时为空串
 */
export function firstFailureOf(text: string): string {
  const matched = /首次失败原因（([^）]*)）：([\s\S]+)$/.exec((text || '').trim())
  if (!matched) {
    return ''
  }
  const body = (matched[2] || '').trim().split('\n')[0].trim()
  return body.length > 120 ? `${body.slice(0, 120)}…` : body
}

/**
 * 工具标题里的工具名。
 *
 * <p>后端真实格式有两段（见 `TrialTexts.toolDisplay`）：
 * <ul>
 *   <li>{@code 调用工具 searchKnowledgeBase，参数 {"query":"年假"}}；</li>
 *   <li>没有参数时只有 {@code 调用工具 searchKnowledgeBase}。</li>
 * </ul>
 * 失败时再拼 {@code · 失败}。若把「，参数 …」一起当名字，每次调用都会因为参数不同
 * 变成不同工具名，同名并行就永远合并不了——这是原先胶囊堆成一片的直接原因。
 *
 * @param title 工具步骤标题
 * @return 纯工具名；认不出时返回「工具」
 */
export function toolNameOf(title: string): string {
  const text = (title || '').trim()
  if (!text) {
    return '工具'
  }
  // 去掉失败后缀
  let name = text.replace(/\s*·\s*失败\s*$/, '').trim()
  // 去掉「调用工具 」前缀
  name = name.replace(/^调用工具\s*/, '').trim()
  // 切掉参数段：「，参数 …」/ ", params …"
  const argsAt = name.search(/[，,]\s*参数/)
  if (argsAt >= 0) {
    name = name.slice(0, argsAt).trim()
  }
  // 兼容「工具名（{...}）」这种括号带参数的写法
  name = name.replace(/[（(]\s*[{[]?[\s\S]*$/, '').trim()
  return name || '工具'
}

/**
 * 工具调用行里的参数段（用于详情展示）。
 *
 * @param title 工具步骤标题
 * @return 参数字符串；没有参数时为空串
 */
export function toolArgsOf(title: string): string {
  const matched = /[，,]\s*参数\s*([\s\S]+)$/.exec((title || '').trim())
  return matched ? (matched[1] || '').trim() : ''
}

/**
 * 按工具名聚合胶囊。
 *
 * <p>规则（与拍板一致）：
 * <ul>
 *   <li>同一工具名的所有调用合成一条，计数正确；不同工具名分开；</li>
 *   <li>还有 running 时整条显示 running（不再并列多条蓝条）；</li>
 *   <li>全部结束后：有失败就是 error（写明成功 / 失败次数），全成功是 done（写总次数）；</li>
 *   <li>首错只取**第一条非熔断失败**的原因，后续撞限条目不得覆盖它；</li>
 *   <li>详情保留每一次的入参与出参，不丢任何一次结果。</li>
 * </ul>
 *
 * @param cardKey 参与者 key（用作聚合胶囊的 key 前缀）
 * @param steps   该参与者的思考 / 工具步
 * @return 胶囊列表，按工具首次出现顺序
 */
export function aggregateToolPills(cardKey: string, steps: ToolStepLike[]): ToolPill[] {
  const list = Array.isArray(steps) ? steps : []
  const order: string[] = []
  const groups = new Map<string, {
    /** 展示名 */
    name: string
    /** 这一组是否都是容器调用；容器与目录分组，避免混合后误标 */
    container: boolean
    total: number
    running: number
    failed: number
    ok: number
    firstError: string
    detail: string[]
  }>()

  const ensure = (name: string, container: boolean) => {
    // 同名但先后落在不同后端时拆成两条：中途降级后，目录调用不能被并进容器那条
    const key = `${name}\u0000${container ? 'container' : 'directory'}`
    let group = groups.get(key)
    if (!group) {
      group = { name, container, total: 0, running: 0, failed: 0, ok: 0, firstError: '', detail: [] }
      groups.set(key, group)
      order.push(key)
    }
    return group
  }

  for (let i = 0; i < list.length; i += 1) {
    const step = list[i]
    if (!step || step.type !== 'tool_call') {
      continue
    }
    const title = (step.title || '').trim()
    const name = toolNameOf(title)
    const next = list[i + 1]
    const hasResult = next && next.type === 'tool_result'
    // 容器标记优先认结构化字段；旧投影只在结果正文里带标记时也能识别
    const resultScan = hasResult ? readSandboxMarker(next.text) : { text: '', container: false }
    const container = step.sandbox === 'container' || resultScan.container
    const group = ensure(name, container)
    group.total += 1

    // 还在跑：只计 running，不提前画成功 / 失败
    if (step.state === 'running') {
      group.running += 1
      continue
    }

    const detail = resultScan.text.trim()
    const failed = step.state === 'error' || title.includes('失败')
    if (failed) {
      group.failed += 1
      // 首错只认第一条真正的原因；撞限文案不覆盖它
      if (!group.firstError) {
        group.firstError = firstFailureOf(detail) || shortOf(detail || title)
      }
    } else {
      group.ok += 1
    }
    group.detail.push(`第 ${group.total} 次\n入参：${(step.text || '').trim() || '（无）'}\n出参：${detail || '（无）'}`)
    if (hasResult) {
      i += 1
    }
  }

  return order.map((key) => {
    const group = groups.get(key)!
    const state: ToolPill['state'] =
      group.running > 0 ? 'running' : group.failed > 0 ? 'error' : 'done'
    return {
      key: `${cardKey}:tool:${group.container ? 'container:' : ''}${group.name}`,
      name: group.name,
      state,
      total: group.total,
      running: group.running,
      failed: group.failed,
      ok: group.ok,
      firstError: group.firstError,
      detail: group.detail.join('\n\n'),
      ...(group.container ? { sandbox: 'container' as const } : {})
    }
  })
}

/**
 * 正文里的英文调用名换成目录里的中文标题。
 *
 * <p>胶囊已经用 {@link toolFaceName}。模型仍会在正文里写出调用名，直播和回放都走这里，
 * 不另做一套清洗。目录还没到、或名字对不上标题时原样留下，不写死某一组函数名。
 * 只替换独立的标识符，避免把更长的名字截断。
 *
 * @param text   用户可见正文
 * @param titles 调用名 → 工具项标题
 * @return 替换后的正文
 */
export function maskToolCallNames(text: string, titles?: Readonly<Record<string, string>>): string {
  const raw = text || ''
  if (!raw || !titles) {
    return raw
  }
  const entries = Object.entries(titles)
    .filter(([name, title]) => {
      const key = (name || '').trim()
      const face = (title || '').trim()
      // 只换驼峰或下划线调用名，避免目录里的普通英文单词误伤正文
      return !!key && !!face && key !== face && !/[\u4e00-\u9fff]/.test(key)
        && (/[a-z][A-Z]/.test(key) || key.includes('_'))
    })
    .sort((left, right) => right[0].length - left[0].length)
  let out = raw
  for (const [name, title] of entries) {
    const escaped = name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
    out = out.replace(new RegExp(`(?<![A-Za-z0-9_])${escaped}(?![A-Za-z0-9_])`, 'g'), title)
  }
  return out
}

/**
 * 工具详情里被序列化收成字面量的换行，还原成真正的换行。
 *
 * <p>只影响展示。工作区读文件的返回在落盘和工具协议里仍是原样，
 * 这里不改写入内容，也不把已经是换行的文本再处理一遍。
 *
 * @param raw 胶囊详情
 * @return 可放进 pre 的文本
 */
export function presentToolDetail(raw: string): string {
  const text = raw || ''
  if (!text.includes('\\')) {
    return text
  }
  return text.replace(/\\r\\n/g, '\n').replace(/\\n/g, '\n').replace(/\\r/g, '\n').replace(/\\t/g, '\t')
}

/**
 * 胶囊上显示的中文名。
 *
 * <p>调用名（`searchKnowledgeBase`）只做聚合键。给人看的是工具项上已有的 `title`。
 * 这里不维护英文到中文的对照表：目录里没有标题、名字本身也不是中文时，退回「工具」，
 * 不把函数名铺到胶囊上。
 *
 * @param name   调用名或节点上已有的展示名
 * @param titles 调用名 → 工具项标题；没有目录时可不传
 * @return 中文展示名
 */
export function toolFaceName(name: string, titles?: Readonly<Record<string, string>>): string {
  const raw = (name || '').trim()
  const titled = raw && titles ? (titles[raw] || '').trim() : ''
  if (titled) {
    return titled
  }
  // 工作流节点名、历史文案本身已是中文时直接用，不再套一层译名
  if (raw && /[\u4e00-\u9fff]/.test(raw)) {
    return raw
  }
  return '工具'
}

/**
 * 把一段失败正文压成一句短说明。
 *
 * @param raw 失败正文
 * @return 一句话；空正文给「未记录到首错」
 */
function shortOf(raw: string): string {
  const text = (raw || '').trim()
  if (!text) {
    return '未记录到首错'
  }
  const first = text.split('\n')[0].trim()
  return first.length > 120 ? `${first.slice(0, 120)}…` : first
}
