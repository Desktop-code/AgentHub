/**
 * 对话区跟滚的判定。所属域：runtime（前端展示）。
 *
 * <p>为什么需要它：跟滚靠「滚动位置是否在底部附近」开门。但 `scroll` 事件不只来自用户——
 * 我们自己把 `scrollTop` 写到底也会触发一次滚动事件，而浏览器把这次事件推迟到下一帧才派发。
 * 流式期正文增长很快，等事件派发时内容可能已经长了上百像素，此时算出的「距底部」早已超标；
 * 若照旧当成「用户上翻」，跟滚会被自己关掉，且没有人再把它打开（表现就是流式停在半截）。
 *
 * <p>因此判定分三种情况：
 * 1. 距底部在阈值内：无论谁滚的，都算「在底部」，重新武装跟随；
 * 2. 远离底部，但 `scrollTop` 与我们上次写入后读回的值一致：这是我们自己写的，保持原状态；
 * 3. 其余：真正的用户上翻，关掉跟随。
 *
 * 纯函数，不读 DOM，调用方（ChatPanel.onScroll）负责传入当前测量值。
 */

/** 一次滚动判定需要的测量值。 */
export interface FollowScrollInput {
  /** 当前 scrollTop */
  scrollTop: number
  /** 当前 scrollHeight */
  scrollHeight: number
  /** 当前 clientHeight */
  clientHeight: number
  /** 上一次程序写入后读回的实际 scrollTop；-1 表示本轮还没写过 */
  selfScrollTop: number
  /** 判定前的跟随状态 */
  previous: boolean
  /** 距底部多少像素内仍算「在底部」 */
  threshold: number
}

/** 判定为「自己写的滚动」时 scrollTop 允许的误差（浏览器可能做亚像素取整）。 */
const SELF_SCROLL_TOLERANCE_PX = 2

/**
 * 滚动事件发生后，是否继续跟随底部。
 *
 * @param input 当前测量值与上一次程序写入位置
 * @return true 表示继续跟滚
 */
export function resolveFollowAfterScroll(input: FollowScrollInput): boolean {
  const distance = input.scrollHeight - input.scrollTop - input.clientHeight
  // 情况 1：已在底部附近。这也是「重新武装」的唯一入口：用户手动滚回底部后恢复跟随
  if (distance <= input.threshold) {
    return true
  }
  // 情况 2：远离底部但 scrollTop 就是我们写下去的值 → 自己触发的事件，不改状态
  if (
    input.selfScrollTop >= 0 &&
    Math.abs(input.scrollTop - input.selfScrollTop) <= SELF_SCROLL_TOLERANCE_PX
  ) {
    return input.previous
  }
  // 情况 3：用户主动上翻，停止跟滚（不抢他正在读的位置）
  return false
}

/**
 * 跟滚需要的最小 DOM 形状。只读 scrollTop / scrollHeight / clientHeight，
 * 与真实 {@link HTMLElement} 结构兼容，便于单测用桩对象替换。
 */
export interface FollowScrollElement {
  scrollTop: number
  readonly scrollHeight: number
  readonly clientHeight: number
}

/**
 * 单个滚动容器的跟滚状态。每个「思考 / 正文 / 中栏」容器各持一份，不能共用。
 */
export interface FollowScrollState {
  /** 当前是否仍在跟滚；用户上翻后置 false，滚回底部后再置 true */
  following: boolean
  /** 上一次程序写入后读回的实际 scrollTop；-1 表示还没写过（首帧 / 复位后强制钉底） */
  selfScrollTop: number
}

/**
 * 新建一份跟滚状态。容器刚挂载时 scrollTop 为 0，先标记「没写过」，
 * 第一次跟滚无条件钉到底，避免内容一次性铺满时被误判成用户上翻。
 *
 * @return 初始状态
 */
export function createFollowScrollState(): FollowScrollState {
  return { following: true, selfScrollTop: -1 }
}

/**
 * 复位跟滚状态：新一轮流式 / 结束归零时调用，下一帧重新钉到底。
 *
 * @param state 要复位的状态
 */
export function resetFollowScrollState(state: FollowScrollState): void {
  state.following = true
  state.selfScrollTop = -1
}

/**
 * 跟滚一个内部滚动容器（思考四行框 / 收起的正文框 / 中栏）。
 *
 * <p>与旧实现的区别：旧实现每次更新都用「距底部是否 > 阈值」判定，
 * 流式一帧长过阈值就把「内容变高」误判成「用户上翻」，此后永不跟滚。
 * 这里把上次程序写入的 scrollTop 作为判据：内容变高时 scrollTop 仍是自己写的值，
 * 视为自己触发的变化继续跟；只有用户真的改了 scrollTop 才停止。
 *
 * @param el        可滚动容器
 * @param state     该容器独立的跟滚状态
 * @param threshold 距底部多少像素内仍算「在底部」
 * @return true 表示本次已钉到底
 */
export function followScrollElement(
  el: FollowScrollElement,
  state: FollowScrollState,
  threshold: number
): boolean {
  // 首帧或复位后：无条件钉到底，并记录浏览器钳制后的真实值
  if (state.selfScrollTop < 0) {
    state.following = true
    el.scrollTop = el.scrollHeight
    state.selfScrollTop = el.scrollTop
    return true
  }
  state.following = resolveFollowAfterScroll({
    scrollTop: el.scrollTop,
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
    selfScrollTop: state.selfScrollTop,
    previous: state.following,
    threshold
  })
  if (!state.following) {
    return false
  }
  el.scrollTop = el.scrollHeight
  // 读回钳制后的真实值：内容不足一屏时会被夹到 0，下次判定要认这个值
  state.selfScrollTop = el.scrollTop
  return true
}
