/**
 * 方案运行配置页「收掉无用项」的展示契约。所属域：runtime（前端配置页）。
 *
 * <p>锁定口径：
 * <ol>
 *   <li>生成本轮计划已打开时，终答模式整行不展示；关掉开关立即恢复；</li>
 *   <li>上下文策略已锁定（路由后串行）时整行不展示，不再给一个灰控件；</li>
 *   <li>「投票选优」不再作为可选项，但旧方案已存的值不改写、运行时照旧；</li>
 *   <li>隐藏只影响展示，不得清空已保存字段，也不得改其它开关的展示条件。</li>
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

test('终答模式只在「真的会生成本轮计划」时隐藏：串行 + 非入口 + 开关已开', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  assert.match(page, /<el-form-item v-if="!roundPlanHidesAnswerMode">/,
    '终答模式整行由 roundPlanHidesAnswerMode 控制显隐')
  // 条件写在一个 computed 里：入口与其它模板即使库里误存开关也不隐藏
  assert.match(
    page,
    /roundPlanHidesAnswerMode = computed\(\s*\n\s*\(\) => isSerialMode\.value && !isEntryScheme\.value && form\.config\.maRoundPlanEnabled === true/,
    '隐藏条件＝路由后串行、非入口方案、本轮计划已打开'
  )
})

test('上下文策略锁定后整行不展示，不再留一个灰掉的下拉', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  const selectAt = page.indexOf('v-model="form.config.maContextPolicy"')
  assert.ok(selectAt > 0)
  const rowStart = page.lastIndexOf('<el-form-item', selectAt)
  const rowEnd = page.indexOf('</el-form-item>', selectAt)
  const row = page.slice(rowStart, rowEnd)
  assert.match(row.slice(0, 80), /<el-form-item v-if="!isSerialMode">/,
    '路由后串行锁定策略时整行隐藏')
  // 隐藏行内不再保留 :disabled 的锁定下拉与「继承前置结果（锁定）」选项
  assert.doesNotMatch(row, /:disabled="isSerialMode"/, '锁定的灰下拉应随整行一起收掉')
  assert.doesNotMatch(row, /继承前置结果（锁定）/, '锁定文案不再出现在隐藏行里')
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
    'form.config.maRoundPlanEnabled',
    'form.config.maTimelyCorrection'
  ]) {
    assert.match(page, new RegExp(`v-model="${model.replace(/\./g, '\\.')}"`), `${model} 仍应在页面上`)
  }
  // 本轮计划与主及时纠错的显示条件沿用既有口径，本刀不改
  assert.match(page, /v-if="isSerialMode && !isEntryScheme"/, '生成本轮计划开关条件不变')
  assert.match(
    page,
    /v-if="isSerialMode && !isEntryScheme && form\.config\.maRoundPlanEnabled"/,
    '主及时纠错开关条件不变'
  )
})
