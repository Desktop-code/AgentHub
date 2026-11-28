/**
 * 方案配置页「主及时纠错」开关的展示契约。所属域：runtime（前端配置页）。
 *
 * <p>锁一条产品口径：主及时纠错是独立的方案级开关，不是检查 / 验收闸门。
 * 开关只看「路由后串行 + 非入口方案 + 本轮计划已打开」，不得改成
 * 「必须先有检查角色才显示 / 才允许保存」，也不得在无闸门时隐藏或禁用。
 *
 * <p>运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-timely-correction-config.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

/** 前端工程根目录：源码契约断言读同一份仓内文件。 */
const WEB_ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..')

/**
 * 读仓内源文件文本。
 *
 * @param rel 相对 AgentHub-web 的路径
 * @return 文件全文
 */
function readSrc(rel: string): string {
  return readFileSync(join(WEB_ROOT, rel), 'utf8')
}

test('主及时纠错开关只看串行 + 非入口 + 本轮计划，不要求名单里有检查角色', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  const switchAt = page.indexOf('v-model="form.config.maTimelyCorrection"')
  assert.ok(switchAt > 0, '应能找到主及时纠错开关')
  // 取开关前一段模板：v-if 与提示都应落在这一段里
  const context = page.slice(Math.max(0, switchAt - 1400), switchAt + 120)

  assert.match(
    context,
    /v-if="isSerialMode && !isEntryScheme && form\.config\.maRoundPlanEnabled"/,
    '显示条件仍是：路由后串行、非入口方案、本轮计划已打开'
  )
  // 入口方案不显示：这是原有口径，本刀不得改掉
  assert.match(context, /!isEntryScheme/)
  // 不得要求先有检查角色，也不得在无闸门时禁用
  assert.doesNotMatch(context, /hasGate|gateCount|检查角色才|:disabled=/)
})

test('主及时纠错补了一句「不是检查或验收」的说明，没有重排其它开关', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  assert.match(page, /这不是检查或验收，没有检查角色时也可以打开/,
    '配置页应说明没有检查角色时也能打开')
  assert.match(page, /主只在成员交卷后判断是否严重偏离/,
    '说明要写清主只判断偏离，不替代检查')
  // 本轮计划开关的显示条件是既有口径，不能被这刀改成依赖闸门
  const planAt = page.indexOf('v-model="form.config.maRoundPlanEnabled"')
  assert.ok(planAt > 0)
  const planContext = page.slice(Math.max(0, planAt - 900), planAt + 120)
  assert.match(planContext, /v-if="isSerialMode && !isEntryScheme"/)
})
