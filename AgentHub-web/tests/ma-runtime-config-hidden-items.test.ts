/**
 * 方案运行配置页「收掉无用项」的展示契约。所属域：runtime（前端配置页）。
 *
 * <p>锁定口径：
 * <ol>
 *   <li>入口以外一律由方案主生成本轮计划，终答模式整行不展示；入口仍展示；</li>
 *   <li>上下文策略同口径：入口以外整行不展示，不再按库里旧模板是否串行判断；入口仍展示；</li>
 *   <li>「投票选优」不再作为可选项，但旧方案已存的值不改写、运行时照旧；</li>
 *   <li>隐藏只影响展示，不得清空已保存字段，也不得改其它开关的展示条件；</li>
 *   <li>页面上不再有「生成本轮计划」开关，也不再有依赖该开关显隐的行。</li>
 * </ol>
 *
 * <p>运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-runtime-config-hidden-items.test.ts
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

test('终答模式只在入口以外隐藏：非入口方案一律由方案主收口', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  assert.match(page, /<el-form-item v-if="!roundPlanHidesAnswerMode">/,
    '终答模式整行由 roundPlanHidesAnswerMode 控制显隐')
  // 入口以外开跑一律生成本轮计划，终答由计划收口，不再看协作模式或库里的开关
  assert.match(
    page,
    /roundPlanHidesAnswerMode = computed\(\(\) => !isEntryScheme\.value\)/,
    '隐藏条件＝非入口方案（不再要求串行模板与开关）'
  )
})

test('上下文策略在入口以外整行不展示，不再按库里旧模板判断', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  const selectAt = page.indexOf('v-model="form.config.maContextPolicy"')
  assert.ok(selectAt > 0, '上下文策略这一项仍应保留在页面上')
  const rowStart = page.lastIndexOf('<el-form-item', selectAt)
  const rowEnd = page.indexOf('</el-form-item>', selectAt)
  const row = page.slice(rowStart, rowEnd)
  // 与终答模式同口径：只看是不是入口，不看旧模板串行/并行
  assert.match(row.slice(0, 90), /<el-form-item v-if="!roundPlanHidesContextPolicy">/,
    '入口以外整行隐藏，不再按旧模板是否串行显隐')
  assert.doesNotMatch(row, /isSerialMode/, '隐藏条件不再引用旧串行模板')
  assert.match(
    page,
    /roundPlanHidesContextPolicy = computed\(\(\) => !isEntryScheme\.value\)/,
    '隐藏条件＝非入口方案'
  )
  // 隐藏只影响展示：已存值仍随详情回填、随保存提交
  assert.match(page, /maContextPolicy: state\.config\.maContextPolicy/,
    'maContextPolicy 仍进脏检查，隐藏期间的已存值不会丢')
})

test('投票选优不再作为选项出现，但已存值不被改写', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  assert.doesNotMatch(page, /value="VOTE"/, '终答模式的单选项里不再有投票选优')
  // 只保留服务端同口径的模板回落，不因隐藏而把旧方案改成别的模式
  assert.equal((page.match(/form\.config\.answerMode = 'CONCAT'/g) || []).length, 2,
    '只允许模板不支持投票时的两处回落，不得为隐藏行重置模式')
  // 旧值是 VOTE 时给一句只读说明，说明本页不提供选项、值保持不改
  assert.match(page, /本页不再提供该选项，已存值保持不改/,
    '旧投票配置要说明值未被改写')
  // 脏检查与保存仍带 answerMode：隐藏不参与表单，也不会把它丢掉
  const snapshotAt = page.indexOf('function editableSnapshot')
  const snapshotEnd = page.indexOf('async function markFormBaseline')
  assert.ok(snapshotAt > 0 && snapshotEnd > snapshotAt)
  assert.match(page.slice(snapshotAt, snapshotEnd), /answerMode: state\.config\.answerMode/,
    'answerMode 仍进脏检查，隐藏期间的已存值不会丢')
})

test('其余运行配置项保持可见，不因这刀被藏起或改含义', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  for (const model of [
    'form.config.maChildRunModesAllowed',
    'form.config.multiIntentEnabled',
    'form.config.maAllowParentHistoryWhenSingle',
    'form.config.maxRouteChildren',
    'form.config.maTimelyCorrection',
    'form.config.maDynamicAdd',
    'form.config.maModelSummaryEnabled'
  ]) {
    assert.match(page, new RegExp(`v-model="${model.replace(/\./g, '\\.')}"`), `${model} 仍应在页面上`)
  }
  // 生成本轮计划开关已从页面收掉：入口以外一律由方案主排人，页面不再提供这个开关
  assert.doesNotMatch(page, /v-model="form\.config\.maRoundPlanEnabled"/,
    '页面不再露出「生成本轮计划」开关')
  // 方案主下的开关只按入口分流，不再依赖串行模板或旧开关
  const timelyAt = page.indexOf('v-model="form.config.maTimelyCorrection"')
  assert.ok(timelyAt > 0)
  const timelyRow = page.slice(page.lastIndexOf('<el-form-item', timelyAt), timelyAt)
  assert.match(timelyRow, /v-if="!isEntryScheme"/, '主及时纠错只按入口分流')
  assert.doesNotMatch(timelyRow, /isSerialMode|maRoundPlanEnabled/,
    '主及时纠错不再依赖串行模板或本轮计划开关')
})
