/**
 * 对话行展示结果按行缓存的本地用例。所属域：runtime（前端）。
 *
 * 覆盖：
 * 1) 同一签名命中缓存，不重复投影；
 * 2) 只有这一行签名变了才重算，其它行继续复用；
 * 3) 参与者身份 / 路由块 / 候选变化必须让签名失效；
 * 4) 对话页模板只读 row.display，不再反复调用原来的投影函数。
 *
 * 运行：在 AgentHub-web 目录执行 npm test（用例目录不进仓）。
 */
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import test from 'node:test'
import type { ChatTurn } from '../src/types/runtime.ts'
import {
  ChatRowDisplayCache,
  chatRowDisplaySignature,
  type ChatRowDisplay
} from '../src/components/runtime/chatRowDisplay.ts'
import { assistantTurn } from '../src/components/runtime/trialMessages.ts'

const WEB_ROOT = join(dirname(fileURLToPath(import.meta.url)), '..')

/**
 * 读前端源码，供模板契约断言。
 *
 * @param relative 相对 AgentHub-web 的路径
 * @return 文件全文
 */
function readSrc(relative: string): string {
  return readFileSync(join(WEB_ROOT, relative), 'utf8')
}

/**
 * 造一份最小展示结果，只用来区分缓存命中与重算。
 *
 * @param mark 写入展示名，便于断言拿到的是哪一次投影
 * @return 展示结果
 */
function displayOf(mark: string): ChatRowDisplay {
  return {
    look: {
      name: mark,
      initial: mark.slice(0, 1),
      color: '#fff',
      initialColor: '#000',
      custom: false
    },
    avatarStyle: { background: '#fff', color: '#000' },
    displayName: mark,
    routeChain: { label: '交给', names: [] },
    lanes: [],
    feed: [],
    hasFeed: false,
    hasActor: false,
    hasProcess: false
  }
}

/**
 * 造一轮已结束的助手消息。
 *
 * @param key 行稳定键
 * @return 助手轮
 */
function doneTurn(key: string): ChatTurn {
  const turn = assistantTurn(key, 'done')
  turn.blocks = [{ kind: 'assistant', text: '上一轮已经结束' }]
  return turn
}

test('同一签名命中缓存：同一行不会投影第二次', () => {
  const cache = new ChatRowDisplayCache()
  const turn = doneTurn('t-keep')
  const signature = chatRowDisplaySignature(turn, 'Router', 'pool-a')
  let builds = 0
  const first = cache.project(turn.key, signature, () => {
    builds += 1
    return displayOf('first')
  })
  const second = cache.project(turn.key, signature, () => {
    builds += 1
    return displayOf('second')
  })
  assert.equal(builds, 1)
  assert.equal(second, first)
  assert.equal(second.displayName, 'first')
})

test('只有签名变化的那一行重算，其它行继续复用', () => {
  const cache = new ChatRowDisplayCache()
  const settled = doneTurn('t-old')
  const live = assistantTurn('t-live', 'streaming')
  live.blocks = [{ kind: 'assistant', text: '正在' }]
  const settledSig = chatRowDisplaySignature(settled, 'Router', 'pool-a')
  const liveSig = chatRowDisplaySignature(live, 'Router', 'pool-a')
  const settledDisplay = cache.project(settled.key, settledSig, () => displayOf('old'))
  cache.project(live.key, liveSig, () => displayOf('live-1'))

  live.blocks[0].text = '正在输出更多'
  const liveSigAfter = chatRowDisplaySignature(live, 'Router', 'pool-a')
  assert.notEqual(liveSigAfter, liveSig)
  const liveDisplay = cache.project(live.key, liveSigAfter, () => displayOf('live-2'))
  const settledAgain = cache.project(settled.key, settledSig, () => displayOf('old-rebuilt'))

  assert.equal(liveDisplay.displayName, 'live-2')
  assert.equal(settledAgain, settledDisplay)
  assert.equal(settledAgain.displayName, 'old')
})

test('参与者身份、路由块和候选变化都必须让签名失效', () => {
  const turn = assistantTurn('t-sig', 'streaming')
  turn.blocks = [{ kind: 'route', text: '路由到 制度知识专家', begin: true }]
  const before = chatRowDisplaySignature(turn, 'Router', 'pool-a')

  turn.blocks[0].participantId = 'a-1'
  const afterIdentity = chatRowDisplaySignature(turn, 'Router', 'pool-a')
  assert.notEqual(afterIdentity, before, 'begin 原位补身份必须作废缓存')

  turn.blocks[0].text = '路由到 制度知识专家（policy），依据：用户点名'
  const afterRoute = chatRowDisplaySignature(turn, 'Router', 'pool-a')
  assert.notEqual(afterRoute, afterIdentity, '路由块正文变化必须作废缓存')

  const afterCandidates = chatRowDisplaySignature(turn, 'Router', 'pool-b')
  assert.notEqual(afterCandidates, afterRoute, '候选变化必须作废缓存')
})

test('对话页模板只读行展示结果，不再反复调用原来的投影', () => {
  const chat = readSrc('src/components/runtime/ChatPanel.vue')
  assert.match(chat, /buildChatRows\(props\.turns\)/)
  assert.match(chat, /rowDisplayCache\.project/)
  assert.match(chat, /row\.display!\.look/)
  assert.match(chat, /row\.display!\.routeChain/)
  assert.match(chat, /row\.display!\.lanes/)
  assert.match(chat, /row\.display!\.feed/)
  assert.equal(chat.includes('assistantLook(row.turn)'), false)
  assert.equal(chat.includes('routeChainOf(row.turn)'), false)
  assert.equal(chat.includes('lanesOf(row.turn)'), false)
  assert.equal(chat.includes('participantFeedOf(row.turn)'), false)
})
