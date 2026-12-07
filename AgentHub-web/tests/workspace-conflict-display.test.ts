/**
 * 同名冲突展示口径单测。所属域：runtime（前端，产物行）。
 *
 * <p>钉住三件在本次修复里踩过的事：
 * 1) 冲突组形状脏（整包 Result 没拆）时，产物行不能抛错——抛错会让收口后的产物行整片消失；
 * 2) 短名匹配要认末段，大小写不敏感；
 * 3) 一份候选不算冲突，两份以上才出「同名冲突」标记；
 * 4) 候选下载必须走自己的 entryId 地址，不能两个按钮都按短名打到正式路径；
 * 5) 「两份都保留，分别改名」后，历史产物行的展示名要刷新成新正式名，下载仍按各自 entryId；
 *    采用一份时没有改名映射，展示名保持当时的短名；
 * 6) 回执留在作出选择的那一轮、旧短名再次冲突时不套上一轮改名映射、新冲突在新轮再出一张卡。
 *
 * 运行：node --experimental-strip-types --test tests/workspace-conflict-display.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'

import {
  adoptOptionLabelOf,
  buildConflictChoicesByTurn,
  conflictCandidatesOf,
  conflictDisplayNameOf,
  conflictGroupsOf,
  conflictRenamesOf,
  conflictSignatureOf,
  conflictTitleOf,
  conflictTurnsOf,
  fileNamesOfTurn,
  keepBothOptionLabelOf,
  matchConflictGroup,
  matchConflictRename,
  renamedPathsOf,
  renamesForTurnOf,
  resolvedFileNameOf,
  workspaceConflictReceiptOf,
  type WorkspaceConflictReceipts,
  type WorkspaceConflictTurnView
} from '../src/components/runtime/workspaceConflictContext.ts'
import { turnsFromEvents } from '../src/components/runtime/trialMessages.ts'
import type { TrialEvent } from '../src/types/runtime.ts'
import type {
  WorkspaceConflictGroupView,
  WorkspaceConflictRenameView
} from '../src/api/runtime.ts'

/**
 * 造一个冲突组。
 * @param logicalPath 逻辑路径
 * @param count       候选份数
 */
function groupOf(logicalPath: string, count: number): WorkspaceConflictGroupView {
  return {
    logicalPath,
    candidates: Array.from({ length: count }, (_, index) => ({
      id: index + 1,
      fileName: logicalPath,
      size: 8300 + index,
      sourceLabel: `第 ${index + 2} 份`,
      hashBrief: `hash000${index}`,
      displayName: index === 0 ? '家庭类文案写手' : '招商类文案写手',
      keepBothName: index === 0 ? '周末市集方案-家庭类文案写手.md' : '周末市集方案-招商类文案写手.md',
      downloadUrl: `/api/runtime/workspace/download?sessionId=853&entryId=${index + 1}`
    }))
  }
}

test('冲突组兜底：整包 Result 没拆时按空表处理，不抛错', () => {
  // 这就是线上事故的形状：把 { code, msg, data } 当成了数组
  const envelope = { code: 0, msg: 'ok', data: [groupOf('周末市集方案.md', 2)] }

  assert.deepEqual(conflictGroupsOf(envelope), [], '形状不对只能是「没有冲突」，绝不能在渲染期抛错')
  assert.deepEqual(conflictGroupsOf(null), [])
  assert.deepEqual(conflictGroupsOf([{ logicalPath: 'x.md' }]), [], '缺 candidates 的组一并过滤')
})

test('短名匹配：精确命中不带目录的文件名', () => {
  const groups = [groupOf('周末市集方案.md', 2)]
  assert.equal(matchConflictGroup('周末市集方案.md', groups)?.logicalPath, '周末市集方案.md')
  assert.equal(matchConflictGroup('周末市集方案.md', groups)?.candidates.length, 2)
})

test('短名匹配：产物只有末段短名时按后缀兜底，大小写不敏感', () => {
  const groups = [groupOf('outputs/Report.md', 2)]
  assert.equal(matchConflictGroup('outputs/report.md', groups)?.logicalPath, 'outputs/Report.md')
  assert.equal(matchConflictGroup('REPORT.md', groups)?.logicalPath, 'outputs/Report.md')
  // 带目录但路径不同，不能误匹配成本组
  assert.equal(matchConflictGroup('other/Report.md', groups), undefined)
})

test('候选门槛：一份候选不算冲突，两份以上才展示', () => {
  assert.deepEqual(conflictCandidatesOf(groupOf('a.md', 1)), [], '指定正本后只剩一份，标记要收掉')
  assert.equal(conflictCandidatesOf(groupOf('a.md', 2)).length, 2)
  assert.deepEqual(conflictCandidatesOf(undefined), [])
})

test('候选下载地址带 entryId：指定前也能下到各自那一份', () => {
  const candidates = conflictCandidatesOf(groupOf('周末市集方案.md', 2))

  candidates.forEach((candidate) => {
    assert.match(candidate.downloadUrl, /entryId=\d+/, '必须按清单主键精确取候选副本')
    assert.doesNotMatch(candidate.downloadUrl, /fileName=/, '不能按短名打到正式路径上那一份')
  })
  assert.notEqual(candidates[0].downloadUrl, candidates[1].downloadUrl, '两个候选不能是同一个地址')
})

test('候选区分口径：来源 + 版本在 sourceLabel 里，另带哈希前 8 位', () => {
  const candidates = conflictCandidatesOf(groupOf('周末市集方案.md', 2))

  candidates.forEach((candidate) => {
    assert.ok(candidate.sourceLabel.length > 0)
    assert.ok(candidate.hashBrief.length > 0)
    assert.doesNotMatch(candidate.sourceLabel, /\.ah-conflict|\.run|^[A-Za-z]:\\/, '不得露出旁路目录与主机路径')
  })
})

test('选项用成员显示名，不展示方案 id、线路号或 route_key', () => {
  const group = groupOf('周末市集方案.md', 2)
  const candidates = conflictCandidatesOf(group)

  assert.equal(conflictDisplayNameOf(candidates[0]), '家庭类文案写手')
  assert.equal(adoptOptionLabelOf(candidates[0]), '采用家庭类文案写手这份')
  assert.equal(adoptOptionLabelOf(candidates[1]), '采用招商类文案写手这份')
  const keepBoth = keepBothOptionLabelOf(group)
  assert.match(keepBoth, /两份都保留，分别改名/)
  assert.match(keepBoth, /周末市集方案-家庭类文案写手\.md/)
  assert.match(keepBoth, /周末市集方案-招商类文案写手\.md/)

  // 显示名缺失时退回中性来源，不把内部编码亮出来
  const fallback = groupOf('周末市集方案.md', 2)
  fallback.candidates[0].displayName = null
  assert.equal(conflictDisplayNameOf(fallback.candidates[0]), '第 2 份')
  assert.equal(adoptOptionLabelOf(fallback.candidates[0]), '采用第 2 份')
})

/**
 * 造一份「各自更名」后的映射。
 * @param fromPath    改名前的短名
 * @param toPath      改名后的正式名
 * @param entryId     清单主键
 * @param size        字节数
 * @param displayName 成员显示名
 */
function renameOf(
  fromPath: string,
  toPath: string,
  entryId: number,
  size: number,
  displayName: string
): WorkspaceConflictRenameView {
  return {
    fromPath,
    toPath,
    entryId,
    size,
    displayName,
    downloadUrl: `/api/runtime/workspace/download?sessionId=856&entryId=${entryId}`
  }
}

/** 线上形状：两条历史产物行都还写着旧短名，改名映射按大小与产出者区分。 */
function renamesOf(): WorkspaceConflictRenameView[] {
  return [
    renameOf('周末市集方案.md', '周末市集方案-家庭类文案写手.md', 11, 11264, '家庭类文案写手'),
    renameOf('周末市集方案.md', '周末市集方案-招商类文案写手.md', 12, 7168, '招商类文案写手')
  ]
}

test('改名映射兜底：形状脏时按空表处理，不抛错', () => {
  assert.deepEqual(conflictRenamesOf(null), [])
  assert.deepEqual(conflictRenamesOf({ code: 0, data: [] }), [])
  assert.deepEqual(conflictRenamesOf([{ fromPath: 'a.md' }]), [], '缺 toPath 的条目一并过滤')
  assert.equal(conflictRenamesOf(renamesOf()).length, 2)
})

test('改名映射：按旧短名 + 大小 + 产出者对到各人那一份，不混到另一位写手', () => {
  const renames = renamesOf()

  const family = matchConflictRename('周末市集方案.md', 11264, undefined, renames)
  assert.equal(family?.toPath, '周末市集方案-家庭类文案写手.md')
  assert.equal(family?.entryId, 11, '下载仍用这一行自己的清单主键')

  const merchant = matchConflictRename('周末市集方案.md', 7168, '招商类文案写手', renames)
  assert.equal(merchant?.toPath, '周末市集方案-招商类文案写手.md')
  assert.equal(merchant?.entryId, 12)
  assert.notEqual(family?.downloadUrl, merchant?.downloadUrl, '两行不能都下到同一份')

  // 大小与产出者都对不上、候选又不唯一时宁可保留旧短名，不猜
  assert.equal(matchConflictRename('周末市集方案.md', 1, undefined, renames), undefined)
  assert.equal(matchConflictRename('其它方案.md', 11264, '家庭类文案写手', renames), undefined)
  // 产出者明确对不上时，即便大小唯一也不能错挂到另一位写手的新文件上
  assert.equal(matchConflictRename('周末市集方案.md', 11264, '招商类文案写手', renames), undefined)
})

test('产物行展示名：各自更名后刷新成新正式名，采用一份时仍是当时的短名', () => {
  const renames = renamesOf()

  assert.equal(resolvedFileNameOf('周末市集方案.md', 11264, undefined, renames),
    '周末市集方案-家庭类文案写手.md')
  assert.equal(resolvedFileNameOf('周末市集方案.md', 7168, '招商类文案写手', renames),
    '周末市集方案-招商类文案写手.md')
  // 采用一份时后端不返回改名映射，展示名保持当时的短名
  assert.equal(resolvedFileNameOf('周末市集方案.md', 11264, undefined, []), '周末市集方案.md')
})

test('回执用真正落盘的新名：撞名追加版本号时也与磁盘一致', () => {
  const renamed = [
    renameOf('周末市集方案.md', '周末市集方案-家庭类文案写手-2.md', 11, 11264, '家庭类文案写手'),
    renameOf('周末市集方案.md', '周末市集方案-招商类文案写手.md', 12, 7168, '招商类文案写手')
  ]

  const names = renamedPathsOf('周末市集方案.md', renamed)
  assert.deepEqual(names, ['周末市集方案-家庭类文案写手-2.md', '周末市集方案-招商类文案写手.md'])
  assert.deepEqual(renamedPathsOf('outputs/周末市集方案.md', renamed), [], '别的路径不能误拿这一组新名')
})

test('改名映射必须大小精确匹配：同一位写手写出新内容时不能套上一轮正式名', () => {
  const renames = renamesOf()

  // 旧短名重新落盘后，同一产出者写出的是新内容、新大小
  assert.equal(matchConflictRename('周末市集方案.md', 6860, '家庭类文案写手', renames), undefined)
  assert.equal(resolvedFileNameOf('周末市集方案.md', 8090, '招商类文案写手', renames),
    '周末市集方案.md')
  // 大小对得上时仍按当时那一份刷新
  assert.equal(resolvedFileNameOf('周末市集方案.md', 11264, '家庭类文案写手', renames),
    '周末市集方案-家庭类文案写手.md')
})

test('回执题面：待选请求拍板，选完后明确写成已处理', () => {
  assert.equal(conflictTitleOf('周末市集方案.md', false),
    '「周末市集方案.md」有同名冲突，内容不同，请选择保留方式。')
  assert.equal(conflictTitleOf('周末市集方案.md', true), '「周末市集方案.md」的同名冲突已处理。')
  assert.doesNotMatch(conflictTitleOf('周末市集方案.md', true), /请选择保留方式/,
    '回执不能再像待选一样请求用户选择')
})

test('按轮投影：回执留在作出选择的那一轮，新冲突在新轮单独出卡', () => {
  const oldGroup = groupOf('周末市集方案.md', 2)
  const receipts: WorkspaceConflictReceipts = {
    [conflictSignatureOf(oldGroup)]: {
      path: '周末市集方案.md',
      text: '两份都保留，已分别改名为 周末市集方案-家庭类文案写手.md 和 周末市集方案-招商类文案写手.md',
      turnKey: 'a1'
    }
  }
  // 新一轮重新写入旧短名：候选主键是新的，签名为另一条
  const newGroup = groupOf('周末市集方案.md', 2)
  newGroup.candidates = newGroup.candidates.map((candidate, index) => ({
    ...candidate,
    id: 21 + index,
    size: 6860 + index * 1230
  }))
  const turns: WorkspaceConflictTurnView[] = [
    { key: 'u1', role: 'user' },
    { key: 'a1', role: 'assistant', fileNames: ['周末市集方案.md'] },
    { key: 'u2', role: 'user' },
    { key: 'a2', role: 'assistant', fileNames: ['周末市集方案.md'] }
  ]

  const byTurn = buildConflictChoicesByTurn(turns, [newGroup], receipts)
  const oldTurn = byTurn.get('a1') || []
  const newTurn = byTurn.get('a2') || []

  assert.equal(oldTurn.length, 1, '上一轮只留自己的回执')
  assert.equal(oldTurn[0].receipt, receipts[conflictSignatureOf(oldGroup)].text)
  assert.equal(oldTurn[0].group, undefined, '回执不再挂候选')
  assert.equal(newTurn.length, 1, '新一轮重新出一张冲突选项卡')
  assert.equal(newTurn[0].group, newGroup, '新卡挂本轮的新冲突组')
  assert.equal(newTurn[0].receipt, undefined)
  assert.equal(byTurn.get('u2'), undefined, '用户轮不出冲突卡')
})

test('按轮投影：未选冲突挂回写出该文件的那一轮，追问后不跟到末尾', () => {
  const group = groupOf('周末市集方案.md', 2)
  const turns: WorkspaceConflictTurnView[] = [
    { key: 'a1', role: 'assistant', fileNames: ['周末市集方案.md'] },
    { key: 'u2', role: 'user' },
    { key: 'a2', role: 'assistant', fileNames: ['其它方案.md'] }
  ]

  const byTurn = buildConflictChoicesByTurn(turns, [group], {})
  assert.equal(byTurn.get('a1')?.length, 1, '冲突留在写出短名的那一轮')
  assert.equal(byTurn.get('a2'), undefined, '不因为它是最后一轮就搬到末尾')
})

test('按轮改名映射：作出更名的那一轮用快照，新轮不继承', () => {
  const snapshot = renamesOf()
  const roundRenames = { a1: snapshot }

  assert.deepEqual(renamesForTurnOf(roundRenames, 'a1', []), snapshot,
    '更名当轮仍显示正式名，即使接口当前映射已清空')
  assert.deepEqual(renamesForTurnOf(roundRenames, 'a2', []), [],
    '新一轮不拿上一轮的改名映射')
  assert.deepEqual(renamesForTurnOf(undefined, 'a1', snapshot), snapshot,
    '没有快照时退回接口当前值')
})

test('轮次产物文件名只取产物块，不把正文当文件名', () => {
  const names = fileNamesOfTurn({
    key: 'a1',
    role: 'assistant',
    status: 'done',
    blocks: [
      { id: '1', kind: 'assistant', text: '周末市集方案.md' },
      { id: '2', kind: 'file', text: '周末市集方案.md', file: {
        fileName: '周末市集方案.md', size: 6860, downloadUrl: '/x'
      } }
    ]
  } as never)
  assert.deepEqual(names, ['周末市集方案.md'])
})

/**
 * 造一条会话事件。只填本文件用得到的字段，其余用默认值。
 *
 * @param seq        序号
 * @param eventType  事件类型
 * @param contentText 正文
 * @param summary    摘要
 */
function eventOf(seq: number, eventType: string, contentText: string, summary = ''): TrialEvent {
  return { id: seq, sessionId: 858, seq, eventType, summary, contentText }
}

/**
 * 造一条 platform 冲突回执事件正文（与后端 workspace_conflict 事件同形）。
 *
 * @param renames 改名映射
 */
function conflictEventBody(renames: Array<Record<string, unknown>> = []) {
  return {
    logicalPath: '周末市集方案.md',
    signature: '周末市集方案.md#11,12',
    action: 'KEEP_BOTH',
    receipt: '两份都保留，已分别改名为 周末市集方案-家庭类文案写手.md 和 周末市集方案-招商类文案写手.md',
    renames
  }
}

test('回执从会话正本重建：刷新 / 回放仍在作出选择的那一轮，不靠页面内存', () => {
  const renames = [
    { fromPath: '周末市集方案.md', toPath: '周末市集方案-家庭类文案写手.md', entryId: 11, size: 11264, displayName: '家庭类文案写手' },
    { fromPath: '周末市集方案.md', toPath: '周末市集方案-招商类文案写手.md', entryId: 12, size: 7168, displayName: '招商类文案写手' }
  ]
  const events: TrialEvent[] = [
    eventOf(1, 'user', '写一份周末市集方案'),
    eventOf(2, 'file', '{"fileName":"周末市集方案.md","size":11264}'),
    eventOf(3, 'workspace_conflict', JSON.stringify(conflictEventBody(renames)), '两份都保留，已分别改名')
  ]
  const turns = turnsFromEvents(events)
  const views = conflictTurnsOf(turns)
  const assistant = views.find((turn) => turn.role === 'assistant')

  assert.ok(assistant, '回放必须仍有助手轮')
  assert.equal(assistant.receipts?.length, 1, '回执从正本事件重建')
  assert.equal(assistant.receipts?.[0].text, conflictEventBody().receipt)
  assert.equal(assistant.renames?.length, 2, '当轮改名映射也从正本重建')
  assert.deepEqual(assistant.fileNames, ['周末市集方案.md'], '回执块不能被当成产物或正文')

  // 刷新后页面内存全为空：只给正本投影，选项卡仍要收成回执
  const byTurn = buildConflictChoicesByTurn(views, [], {})
  const entries = byTurn.get(assistant.key) || []
  assert.equal(entries.length, 1)
  assert.equal(entries[0].receipt, conflictEventBody().receipt)
  assert.equal(entries[0].group, undefined, '已处理的口径不再挂候选')
  assert.equal(conflictTitleOf(entries[0].path, true), '「周末市集方案.md」的同名冲突已处理。')

  // 历史产物行按正本映射刷新成正式名，下载仍按各自 entryId
  const turnRenames = renamesForTurnOf(undefined, assistant.key, [], assistant.renames)
  assert.equal(turnRenames.length, 2)
  assert.equal(resolvedFileNameOf('周末市集方案.md', 11264, undefined, turnRenames),
    '周末市集方案-家庭类文案写手.md')
  assert.equal(turnRenames[0].downloadUrl, '/api/runtime/workspace/download?sessionId=858&entryId=11')
})

test('新冲突在新轮再出卡：旧回执留在旧轮，不被新组签名覆盖', () => {
  const renames = [
    { fromPath: '周末市集方案.md', toPath: '周末市集方案-家庭类文案写手.md', entryId: 11, size: 11264, displayName: '家庭类文案写手' },
    { fromPath: '周末市集方案.md', toPath: '周末市集方案-招商类文案写手.md', entryId: 12, size: 7168, displayName: '招商类文案写手' }
  ]
  const events: TrialEvent[] = [
    eventOf(1, 'user', '写一份周末市集方案'),
    eventOf(2, 'file', '{"fileName":"周末市集方案.md","size":11264}'),
    eventOf(3, 'workspace_conflict', JSON.stringify(conflictEventBody(renames)), '两份都保留，已分别改名'),
    eventOf(4, 'user', '都加点注意事项'),
    eventOf(5, 'file', '{"fileName":"周末市集方案.md","size":6860}')
  ]
  const views = conflictTurnsOf(turnsFromEvents(events))
  const assistants = views.filter((turn) => turn.role === 'assistant')
  assert.equal(assistants.length, 2)

  // 新一轮写回旧短名，形成新组：候选主键是新的，签名也是新的
  const newGroup = groupOf('周末市集方案.md', 2)
  newGroup.candidates = newGroup.candidates.map((candidate, index) => ({
    ...candidate,
    id: 21 + index,
    size: 6860 + index * 1230
  }))

  const byTurn = buildConflictChoicesByTurn(views, [newGroup], {})
  assert.equal(byTurn.get(assistants[0].key)?.length, 1, '旧轮只留自己的回执')
  assert.equal(byTurn.get(assistants[0].key)?.[0].receipt, conflictEventBody().receipt)
  assert.equal(byTurn.get(assistants[1].key)?.length, 1, '新轮出一张新的冲突选项卡')
  assert.equal(byTurn.get(assistants[1].key)?.[0].group, newGroup)
  assert.equal(byTurn.get(assistants[1].key)?.[0].receipt, undefined)
})

test('回执事件形状脏时不出块、不抛错，冲突投影按没有回执处理', () => {
  const events: TrialEvent[] = [
    eventOf(1, 'user', '写一份周末市集方案'),
    eventOf(2, 'file', '{"fileName":"周末市集方案.md","size":11264}'),
    // 半截 JSON：回放不能整轮失败，也不能凭空画一条「已处理」
    eventOf(3, 'workspace_conflict', '{"logicalPath":"周末市集方案.md"'),
    // 合法 JSON 但缺回执正文：同样不认
    eventOf(4, 'workspace_conflict', '{"logicalPath":"周末市集方案.md","signature":"x"}')
  ]
  const turns = turnsFromEvents(events)
  const views = conflictTurnsOf(turns)
  const assistant = views.find((turn) => turn.role === 'assistant')

  assert.ok(assistant)
  assert.equal(assistant.receipts, undefined)
  assert.equal(assistant.renames, undefined)
  const assistantTurn = turns.find((turn) => turn.role === 'assistant')
  assert.ok(assistantTurn)
  assert.equal(assistantTurn.blocks.some((block) => block.kind === 'workspace_conflict'), false)
  assert.equal(buildConflictChoicesByTurn(views, [], {}).size, 0)
})

test('回执视图：接口包错、缺字段时返回 undefined；合法时按 entryId 拼下载地址', () => {
  assert.equal(workspaceConflictReceiptOf({ code: 0, data: [] }, 858), undefined)
  assert.equal(workspaceConflictReceiptOf({ logicalPath: 'a.md' }, 858), undefined)
  const view = workspaceConflictReceiptOf(conflictEventBody([
    { fromPath: '周末市集方案.md', toPath: '周末市集方案-家庭类文案写手.md', entryId: 11, size: 11264, displayName: '家庭类文案写手' }
  ]), 858)
  assert.ok(view)
  assert.equal(view.renames[0].downloadUrl, '/api/runtime/workspace/download?sessionId=858&entryId=11')
  assert.equal(view.signature, '周末市集方案.md#11,12')
})
