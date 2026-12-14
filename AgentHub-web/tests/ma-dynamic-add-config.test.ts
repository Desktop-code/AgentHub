/**
 * 方案配置页「动态加人」开关的展示与落值契约。所属域：runtime（前端配置页）。
 *
 * <p>锁三条口径：默认关、只在入口以外的方案露出、只拨开关也算有改动（进脏检查）。
 * 不得把它挂到「必须有检查角色 / 必须有闸门」上，也不得让入口方案（智能网关）露出补人开关。
 * 入口以外开跑一律生成本轮计划，因此不再要求串行模板或库里「生成本轮计划」开关为开。
 *
 * <p>运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-dynamic-add-config.test.ts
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

test('动态加人开关在入口以外露出，不再依赖串行模板或本轮计划开关', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  const switchAt = page.indexOf('v-model="form.config.maDynamicAdd"')
  assert.ok(switchAt > 0, '应能找到动态加人开关')
  // 只取这条开关自己的 el-form-item：避免把上一行的 :disabled 也算进来
  const context = page.slice(page.lastIndexOf('<el-form-item', switchAt), switchAt + 160)

  assert.match(
    context,
    /<el-form-item v-if="!isEntryScheme">/,
    '显示条件：入口以外的方案'
  )
  // 入口以外一律生成本轮计划，所以不再按串行模板或旧开关显隐
  assert.doesNotMatch(context, /isSerialMode|maRoundPlanEnabled/,
    '不再依赖串行模板或「生成本轮计划」开关')
  // 不要求先有检查角色 / 闸门才能开关
  assert.doesNotMatch(context, /hasGate|gateCount|检查角色才|:disabled=/)
})

test('动态加人默认关，并说明多数轮次仍按开跑计划执行', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  assert.match(page, /maDynamicAdd: false/, '默认配置应为关')
  assert.match(
    page,
    /默认关闭；开着也只在缺人且打回 \/ 主纠错走不下去时补人，多数轮次仍按开跑计划执行/,
    '开关旁说明要写清窄触发与默认关'
  )
  // 只拨开关也算有改动：布尔归一进脏检查
  assert.match(page, /maDynamicAdd: state\.config\.maDynamicAdd === true/)
})

test('动态加人落库字段与「主及时纠错」同形：方案级布尔位', () => {
  const types = readSrc('src/types/ma.ts')
  assert.match(types, /maDynamicAdd\?: boolean/, 'MaRuntimeConfig 应有可选布尔位')
  // 与主及时纠错并列，说明依赖本轮计划；不得写成必填或对象结构
  const at = types.indexOf('maDynamicAdd?: boolean')
  const context = types.slice(Math.max(0, at - 900), at + 40)
  assert.match(context, /maTimelyCorrection\?: boolean/)
})
