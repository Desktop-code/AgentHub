/**
 * 成员收口后结论和正文怎么摆。所属域：runtime（前端展示）。
 *
 * <p>设计 / 实现 / 检查收口后，上面那句结论一直留着，点「展开全文」只在它下面打开正文，
 * 收起只收正文。流式过程先只出正文（约四行），收口后才切到「上句下展开」，
 * 直播过程中不同时出两段。询问、需用户确认、以及没有结论字段的单 Agent，仍走原来的正文。
 * 不从正文截一句：没有 conclusion 就保持正文。正文和结论说法不一致时两边都留，不改、不藏。
 */

/** 计算默认可见文字需要的字段（与参与者卡同形，方便单测） */
export interface MemberAnswerInput {
  /** 完整正文 */
  answer?: string
  /** 独立的一句话结论；空表示没有这个字段 */
  conclusion?: string
  /** 这一位是否还在输出 */
  pending?: boolean
  /** 询问或需用户确认；有未答选项时不收成一句话 */
  choice?: { options?: unknown[]; reply?: string }
  /** 用户是否点了展开全文 */
  expanded: boolean
}

/** 这一拍该画的文字 */
export interface MemberAnswerView {
  /**
   * sentence＝收口后只留结论；full＝结论仍在、正文在下面展开；
   * body＝原来的正文口径（含流式四行、询问、单 Agent）。
   */
  mode: 'sentence' | 'full' | 'body'
  /** 收口后一直留着的那一句；流式 / 无结论时为空，避免和正文叠成两段 */
  sentence: string
  /** 结论下面的正文。收起时为空；流式和单 Agent 把整段正文放这里 */
  body: string
  /**
   * 当前主文字。有结论时始终是这一句，展开也不换成正文。
   * 没有结论时等于正文，单 Agent 因此不受影响。
   */
  text: string
}

/**
 * 决定结论和正文现在各放哪一段。
 *
 * <p>收口后只读独立结论字段，这一句不因展开被换掉。没有这个字段就保持正文，不从正文截前几行。
 * 检查的「通过：／不通过：」也走这个字段，详细走查留在正文里，在这一句下面展开。
 *
 * @param input 卡片上的正文、结论、是否还在跑、选项、是否已展开
 * @return 展示模式、一直留着的结论、以及当前要不要画出正文
 */
export function memberAnswerView(input: MemberAnswerInput): MemberAnswerView {
  const answer = input.answer || ''
  const conclusion = (input.conclusion || '').trim()
  const asking = (input.choice?.options?.length || 0) > 0 && !(input.choice?.reply || '').trim()
  // 还在流、正在问人、或根本没有结论字段：只出正文，不提前叠成上下两段
  if (!conclusion || input.pending === true || asking) {
    return { mode: 'body', sentence: '', body: answer, text: answer }
  }
  const full = answer.trim()
  // 正文去掉空白后还有内容、且和这一句不同，才在结论下面打开；空正文展开也不切走结论
  const showBody = input.expanded && !!full && full !== conclusion
  return {
    mode: showBody ? 'full' : 'sentence',
    sentence: conclusion,
    body: showBody ? answer : '',
    text: conclusion
  }
}

/**
 * 收口后的一句话要不要出「展开全文」。
 *
 * <p>正文有内容且和这一句不是同一段才展开。正文为空或只有空白时不给按钮。
 * 返回 null 表示还在走原来的正文口径，由四行实测决定按钮，单 Agent 因此不受影响。
 *
 * @param input 与 {@link memberAnswerView} 相同的输入
 * @return expand / collapse / none；null 表示交给原来的四行按钮
 */
export function settledExpandAction(input: MemberAnswerInput): 'expand' | 'collapse' | 'none' | null {
  const view = memberAnswerView(input)
  const full = (input.answer || '').trim()
  const sentence = (input.conclusion || '').trim()
  if (view.mode === 'sentence') {
    return full && full !== sentence ? 'expand' : 'none'
  }
  if (view.mode === 'full') {
    return 'collapse'
  }
  return null
}
