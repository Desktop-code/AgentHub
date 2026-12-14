/**
 * 方案配置页「主及时纠错」开关的展示契约。所属域：runtime（前端配置页）。
 *
 * <p>锁一条产品口径：主及时纠错是独立的方案级开关，不是检查 / 验收闸门。
 * 开关只看「入口以外的方案」，不得改成「必须先有检查角色才显示 / 才允许保存」，
 * 也不得在无闸门时隐藏或禁用。入口以外一律生成本轮计划，因此不再要求串行模板或旧开关为开。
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

test('主及时纠错开关在入口以外露出，不要求名单里有检查角色', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  const switchAt = page.indexOf('v-model="form.config.maTimelyCorrection"')
  assert.ok(switchAt > 0, '应能找到主及时纠错开关')
  // 只取这条开关自己的 el-form-item：避免把上一行的 :disabled 也算进来
  const context = page.slice(page.lastIndexOf('<el-form-item', switchAt), switchAt + 120)

  assert.match(
    context,
    /<el-form-item v-if="!isEntryScheme">/,
    '显示条件：入口以外的方案'
  )
  // 入口以外一律生成本轮计划，所以不再按串行模板或旧开关显隐
  assert.doesNotMatch(context, /isSerialMode|maRoundPlanEnabled/,
    '不再依赖串行模板或「生成本轮计划」开关')
  // 不得要求先有检查角色，也不得在无闸门时禁用
  assert.doesNotMatch(context, /hasGate|gateCount|检查角色才|:disabled=/)
})

test('主及时纠错补了一句「不是检查或验收」的说明，没有重排其它开关', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  assert.match(page, /这不是检查或验收，没有检查角色时也可以打开/,
    '配置页应说明没有检查角色时也能打开')
  assert.match(page, /主只在成员交卷后判断是否严重偏离/,
    '说明要写清主只判断偏离，不替代检查')
  // 生成本轮计划开关已从页面收掉：入口以外一律由方案主排人，方案主下的开关只按入口分流
  assert.doesNotMatch(page, /v-model="form\.config\.maRoundPlanEnabled"/,
    '页面不再露出「生成本轮计划」开关')
  const timelyAt = page.indexOf('v-model="form.config.maTimelyCorrection"')
  const timelyRow = page.slice(page.lastIndexOf('<el-form-item', timelyAt), timelyAt)
  assert.match(timelyRow, /v-if="!isEntryScheme"/)
})
