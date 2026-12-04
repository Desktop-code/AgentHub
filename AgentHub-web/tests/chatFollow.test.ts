/**
 * 对话区跟滚判定的窄测。所属域：runtime（前端展示）。
 *
 * <p>回归点：流式期「我们自己写 scrollTop」也会派发 scroll 事件，且派发时正文往往又长了。
 * 若把它当成用户上翻，跟滚会被自己关掉，整轮回答停在半截（不动鼠标就再也回不到底部）。
 *
 * 运行：node --experimental-strip-types --test tests/chatFollow.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'

import {
  createFollowScrollState,
  followScrollElement,
  resetFollowScrollState,
  resolveFollowAfterScroll
} from '../src/components/runtime/chatFollow.ts'
import { renderStreamingMarkdown } from '../src/utils/simpleMarkdown.ts'

/** 默认一屏 600 高、内容 2000 高：max scrollTop = 1400 */
function base(overrides: Partial<Parameters<typeof resolveFollowAfterScroll>[0]> = {}) {
  return resolveFollowAfterScroll({
    scrollTop: 1400,
    scrollHeight: 2000,
    clientHeight: 600,
    selfScrollTop: -1,
    previous: true,
    threshold: 80,
    ...overrides
  })
}

test('滚到底：继续跟随', () => {
  assert.equal(base(), true)
})

test('阈值内也算在底部（容差 80px）', () => {
  assert.equal(base({ scrollTop: 1400 - 80 }), true)
})

test('用户上翻：停止跟滚', () => {
  assert.equal(base({ scrollTop: 600, selfScrollTop: 1400 }), false)
})

test('自己写的滚动 + 事件派发时正文已增长：保持原状态（关键回归）', () => {
  // 上一帧我们把 scrollTop 写到 1400；等事件派发时内容长到 2400，max 变 1800
  assert.equal(
    base({ scrollTop: 1400, scrollHeight: 2400, selfScrollTop: 1400, previous: true }),
    true
  )
  // 若原状态已经是「不跟」，也不能被一次自己写的滚动反过来打开
  assert.equal(
    base({ scrollTop: 1400, scrollHeight: 2400, selfScrollTop: 1400, previous: false }),
    false
  )
})

test('从未写过 scrollTop 且远离底部：判为用户上翻', () => {
  assert.equal(base({ scrollTop: 200, selfScrollTop: -1 }), false)
})

test('亚像素取整的容差内仍算自己写的', () => {
  assert.equal(base({ scrollTop: 1398, scrollHeight: 2400, selfScrollTop: 1400, previous: true }), true)
})

test('内容不足一屏（scrollTop 与 max 都是 0）：始终跟随', () => {
  assert.equal(base({ scrollTop: 0, scrollHeight: 600, clientHeight: 600 }), true)
})

/**
 * 造一个会像浏览器一样把 scrollTop 钳制到 [0, scrollHeight - clientHeight] 的桩。
 *
 * @param scrollHeight 内容高度
 * @param clientHeight 可视高度
 * @return 可读写 scrollTop 的桩元素
 */
function scrollable(scrollHeight: number, clientHeight: number) {
  const element = {
    _top: 0,
    scrollHeight,
    clientHeight,
    get scrollTop() {
      return this._top
    },
    set scrollTop(value: number) {
      this._top = Math.max(0, Math.min(value, this.scrollHeight - this.clientHeight))
    }
  }
  return element
}

test('内容一帧长过阈值（HTML/代码流式常见）：仍钉住真实底部', () => {
  const el = scrollable(400, 100)
  const state = createFollowScrollState()
  // 首帧先钉到底
  assert.equal(followScrollElement(el, state, 48), true)
  assert.equal(el.scrollTop, 300)

  // 下一帧内容猛增 600px（用户没动）：旧实现会因 distance=600>48 误判为用户上翻
  el.scrollHeight = 1000
  assert.equal(followScrollElement(el, state, 48), true)
  assert.equal(el.scrollTop, 900)
})

test('用户上翻后停止跟滚；再滚回底部恢复', () => {
  const el = scrollable(400, 100)
  const state = createFollowScrollState()
  followScrollElement(el, state, 48)
  el.scrollHeight = 900

  // 用户主动上翻到 100：距底部 700px，停止跟滚且不拽回
  el.scrollTop = 100
  assert.equal(followScrollElement(el, state, 48), false)
  assert.equal(el.scrollTop, 100)

  // 内容继续增长也不抢位置
  el.scrollHeight = 1200
  assert.equal(followScrollElement(el, state, 48), false)
  assert.equal(el.scrollTop, 100)

  // 用户自己滚回底部附近：重新跟滚
  el.scrollTop = 1100
  assert.equal(followScrollElement(el, state, 48), true)
  assert.equal(el.scrollTop, 1100)
})

test('复位后下一帧重新钉到底（结束归零 / 新一轮流式）', () => {
  const el = scrollable(900, 100)
  const state = createFollowScrollState()
  followScrollElement(el, state, 48)
  el.scrollTop = 100
  followScrollElement(el, state, 48)
  assert.equal(state.following, false)

  resetFollowScrollState(state)
  assert.equal(followScrollElement(el, state, 48), true)
  assert.equal(el.scrollTop, 800)
})

test('流式 HTML 未闭合标签按纯文本转义，不注入 DOM', () => {
  const html = renderStreamingMarkdown('<button id="undo>撤销 & 重做')
  // 未闭合标签与 & 必须转义成文本：既不能生成真实 <button>，也不能把后面的字吃掉
  assert.equal(html.includes('<button'), false)
  assert.ok(html.includes('&lt;button'))
  assert.ok(html.includes('&quot;undo'))
  assert.ok(html.includes('撤销'))
  assert.ok(html.includes('&amp;'))
  assert.ok(html.includes('重做'))
})
