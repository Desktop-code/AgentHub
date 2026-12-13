/**
 * 流式收尾的轮次合并。所属域：runtime（前端展示）。
 *
 * <p>为什么单独一个纯模块：它只做「按角色序列配对 + 沿用稳定标识」的纯计算，
 * 不碰 DOM、不依赖 Vue 与 `@/` 别名，可以在 node 里直接跑用例；
 * 而它决定的正是「一轮跑完、还没刷新时」中栏和随后整页刷新是否一致。
 *
 * <p><b>块序与归属一律以刷新回放为准</b>：落库事件才是真源，直播只是预览。
 * 一轮刚跑完、页面还没刷新时，中栏的块、先后、挂在谁下面必须与刷新后的回放相同，
 * 因此合并只沿用行级 key / startTime 这类纯前端标识，**不把直播当时的块序钉死**，
 * 也不为了保住本地位置把回放的先后改回去。回放多出来的块按回放位置出现，
 * 回放没有的直播块不额外保留——刷新画不出来的块，收尾画面也不该多出来。
 *
 * <p>块级 id 只在「确认是同一个块」时沿用，且只借 id：正文、身份、顺序全部取自回放。
 * 选项卡 / 助手块没有稳定身份时绝不按出现顺序认领另一张卡的身份，避免回执挂错人。
 */
import type { AssistantBlock, ChatTurn } from '@/types/runtime'
import { nextBlockId } from './trialTimeline.ts'

/**
 * 收尾合并：把「落库事件回放」的结果与本轮流式时间线对齐，**沿用本地行 key**，
 * 块序 / 正文 / 归属全部由回放决定。
 *
 * <p>为什么不能直接替换：流式轮次的 key 是前端临时键（{@code wb-u-*} / {@code wb-a-*}），
 * 回放轮次的 key 是事件派生的 {@code u-<id>} / {@code e-<id>}。整表替换会让每一行的 `v-for` key
 * 变化，Vue 只能卸载整行再重建 —— 页面上就是终答落地后「整块闪一下」，
 * 图片重载、选区丢失、折叠状态一起被清空。
 *
 * <p>合并口径：
 * <ul>
 *   <li>只有「用户 / 助手轮的角色序列完全一致」才按位置配对；结构对不上时不做配对，
 *       直接以刷新回放会画出来的结果为准——不补本地独有的块，也不补文件行；</li>
 *   <li>配对成功后沿用本地的 `key` / `startTime` / 入口身份等纯前端字段，
 *       只补齐回放没写、而流式路径知道的语义字段；</li>
 *   <li><b>块序、正文、身份以回放为准</b>：直播里已经画在前面的块不再固定位置，
 *       回放怎么排就怎么排；</li>
 *   <li>块级 id 只在同一种块、同一身份 / 同一内容时沿用，用来少一次 DOM 重建；
 *       对不上就用回放自己的 id，绝不为「保住本地位置」把块搬到别处。</li>
 * </ul>
 *
 * @param local 当前时间线（流式过程中累积的本地态）
 * @param fresh 落库事件回放结果
 * @return 合并后的时间线；结构不一致时以 {@code fresh} 为准
 */
export function mergeTurnsAfterRun(local: ChatTurn[], fresh: ChatTurn[]): ChatTurn[] {
  // 结构对不上：不做配对，直接以刷新回放为准。
  // 这里**不能**用「把本地独有的产物补回去」兜底：那会让收尾与刷新看到两套结果。
  if (turnShape(local) !== turnShape(fresh)) {
    return fresh
  }
  const localUsers = local.filter((turn) => turn.role === 'user')
  const localAssistants = local.filter((turn) => turn.role === 'assistant')
  let userIndex = 0
  let assistantIndex = 0
  return fresh.map((turn) => {
    const previous = turn.role === 'user' ? localUsers[userIndex++] : localAssistants[assistantIndex++]
    return previous ? adoptTurnIdentity(turn, previous) : turn
  })
}

/**
 * 收尾对齐：把落库回放的结果套到当前时间线上。
 *
 * <p>为什么单独一个判定：时间线有两条来源——本轮刚跑完的内存态与点历史会话的纯回放。
 * 前者必须走 {@link mergeTurnsAfterRun}（沿用行 key 少一次整行重建），后者整表换成回放
 * （那是另一份会话，不能沿用本地任何标识）。
 *
 * <p><b>回放里的用户提问比本地少，不再是跳过整份合并的理由</b>：本地多出来的那一句
 * 是「落库前失败、库里没有 USER 事件」的提问，刷新回放画不出来，收尾画面也不该留着它
 * 把整份直播投影钉在原地。这种局面下角色序列对不上，{@link mergeTurnsAfterRun} 会按
 * 「结构不一致」整表取回放，块、先后、正文、归属都与刷新逐块一致。
 *
 * @param local     当前时间线（流式过程中累积的本地态）
 * @param fresh     落库事件回放结果
 * @param mergeKeys 本轮收尾对齐传 true；点历史会话传 false
 * @return 对齐后的时间线；点历史会话时为 {@code fresh}
 */
export function alignTurnsAfterRun(local: ChatTurn[], fresh: ChatTurn[], mergeKeys: boolean): ChatTurn[] {
  // 点历史会话：那是另一份时间线，按回放整表替换，不沿用本地任何标识
  if (!mergeKeys) {
    return fresh
  }
  // 收尾对齐一律走合并：回放少几句用户提问也交给它按结构规则决定逐个沿用还是整表取回放
  return mergeTurnsAfterRun(local, fresh)
}

/**
 * 轮次角色序列（如 `u,a,u,a`）：合并前用它判「两套时间线是不是同一轮结构」。
 *
 * @param turns 时间线
 * @return 角色序列串
 */
function turnShape(turns: ChatTurn[]): string {
  return turns.map((turn) => (turn.role === 'user' ? 'u' : 'a')).join(',')
}

/**
 * 把上一帧的稳定标识与本地语义补到回放出的轮次上（块序、内容仍用回放的）。
 *
 * @param fresh    落库回放出的轮次
 * @param previous 本地流式轮次
 * @return 沿用本地行 key / 前端语义的新轮次对象
 */
function adoptTurnIdentity(fresh: ChatTurn, previous: ChatTurn): ChatTurn {
  const merged: ChatTurn = {
    ...fresh,
    // key 是行级复用的唯一依据：沿用本地值，终答落地时才不会卸载整行
    key: previous.key,
    startTime: previous.startTime || fresh.startTime,
    // 这些字段只有流式路径知道（历史回放拿不到），缺失时沿用本地
    entryParticipantId: fresh.entryParticipantId || previous.entryParticipantId,
    // 入口名与 id 同一帧：回放没写时沿用流式那一份，协调人标题不会在收尾时掉回空白
    entryParticipantName: fresh.entryParticipantName || previous.entryParticipantName,
    continuation: fresh.continuation ?? previous.continuation,
    planPending: fresh.planPending ?? previous.planPending,
    planId: fresh.planId || previous.planId
  }
  // 块序、正文与归属以回放为准；本地只借出能对上同一块的渲染 id。
  // 本地自增序号一并抬高：借回来的旧 id 不能和随后补的新号撞车。
  merged.blockSeq = Math.max(fresh.blockSeq ?? 0, previous.blockSeq ?? 0)
  merged.blocks = adoptBlockIds(fresh.blocks, previous.blocks, merged)
  return merged
}

/**
 * 按回放顺序重建块列表，只把能对上同一块的本地渲染 id 借回来。
 *
 * <p>为什么不按「本地顺序」排：直播当时的块序只是预览。落库分段可能与流式顺序不同
 * （例如工作流卡在直播里先出现、落库写在方案分段之后），把本地顺序钉死会让「跑完不刷新」
 * 与「刷新后」看到两套先后。这里整份采用回放顺序，锚点关系也由回放自己决定。
 *
 * <p>为什么不把本地身份补到回放块上：回放块没有身份（例如历史正文 / 选项卡）时，
 * 按出现顺序配到本地的另一张卡上会把回执挂错人；刷新后回放仍是匿名，两边就不一致了。
 * 身份只认回放；本地只借 {@code id}，且必须是同一种块、同一身份 / 同一内容。
 *
 * @param freshBlocks 回放块（顺序、正文、身份真源）
 * @param localBlocks 本地流式块（只借渲染 id）
 * @param turn        合并后的轮次（用来给缺 id 的块取新号）
 * @return 回放顺序的块列表
 */
function adoptBlockIds(
  freshBlocks: AssistantBlock[],
  localBlocks: AssistantBlock[],
  turn: ChatTurn
): AssistantBlock[] {
  // 本地 id 按「块身份」排队：同身份可能有多块（例如连续同文正文），按到达顺序各借各的
  const localIdsByIdentity = new Map<string, string[]>()
  for (const block of localBlocks) {
    if (!block.id) {
      continue
    }
    const identity = blockIdentity(block)
    const list = localIdsByIdentity.get(identity)
    if (list) {
      list.push(block.id)
    } else {
      localIdsByIdentity.set(identity, [block.id])
    }
  }
  const out: AssistantBlock[] = []
  const usedIds = new Set<string>()
  for (const block of freshBlocks) {
    const copy: AssistantBlock = { ...block }
    const candidates = localIdsByIdentity.get(blockIdentity(block))
    const borrowed = candidates && candidates.length ? candidates.shift() : ''
    if (borrowed && !usedIds.has(borrowed)) {
      copy.id = borrowed
    }
    // 回放自带 id 也要计入占用：同一份输出里不能出现两个相同 v-for key
    if (copy.id) {
      usedIds.add(copy.id)
    }
    out.push(copy)
  }
  /*
   * 自增序号抬到已有 id 的最大值之后，再给缺 id / id 撞车的块补新号，
   * 保证同一份输出里没有重复的 v-for key，后续追加块也不会和旧号相撞。
   */
  turn.blockSeq = Math.max(
    turn.blockSeq ?? 0,
    maxSequenceOfIds(out, turn.key),
    out.length
  )
  const seen = new Set<string>()
  for (const block of out) {
    let id = (block.id || '').trim()
    // 撞车（回放自带 id 与借回的旧 id 相同）才换号；正常情况下一个 id 只出现一次
    while (!id || seen.has(id)) {
      id = nextBlockId(turn)
    }
    block.id = id
    seen.add(id)
  }
  return out
}

/**
 * 已有块 id 里的最大自增序号。
 *
 * <p>只认 {@code <本轮 key>#b<n>} 这一种形状；借回来的本地 id 在合并后也属于本轮 key，
 * 因此能被准确抬起，缺号补号时不会重复。
 *
 * @param blocks 块列表
 * @param turnKey 本轮 key
 * @return 最大序号；没有匹配时 0
 */
function maxSequenceOfIds(blocks: AssistantBlock[], turnKey: string): number {
  const prefix = `${turnKey}#b`
  let max = 0
  for (const block of blocks) {
    const id = (block.id || '').trim()
    if (!id.startsWith(prefix)) {
      continue
    }
    const seq = Number.parseInt(id.slice(prefix.length), 10)
    if (Number.isFinite(seq) && seq > max) {
      max = seq
    }
  }
  return max
}

/**
 * 块的稳定身份：只在同一种块、同一归属 / 同一结构时相等。
 *
 * <p>用途很窄：判断「回放这块」与「本地那块」是不是同一个块，从而决定能否沿用渲染 id。
 * 不参与正文拼接或归属判断。选项卡优先用落库事件主键；没有主键时退回
 * 「归属 + 问句 + 回执」，仍不按出现顺序认领。
 *
 * @param block 助手块
 * @return 身份串
 */
function blockIdentity(block: AssistantBlock): string {
  const owner = `${(block.participantId || '').trim()}\u0001${(block.participantName || '').trim()}`
  switch (block.kind) {
    case 'workflow':
      return `workflow\u0001${nameOf(block.workflow?.code || block.workflow?.name)}\u0001${owner}`
    case 'file':
      return `file\u0001${nameOf(block.file?.fileName)}\u0001${owner}`
    case 'plan':
      return `plan\u0001${nameOf(block.plan?.planId)}`
    case 'step': {
      const step = block.step
      return `step\u0001${nameOf(step?.planId)}\u0001${nameOf(step?.memberKey)}`
        + `\u0001${step?.seq ?? ''}\u0001${step?.round ?? ''}`
    }
    case 'choice':
      return `choice\u0001${block.choice?.eventId ?? ''}\u0001${(block.choice?.question || '').trim()}`
        + `\u0001${(block.choice?.reply || '').trim()}\u0001${owner}`
    case 'route':
      return `route\u0001${owner}\u0001${(block.text || '').trim()}`
    case 'workspace_conflict':
      return `conflict\u0001${nameOf(block.workspaceConflict?.logicalPath)}`
        + `\u0001${nameOf(block.workspaceConflict?.signature)}`
        + `\u0001${nameOf(block.workspaceConflict?.action)}`
    default:
      // 正文 / 思考 / 工具：只有同一种块、同一归属、同一段文字才算同一块。
      // 回放正文可能比流式更完整，此时不借用旧 id，按回放自己的 id 重新挂载即可。
      return `${block.kind}\u0001${owner}\u0001${(block.text || '').trim()}`
  }
}

/** 空白归一：只用于标识比较，不做展示 */
function nameOf(value?: string): string {
  return (value || '').trim()
}
