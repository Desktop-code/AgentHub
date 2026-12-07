/**
 * 工作区冲突展示上下文。所属域：runtime（前端）。
 *
 * <p>冲突组来自 `GET /api/runtime/workspace/conflicts`，由会话容器（工作台对话页 / MA 调试页）
 * 拉取后 provide；产物卡 {@code FileCard} 只消费，不自己请求，避免每张卡各拉一遍。
 * 卡片按短文件名匹配冲突组，因此这里不向上层暴露 `.run`、冲突副本内部存储路径或主机路径。
 *
 * <p>匹配与数组兜底都收在本文件：产物行是「结果」而不是「过程」，
 * 冲突数据再怎么脏，也只能让冲突标记不出现，绝不能让已经画出来的产物行消失。
 */
import type { InjectionKey, Ref } from 'vue'
import type {
  WorkspaceConflictCandidateView,
  WorkspaceConflictGroupView,
  WorkspaceConflictRenameView
} from '@/api/runtime'
import type { ChatTurn } from '@/types/runtime'

/**
 * 页面内刚选完的临时回执。所属域：runtime（前端展示）。
 *
 * <p>只用于「接口已返回、时间线还没刷新」的一拍；刷新 / 回放一律从会话正本重建。
 * `turnKey` 是点击时那一轮助手消息的稳定键，后续追问产生新轮次时不再跟着搬到新轮末尾。
 * `signature` 由冲突组候选主键组成，同一路径再次出现新冲突时是另一条回执。
 */
export interface WorkspaceConflictPendingReceipt {
  /** 冲突组展示路径 */
  path: string
  /** 一句人话（例如「两份都保留，已分别改名为 …」） */
  text: string
  /** 作出选择的那一轮助手消息 key */
  turnKey: string
}

/** 回执表：冲突组签名 → 临时回执。 */
export type WorkspaceConflictReceipts = Record<string, WorkspaceConflictPendingReceipt>

/** 一轮里从会话正本重建出来的一条冲突回执。 */
export interface WorkspaceConflictTurnReceipt {
  /** 冲突组签名；与待选组同口径，旧回执不会被新冲突覆盖 */
  signature: string
  /** 冲突组展示路径 */
  path: string
  /** 回执正文 */
  text: string
}

/**
 * 一轮助手消息参与冲突锚定的最小信息。
 *
 * <p>只带轮次 key、该轮产物文件名，以及从会话正本（{@code workspace_conflict} 事件）
 * 重建出的回执与当轮改名映射；不把整轮块传进来，避免锚定逻辑依赖渲染细节。
 */
export interface WorkspaceConflictTurnView {
  key: string
  role?: string
  /** 该轮产出的文件名（短名或相对路径） */
  fileNames?: string[]
  /** 该轮从正本重建的回执；没有时为空 */
  receipts?: WorkspaceConflictTurnReceipt[]
  /** 该轮从正本重建的改名映射；没有时为空 */
  renames?: WorkspaceConflictRenameView[]
}

/** 某一轮里要画的一条冲突条目：待选冲突组，或已选回执。 */
export interface WorkspaceConflictChoiceEntry {
  /** 渲染 key：冲突组签名（同一路径不同轮次也不会撞） */
  key: string
  /** 冲突组签名，回执按它区分同一路径的多轮冲突 */
  signature: string
  /** 冲突组展示路径 */
  path: string
  /** 待选冲突组；已选完只剩回执时为空 */
  group?: WorkspaceConflictGroupView
  /** 已选回执文案；待选时为空 */
  receipt?: string
}

/** 冲突上下文：列表 + 解除动作 + 本轮已选结果 + 已改名映射。 */
export interface WorkspaceConflictContext {
  /** 当前会话未解除的冲突组 */
  groups: Ref<WorkspaceConflictGroupView[]>
  /**
   * 已按「两份都保留，分别改名」落盘的映射（当前接口值）。
   *
   * <p>历史产物行的文件名落的是改名前的短名；产物卡按 fromPath + 大小 + 产出者
   * 找到这一份后，展示名刷新成 toPath，下载继续用 entryId。
   */
  renames: Ref<WorkspaceConflictRenameView[]>
  /**
   * 改名映射的按轮快照：刚选完、时间线还没刷新时兜住作出选择的那一轮。
   *
   * <p>刷新 / 回放由会话正本里的 {@code workspace_conflict} 事件重建，不依赖这份快照。
   * 快照只服务作出选择的那一轮，新轮次的产物行不会拿到它。
   */
  roundRenames: Ref<Record<string, WorkspaceConflictRenameView[]>>
  /** 解除请求进行中，按钮防止连点 */
  resolving: Ref<boolean>
  /**
   * 刚选完的临时回执：冲突组签名 → 回执（含作出选择的轮次）。
   *
   * <p>只兜住「接口已返回、时间线还没刷新」的一拍；刷新 / 回放从会话正本重建，
   * 不把页面内存当成历史回执的唯一来源。
   */
  receipts: Ref<WorkspaceConflictReceipts>
  /**
   * 指定一份候选为正本。
   *
   * @param group       冲突组（用于取展示路径与签名）
   * @param candidateId 候选项清单主键
   * @param receipt     选完后展示的回执文案
   * @param turnKey     作出选择的那一轮助手消息 key
   */
  resolve: (
    group: WorkspaceConflictGroupView,
    candidateId: number,
    receipt: string,
    turnKey: string
  ) => Promise<void>
  /**
   * 两份都保留、分别改名。
   *
   * @param group   冲突组（用于取展示路径与签名）
   * @param receipt 选完后展示的回执文案
   * @param turnKey 作出选择的那一轮助手消息 key
   */
  keepBoth: (group: WorkspaceConflictGroupView, receipt: string, turnKey: string) => Promise<void>
}

/** provide / inject 键；缺省表示当前容器未接线，卡片不展示冲突入口。 */
export const WORKSPACE_CONFLICT_KEY: InjectionKey<WorkspaceConflictContext> = Symbol('workspaceConflicts')

/**
 * 冲突回执的规范视图：接口返回与会话事件正文共用这一份结构。
 *
 * <p>比后端 DTO 多一个 `downloadUrl`，由会话主键 + 清单主键现拼；
 * 正文里不存下载地址，避免把会话路径写进正本。
 */
export interface WorkspaceConflictReceiptView {
  /** 冲突组展示路径 */
  logicalPath: string
  /** 冲突组签名；与待选组同口径 */
  signature: string
  /** 解除方式：ADOPT / KEEP_BOTH */
  action: string
  /** 一句给用户看的回执文案 */
  receipt: string
  /** 分别改名后的正式文件；采用一份时为空数组 */
  renames: WorkspaceConflictRenameView[]
}

/**
 * 把解除接口返回值或 {@code workspace_conflict} 事件正文收成回执视图。
 *
 * <p>形状脏（半截 JSON、字段缺失、旧版本没有该字段）时返回 undefined：
 * 冲突回执是辅助展示，不能在渲染期抛错，也不能把半截数据画成「已处理」。
 *
 * @param raw       接口 `data.data` 或事件正文解析后的对象
 * @param sessionId 会话主键，用于拼按 entryId 的下载地址
 * @return 回执视图；不是合法回执时 undefined
 */
export function workspaceConflictReceiptOf(
  raw: unknown,
  sessionId?: number
): WorkspaceConflictReceiptView | undefined {
  if (!raw || typeof raw !== 'object') {
    return undefined
  }
  const data = raw as Record<string, unknown>
  const logicalPath = typeof data.logicalPath === 'string' ? data.logicalPath.trim() : ''
  const receipt = typeof data.receipt === 'string' ? data.receipt.trim() : ''
  if (!logicalPath || !receipt) {
    return undefined
  }
  const signature = typeof data.signature === 'string' ? data.signature.trim() : ''
  const action = typeof data.action === 'string' ? data.action.trim() : ''
  const rawRenames = Array.isArray(data.renames) ? data.renames : []
  const renames: WorkspaceConflictRenameView[] = []
  for (const item of rawRenames) {
    if (!item || typeof item !== 'object') {
      continue
    }
    const one = item as Record<string, unknown>
    const fromPath = typeof one.fromPath === 'string' ? one.fromPath.trim() : ''
    const toPath = typeof one.toPath === 'string' ? one.toPath.trim() : ''
    const entryId = Number(one.entryId)
    const size = Number(one.size)
    if (!fromPath || !toPath || !Number.isFinite(entryId) || entryId <= 0 || !Number.isFinite(size)) {
      continue
    }
    const displayName = typeof one.displayName === 'string' ? one.displayName.trim() : ''
    renames.push({
      fromPath,
      toPath,
      entryId,
      size,
      displayName: displayName || null,
      // 历史产物行的下载仍按这一行的清单主键取，两个按钮不会都打到同一份
      downloadUrl: sessionId
        ? `/api/runtime/workspace/download?sessionId=${sessionId}&entryId=${entryId}`
        : ''
    })
  }
  return { logicalPath, signature, action, receipt, renames }
}

/**
 * 把上下文里的冲突组收成一定能安全遍历的数组。
 *
 * <p>为什么必须有这一步：列表是从接口解包来的，形状错了（例如整包 `Result` 没拆）
 * 时若直接在模板里 `groups.find(...)`，抛出的 TypeError 会顺着渲染链上传，
 * 把整块对话区判成渲染失败——表现就是「收口后产物行整片消失，刷新才回来」。
 * 产物行只该受文件数据影响，不受这类辅助信息影响。
 *
 * @param groups 上下文里的原值，可能不是数组
 * @return 冲突组数组；形状不对时为空数组
 */
export function conflictGroupsOf(groups: unknown): WorkspaceConflictGroupView[] {
  if (!Array.isArray(groups)) {
    return []
  }
  return groups.filter((group): group is WorkspaceConflictGroupView =>
    !!group && typeof group === 'object' && Array.isArray((group as WorkspaceConflictGroupView).candidates)
  )
}

/**
 * 按产物文件名找它所属的冲突组。
 *
 * <p>短文件名按不区分大小写匹配：Windows 与 MySQL `utf8mb4_general_ci` 下
 * `Report.md` 与 `report.md` 是同一逻辑路径，前端展示也必须认成一组。
 * 产物事件有时只给末段短名，冲突清单给的是相对会话根的完整逻辑路径，因此先精确匹配，
 * 再对不带目录的短名按「以 / 短名 结尾」兜底。
 *
 * @param fileName 产物卡上的文件名（短名或相对路径）
 * @param groups   冲突组
 * @return 命中的冲突组；没有时 undefined
 */
export function matchConflictGroup(
  fileName: string | undefined,
  groups: WorkspaceConflictGroupView[]
): WorkspaceConflictGroupView | undefined {
  const target = (fileName || '').trim().toLowerCase()
  if (!target) {
    return undefined
  }
  const exact = groups.find((group) => (group.logicalPath || '').trim().toLowerCase() === target)
  if (exact) {
    return exact
  }
  if (target.includes('/')) {
    return undefined
  }
  return groups.find((group) => {
    const logical = (group.logicalPath || '').trim().toLowerCase()
    return logical.endsWith(`/${target}`)
  })
}

/**
 * 卡片上要展示的候选清单。
 *
 * <p>只有一份候选不构成冲突：后端在用户指定正本后会把它收成唯一 ACTIVE，
 * 这一拍可能还没刷新列表，卡片不能继续挂着单份候选的「同名冲突」标记。
 *
 * @param group 命中的冲突组，可空
 * @return 至少两份时的候选；否则空数组
 */
export function conflictCandidatesOf(
  group: WorkspaceConflictGroupView | undefined
): WorkspaceConflictCandidateView[] {
  const candidates = group && Array.isArray(group.candidates) ? group.candidates : []
  const usable = candidates.filter((candidate) => !!candidate && typeof candidate === 'object')
  return usable.length > 1 ? usable : []
}

/**
 * 把接口里的改名映射收成一定能安全遍历的数组。
 *
 * <p>同 {@link conflictGroupsOf}：形状脏时只能让展示名保持原样，不能在渲染期抛错。
 *
 * @param renames 上下文里的原值，可能不是数组
 * @return 改名映射；形状不对时为空数组
 */
export function conflictRenamesOf(renames: unknown): WorkspaceConflictRenameView[] {
  if (!Array.isArray(renames)) {
    return []
  }
  return renames.filter((rename): rename is WorkspaceConflictRenameView =>
    !!rename && typeof rename === 'object'
    && typeof (rename as WorkspaceConflictRenameView).fromPath === 'string'
    && typeof (rename as WorkspaceConflictRenameView).toPath === 'string'
  )
}

/**
 * 两个逻辑名是否指同一条路径：先精确匹配，产物只有末段短名时再按「/短名」后缀兜底。
 *
 * <p>兜底是单向的：候选（改名映射的旧短名 / 冲突组路径）可以带目录，产物行可能只给短名；
 * 反过来不能把「别处同名目录」误认成这一组，否则回执会拿错路径的新名。
 *
 * @param candidate 候选路径（改名映射里的旧短名 / 冲突组路径）
 * @param fileName  产物行上的文件名
 * @return true 表示同一条逻辑路径
 */
function sameLogicalName(candidate: string, fileName: string): boolean {
  const left = (candidate || '').replace(/\\/g, '/').trim().toLowerCase()
  const right = (fileName || '').replace(/\\/g, '/').trim().toLowerCase()
  if (!left || !right) {
    return false
  }
  if (left === right) {
    return true
  }
  return !right.includes('/') && left.endsWith(`/${right}`)
}

/**
 * 某条冲突路径在「各自更名」后的全部正式名。
 *
 * <p>用于回执：改名真正落盘后，以接口返回的新名为准，而不是点击前预演的名字。
 *
 * @param logicalPath 冲突组展示路径
 * @param renames     已改名映射
 * @return 新正式名列表；没改名时为空数组
 */
export function renamedPathsOf(
  logicalPath: string,
  renames: WorkspaceConflictRenameView[]
): string[] {
  return renames
    .filter((rename) => sameLogicalName(rename.fromPath, logicalPath))
    .map((rename) => (rename.toPath || '').trim())
    .filter(Boolean)
}

/**
 * 给一条历史产物行找它对应的「各自更名」结果。
 *
 * <p>先按旧短名匹配；同一旧短名可能对应两份，再按大小与产出者显示名区分。
 * 大小与产出者都对不上、且候选不唯一时返回 undefined——宁可保留旧短名，
 * 也不把这一行错配到另一位写手的新文件上。
 *
 * @param fileName 产物行上的文件名（改名前的短名）
 * @param size     产物行上的字节数
 * @param producer 产出者显示名；成员卡通常没有，结束汇总有
 * @param renames  已改名映射
 * @return 命中的映射；无法唯一确定时 undefined
 */
export function matchConflictRename(
  fileName: string | undefined,
  size: number,
  producer: string | undefined,
  renames: WorkspaceConflictRenameView[]
): WorkspaceConflictRenameView | undefined {
  const target = (fileName || '').trim()
  if (!target) {
    return undefined
  }
  const candidates = renames.filter((rename) => sameLogicalName(rename.fromPath, target))
  if (!candidates.length) {
    return undefined
  }
  /*
   * 大小必须精确对上：改名后磁盘上的字节数不会变，产物行的 size 是同一份内容的原始大小。
   * 不能因为产出者同名就套用上一轮的映射——旧短名重新落盘后，同一人写出的是新内容、
   * 新大小，误配会把这一轮的新行显示成上一轮的正式名。
   */
  const bySize = candidates.filter((rename) => rename.size === size)
  if (!bySize.length) {
    return undefined
  }
  const pool = bySize
  const producerName = (producer || '').trim()
  if (producerName) {
    const named = pool.find((rename) => (rename.displayName || '').trim() === producerName)
    if (named) {
      return named
    }
    // 产出者明确对不上、映射里又确实有名字：宁可保留旧短名，也不能把这一行
    // 错挂到另一位写手的新文件上（例如同一份旧短名下了两轮产物）
    if (pool.length > 1 || pool.some((rename) => (rename.displayName || '').trim())) {
      return undefined
    }
  }
  return pool.length === 1 ? pool[0] : undefined
}

/**
 * 产物行最终展示的文件名：命中改名结果时用新正式名，否则保持原文件名。
 *
 * @param fileName 产物行上的文件名
 * @param size     字节数
 * @param producer 产出者显示名；可空
 * @param renames  已改名映射
 * @return 展示用文件名
 */
export function resolvedFileNameOf(
  fileName: string,
  size: number,
  producer: string | undefined,
  renames: WorkspaceConflictRenameView[]
): string {
  return matchConflictRename(fileName, size, producer, renames)?.toPath || fileName
}

/**
 * 选项里怎么称呼这一份。所属域：runtime（前端）。
 *
 * <p>优先用成员显示名（「家庭类文案写手」）；后端解析不到时退回中性来源文案，
 * 但绝不把方案主键、线路号或 route_key 亮给用户——后者在接口层已被清洗掉。
 *
 * @param candidate 冲突候选
 * @return 可展示的称呼；都取不到时给「另一份同名文件」
 */
export function conflictDisplayNameOf(candidate: WorkspaceConflictCandidateView): string {
  const name = (candidate.displayName || '').trim()
  if (name) {
    return name
  }
  const label = (candidate.sourceLabel || '').trim()
  return label || '另一份同名文件'
}

/**
 * 「采用某某这份」的选项文案。
 *
 * @param candidate 冲突候选
 * @return 一行可读文案
 */
export function adoptOptionLabelOf(candidate: WorkspaceConflictCandidateView): string {
  const name = (candidate.displayName || '').trim()
  return name ? `采用${name}这份` : `采用${conflictDisplayNameOf(candidate)}`
}

/**
 * 第三条「两份都保留，分别改名」的选项文案，带出各自的新文件名。
 *
 * @param group 冲突组
 * @return 一行可读文案；后端没给新名时只写动作，不猜文件名
 */
export function keepBothOptionLabelOf(group: WorkspaceConflictGroupView): string {
  const candidates = conflictCandidatesOf(group)
  const names = candidates.map((candidate) => (candidate.keepBothName || '').trim()).filter(Boolean)
  const label = candidates.length > 2 ? '都保留，分别改名' : '两份都保留，分别改名'
  if (names.length !== candidates.length || names.length < 2) {
    return label
  }
  return `${label}为 ${names.join(' 和 ')}`
}

/**
 * 冲突组的稳定签名：逻辑路径 + 候选清单主键（排序后）。
 *
 * <p>同一路径在不同轮次重新形成冲突时，候选主键是新行的，签名因此不同；
 * 旧回执不会被新冲突覆盖，新冲突也能单独收成自己的回执。
 *
 * @param group 冲突组
 * @return 签名字符串；形状不全时仍返回可比较的稳定串
 */
export function conflictSignatureOf(group: WorkspaceConflictGroupView): string {
  const path = (group?.logicalPath || '').replace(/\\/g, '/').trim().toLowerCase()
  const ids = conflictCandidatesOf(group)
    .map((candidate) => candidate.id)
    .sort((left, right) => left - right)
  return `${path}#${ids.join(',')}`
}

/**
 * 冲突选项卡的题面：待选时请求用户拍板，选完后明确写成已处理。
 *
 * <p>回执不能再复用「请选择保留方式」——那句话会让已选结果看起来仍待处理。
 *
 * @param logicalPath 冲突组展示路径
 * @param chosen      true 表示这一条已经是回执
 * @return 一行题面
 */
export function conflictTitleOf(logicalPath: string, chosen: boolean): string {
  const path = (logicalPath || '').trim() || '这个文件'
  return chosen
    ? `「${path}」的同名冲突已处理。`
    : `「${path}」有同名冲突，内容不同，请选择保留方式。`
}

/**
 * 一轮里产出的文件名：只认产物块上的文件名，不读正文或路径字段。
 *
 * @param turn 助手轮；可空
 * @return 文件名列表；没有产物时为空数组
 */
export function fileNamesOfTurn(turn: ChatTurn | undefined): string[] {
  if (!turn || !Array.isArray(turn.blocks)) {
    return []
  }
  const names: string[] = []
  for (const block of turn.blocks) {
    const name = (block?.file?.fileName || '').trim()
    if (name) {
      names.push(name)
    }
  }
  return names
}

/**
 * 把时间线收成锚定用的轮次视图：每轮带 key、该轮产物文件名，以及从会话正本重建的回执 / 改名。
 *
 * <p>回执与成员选项卡同源：都从落库事件重建，不读页面内存。这样刷新、重新打开会话、
 * 回放时，回执仍留在作出选择的那一轮；分别改名后的正式名也不依赖会被后续短名
 * 重新落盘清空的「当前改名」接口。
 *
 * @param turns 当前时间线
 * @return 与输入同序的轮次视图
 */
export function conflictTurnsOf(turns: ChatTurn[]): WorkspaceConflictTurnView[] {
  return (Array.isArray(turns) ? turns : []).map((turn) => {
    const receipts: WorkspaceConflictTurnReceipt[] = []
    const renames: WorkspaceConflictRenameView[] = []
    for (const block of Array.isArray(turn.blocks) ? turn.blocks : []) {
      if (block?.kind !== 'workspace_conflict' || !block.workspaceConflict) {
        continue
      }
      const view = block.workspaceConflict
      const receipt = (view.receipt || '').trim()
      const path = (view.logicalPath || '').trim()
      if (receipt && path) {
        receipts.push({ signature: (view.signature || '').trim(), path, text: receipt })
      }
      for (const rename of Array.isArray(view.renames) ? view.renames : []) {
        if (!rename || !rename.fromPath || !rename.toPath) {
          continue
        }
        renames.push({
          fromPath: rename.fromPath,
          toPath: rename.toPath,
          entryId: rename.entryId,
          size: rename.size,
          displayName: rename.displayName ?? null,
          downloadUrl: rename.downloadUrl || ''
        })
      }
    }
    return {
      key: turn.key,
      role: turn.role,
      fileNames: fileNamesOfTurn(turn),
      receipts: receipts.length ? receipts : undefined,
      renames: renames.length ? renames : undefined
    }
  })
}

/**
 * 找一条路径应挂在哪一轮：优先最近一次写出该路径文件的助手轮，找不到再退回最后一轮助手消息。
 *
 * <p>为什么按产物文件找：冲突是文件落盘带来的，挂回写出它的那一轮，
 * 追问产生新轮次后它不会跟着搬到新轮末尾。找不到时退回最后一轮，保证历史/脏数据也能展示。
 *
 * @param turns       时间线轮次视图
 * @param logicalPath 冲突组逻辑路径
 * @param fallbackKey 兜底轮次 key（通常是最后一条助手消息）
 * @return 轮次 key；没有可挂的轮次时为空串
 */
function anchorTurnKeyOf(
  turns: WorkspaceConflictTurnView[],
  logicalPath: string,
  fallbackKey: string
): string {
  for (let index = turns.length - 1; index >= 0; index -= 1) {
    const turn = turns[index]
    if (turn.role && turn.role !== 'assistant') {
      continue
    }
    const names = Array.isArray(turn.fileNames) ? turn.fileNames : []
    if (names.some((name) => sameLogicalName(logicalPath, name))) {
      return turn.key
    }
  }
  return fallbackKey
}

/**
 * 按轮次构建冲突选项卡投影：待选冲突组 + 已选回执，各自挂在自己那一轮。
 *
 * <p>口径：
 * <ul>
 *   <li>待选组优先挂到最近写出该路径文件的那一轮；同一路径的旧回执不会把它吞掉；</li>
 *   <li>会话正本里的回执只挂在自己所在的那一轮，刷新 / 回放与直播同一套投影；</li>
 *   <li>页面内刚选完的临时回执只兜住「时间线还没刷新」的一拍，不覆盖正本；</li>
 *   <li>同一签名已有回执时，若接口又返回同签名的组（极端竞态），以组为准，避免把待选态画成已选。</li>
 * </ul>
 *
 * @param turns    时间线轮次视图（含从正本重建的回执与改名）
 * @param groups   当前未解除的冲突组
 * @param receipts 页面内刚选完的临时回执
 * @return 轮次 key → 该轮要画的条目；没有冲突时为空 Map
 */
export function buildConflictChoicesByTurn(
  turns: WorkspaceConflictTurnView[],
  groups: WorkspaceConflictGroupView[],
  receipts: WorkspaceConflictReceipts
): Map<string, WorkspaceConflictChoiceEntry[]> {
  const result = new Map<string, WorkspaceConflictChoiceEntry[]>()
  const list = Array.isArray(turns) ? turns : []
  let lastAssistantKey = ''
  for (let index = list.length - 1; index >= 0; index -= 1) {
    const turn = list[index]
    if (!turn.role || turn.role === 'assistant') {
      lastAssistantKey = turn.key
      break
    }
  }
  if (!lastAssistantKey && list.length) {
    lastAssistantKey = list[list.length - 1].key
  }
  const push = (turnKey: string, entry: WorkspaceConflictChoiceEntry) => {
    if (!turnKey) {
      return
    }
    const current = result.get(turnKey)
    if (current) {
      current.push(entry)
    } else {
      result.set(turnKey, [entry])
    }
  }
  const signatures = new Set<string>()
  for (const group of Array.isArray(groups) ? groups : []) {
    if (!group) {
      continue
    }
    const signature = conflictSignatureOf(group)
    signatures.add(signature)
    const turnKey = anchorTurnKeyOf(list, group.logicalPath, lastAssistantKey)
    push(turnKey, { key: signature, signature, path: group.logicalPath, group })
  }
  /** 已画出的回执签名：同一份正本事件只画一次，也不与仍在等待的冲突组重复 */
  const emitted = new Set<string>()
  /*
   * 先画会话正本里的回执：它是刷新 / 回放时唯一可靠来源，锚点就是事件所在的那一轮。
   * 与成员选项卡同源——选项和选择结果都写在正本里，不再依赖页面内存里的 receipts。
   */
  for (const turn of list) {
    for (const receipt of Array.isArray(turn.receipts) ? turn.receipts : []) {
      if (!receipt || !receipt.text) {
        continue
      }
      // 接口又返回了同签名的待选组：以组为准，不能把仍在等待处理的冲突画成已选回执
      if (receipt.signature && (signatures.has(receipt.signature) || emitted.has(receipt.signature))) {
        continue
      }
      if (receipt.signature) {
        emitted.add(receipt.signature)
      }
      push(turn.key, {
        key: receipt.signature || `${turn.key}:${receipt.path}`,
        signature: receipt.signature,
        path: receipt.path,
        receipt: receipt.text
      })
    }
  }
  /*
   * 再补页面内刚选完的临时回执：接口已经返回同一份结构，这里只兜住「还没刷新时间线」的一拍。
   * 刷新 / 回放时 receipts 为空，上面的正本回执照常把选项卡收回来。
   */
  for (const [signature, receipt] of Object.entries(receipts || {})) {
    // 接口又返回了同签名的待选组：以组为准，不能把仍在等待处理的冲突画成已选回执
    if (!receipt || signatures.has(signature) || emitted.has(signature)) {
      continue
    }
    emitted.add(signature)
    push(receipt.turnKey || lastAssistantKey, {
      key: signature,
      signature,
      path: receipt.path,
      receipt: receipt.text
    })
  }
  return result
}

/**
 * 某一轮该用哪份改名映射：优先用该轮从会话正本重建的映射，再退回作出改名时的页面快照，
 * 最后才用接口当前值。
 *
 * <p>旧短名在后续轮次重新落盘后，后端不再返回那批旧映射；正本里的回执事件保证
 * 作出选择的那一轮仍显示改名后的正式名，而新轮次的产物行走接口当前值（通常为空），
 * 显示当时短名。快照只用于「刚选完、时间线还没刷新」的一拍。
 *
 * @param roundRenames 按轮快照（页面内刚选完的临时值）
 * @param turnKey      轮次 key
 * @param fallback     接口当前映射（可空）
 * @param canonical    该轮从会话正本重建的映射（可空）
 * @return 该轮使用的映射；没有时为空数组
 */
export function renamesForTurnOf(
  roundRenames: Record<string, WorkspaceConflictRenameView[]> | undefined,
  turnKey: string,
  fallback: WorkspaceConflictRenameView[] | undefined,
  canonical?: WorkspaceConflictRenameView[]
): WorkspaceConflictRenameView[] {
  if (Array.isArray(canonical) && canonical.length) {
    return canonical
  }
  const own = roundRenames && turnKey ? roundRenames[turnKey] : undefined
  if (Array.isArray(own) && own.length) {
    return own
  }
  return Array.isArray(fallback) ? fallback : []
}
