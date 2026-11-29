/**
 * 方案成员「显式闸门标记」的配置契约。所属域：runtime（前端配置页）。
 *
 * <p>锁定口径：
 * <ol>
 *   <li>成员行只补一个「闸门」开关，就是「这是闸门」，不再拆检查 / 验收 / 评审 / 测试四套；</li>
 *   <li>开关值 {@code isGate} 要跟着详情回填、脏检查与保存载荷走完整一圈，
 *       否则拨了开关也存不进库；</li>
 *   <li>不重排编辑方案表单，也不改其它开关的默认值。</li>
 * </ol>
 *
 * <p>运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/ma-candidate-gate-config.test.ts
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

test('成员行只有一个「闸门」开关，没有拆成检查 / 验收 / 评审 / 测试四套', () => {
  const panel = readSrc('src/components/agent/MaRoutePoolPanel.vue')
  // 闸门列只在普通方案出现；对话入口只判定 / 分发，不展示也不读这个标记
  assert.match(panel, /<el-table-column v-if="!isEntry" label="闸门"/,
    '成员表应在普通方案里显示「闸门」列，入口隐藏')
  assert.match(panel, /v-model="row\.isGate"[\s\S]*?:active-value="1"[\s\S]*?:inactive-value="0"/,
    '开关直接把行上的 isGate 落成 1 / 0')
  // 只有这一个标记：不再出现「检查 / 验收 / 评审 / 测试」四套列或四套字段
  for (const word of ['检查', '验收', '评审', '测试']) {
    assert.equal(panel.includes(`label="${word}"`), false, `不再为「${word}」单开一列`)
  }
  // 关闭态要说明仍是「未打标」，服务端继续按关键词兜底
  assert.match(panel, /关闭＝未打标/, '关闭的语义要写清，避免被理解成「强制不是闸门」')
})

test('isGate 从详情回填到保存载荷走完整一圈，并参与脏检查', () => {
  const page = readSrc('src/views/ma/list/index.vue')
  // 详情回填：非 1 一律按 0（老数据没有该列）
  assert.match(page, /isGate: item\.isGate === 1 \? 1 : 0/, '详情回填要归一成 1 / 0')
  // 新增行默认 0，打开抽屉时不会给老方案平白打标
  assert.match(page, /enabled: 1,\s*\n\s*\/\/ 新行默认不当作闸门[^\n]*\n\s*isGate: 0/,
    '新增候选默认未打标')
  // 脏检查快照带上 isGate，否则只拨开关时保存按钮不亮
  const snapshotAt = page.indexOf('function editableSnapshot')
  const snapshotEnd = page.indexOf('async function markFormBaseline')
  assert.ok(snapshotAt > 0 && snapshotEnd > snapshotAt)
  assert.match(page.slice(snapshotAt, snapshotEnd), /isGate: item\.isGate === 1 \? 1 : 0/,
    '只拨闸门开关也要算改动')
  // 三类目标提交都带 isGate
  const saveAt = page.indexOf('function toCandidateSave')
  assert.ok(saveAt > 0)
  const save = page.slice(saveAt, saveAt + 1400)
  assert.equal((save.match(/isGate: item\.isGate === 1 \? 1 : 0/g) || []).length, 3,
    'AGENT / MA / WORKFLOW 三条保存分支都要带上闸门标记')
})

test('不重排编辑方案表单：原有「执行顺序 / 启用 / 移除」列仍在，闸门只是插了一列', () => {
  const panel = readSrc('src/components/agent/MaRoutePoolPanel.vue')
  const gateAt = panel.indexOf('label="闸门"')
  assert.ok(gateAt > panel.indexOf('<el-table-column label="执行顺序"'), '闸门列在顺序之后')
  assert.ok(gateAt > panel.indexOf('<el-table-column label="启用"'), '闸门列在启用之后')
  assert.ok(gateAt < panel.indexOf('<el-table-column label="移除"'), '闸门列在移除之前')
})

test('入口藏闸门列但不清库值：回填、脏检查、保存载荷仍原样带上 isGate', () => {
  const panel = readSrc('src/components/agent/MaRoutePoolPanel.vue')
  // 只是展示条件，不是把行上的 isGate 抹成 0 / undefined
  assert.doesNotMatch(panel, /row\.isGate\s*=\s*(0|null|undefined|false)/,
    '入口隐藏列不得改写行上的 isGate')
  const page = readSrc('src/views/ma/list/index.vue')
  const saveAt = page.indexOf('function toCandidateSave')
  const save = page.slice(saveAt, saveAt + 1400)
  assert.equal((save.match(/isGate: item\.isGate === 1 \? 1 : 0/g) || []).length, 3,
    '入口与方案共用同一份保存逻辑：三条分支继续回传已存值，不清库')
})
