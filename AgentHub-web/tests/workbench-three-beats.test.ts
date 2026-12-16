/**
 * 工作台「三拍时序 + 底部步骤提示」的单测（node:test，无浏览器）。所属域：runtime（前端）。
 *
 * 覆盖：
 * 1) 思考还在输出、正文未出时，直播不因工具开始或返回收起思考；
 * 2) 正文一出现，思考框收起；刷新时工具已经在卡上，思考保持收起；
 * 3) 底部提示严格跟真实事件：规划中 / 思考中 / 调用工具中 / 作答中；
 * 4) 本轮结束、出错、待批准时提示消失，不编造状态。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import {
  isThinkOpenByDefault,
  toolsAlreadyThereOnFirstSight
} from '../src/components/runtime/workbench/workbenchContentBox.ts'
import {
  STEP_HINT_ANSWERING,
  STEP_HINT_PLANNING,
  STEP_HINT_THINKING,
  STEP_HINT_TOOL,
  liveStepHintOf
} from '../src/components/runtime/workbench/workbenchStepHint.ts'

test('三拍第一拍：还在思考且没有工具 / 结果时，思考框展开', () => {
  const expert = { kind: 'actor' as const, answer: '' }
  assert.equal(isThinkOpenByDefault(expert, true, true), true)
})

test('直播：工具开始或已经返回，思考还在写且正文未出，思考框保持展开', () => {
  const expert = { kind: 'actor' as const, answer: '' }
  // 第六参缺省＝工具是看着它后出现的，不按刷新收起
  assert.equal(isThinkOpenByDefault(expert, true, true, true, false, false), true)
  assert.equal(isThinkOpenByDefault(expert, true, true, true), true)
})

test('直播：正文一出现，思考框收起', () => {
  const expert = { kind: 'actor' as const, answer: '年假可顺延' }
  assert.equal(isThinkOpenByDefault(expert, true, true, true, true, false), false)
  assert.equal(isThinkOpenByDefault(expert, true, true, false, true), false)
})

test('刷新：打开时工具结果已经在卡上，即使这一位还在跑也收起思考', () => {
  const expert = { kind: 'actor' as const, answer: '' }
  assert.equal(isThinkOpenByDefault(expert, true, true, true, false, true), false)
})

test('第一次看到这张卡时有没有工具，只记一次', () => {
  const memory = new Map<string, boolean>()
  assert.equal(toolsAlreadyThereOnFirstSight(memory, 'turn:actor-游戏实现', false), false)
  // 之后工具才到：仍算直播里后出现的，不能改成「打开时就有」
  assert.equal(toolsAlreadyThereOnFirstSight(memory, 'turn:actor-游戏实现', true), false)
  const refreshed = new Map<string, boolean>()
  assert.equal(toolsAlreadyThereOnFirstSight(refreshed, 'turn:actor-游戏体验检查', true), true)
  assert.equal(toolsAlreadyThereOnFirstSight(refreshed, 'turn:actor-游戏体验检查', true), true)
})

test('本轮结束：无论有没有工具与结果，思考框一律收起', () => {
  const expert = { kind: 'actor' as const, answer: '' }
  assert.equal(isThinkOpenByDefault(expert, false, true, false, false), false)
  assert.equal(isThinkOpenByDefault(expert, false, true, true, true), false)
})

test('底部提示：一条过程事件都没有时是规划中', () => {
  assert.equal(liveStepHintOf([], true), STEP_HINT_PLANNING)
  assert.equal(liveStepHintOf(undefined, true), STEP_HINT_PLANNING)
})

test('底部提示：尾块是推理 → 思考中', () => {
  assert.equal(liveStepHintOf([{ kind: 'route' }, { kind: 'reasoning' }], true), STEP_HINT_THINKING)
})

test('底部提示：有工具正在跑 → 调用工具中（优先于其它判断）', () => {
  const blocks = [{ kind: 'reasoning' }, { kind: 'tool', toolState: 'running' }]
  assert.equal(liveStepHintOf(blocks, true), STEP_HINT_TOOL)
})

test('底部提示：工具已回、正文未开始 → 等模型继续思考', () => {
  assert.equal(liveStepHintOf([{ kind: 'tool', toolState: 'done' }], true), STEP_HINT_THINKING)
  assert.equal(liveStepHintOf([{ kind: 'tool', toolState: 'error' }], true), STEP_HINT_THINKING)
})

test('底部提示：尾块是正文 → 作答中', () => {
  assert.equal(liveStepHintOf([{ kind: 'reasoning' }, { kind: 'assistant' }], true), STEP_HINT_ANSWERING)
})

test('底部提示：本轮结束 / 出错 / 待批准时消失', () => {
  assert.equal(liveStepHintOf([{ kind: 'reasoning' }], false), '')
  assert.equal(liveStepHintOf([{ kind: 'reasoning' }], true, true), '')
  assert.equal(liveStepHintOf([{ kind: 'assistant' }, { kind: 'error' }], true), '')
})

test('底部提示：计划 / 步骤有自己的卡片，不在这里猜拍', () => {
  assert.equal(liveStepHintOf([{ kind: 'plan' }], true), '')
  assert.equal(liveStepHintOf([{ kind: 'step' }], true), '')
})

test('底部提示：产物 / 图片文字等素材不改变当前拍，继续往前找', () => {
  const blocks = [{ kind: 'reasoning' }, { kind: 'file' }, { kind: 'vision' }]
  assert.equal(liveStepHintOf(blocks, true), STEP_HINT_THINKING)
})

test('底部提示：工作流有自己的运行状态，不假装思考中', () => {
  assert.equal(liveStepHintOf([{ kind: 'route', text: '运行工作流「报告流水线」…' }], true), '')
  // 普通「路由到」仍然是等这位参与者开口
  assert.equal(liveStepHintOf([{ kind: 'route', text: '路由到 制度知识专家（policy）' }], true), STEP_HINT_THINKING)
})
