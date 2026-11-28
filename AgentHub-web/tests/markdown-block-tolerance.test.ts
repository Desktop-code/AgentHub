/**
 * 轻量 Markdown 的块级宽容测试。所属域：runtime（前端展示）。
 *
 * 覆盖验收点：
 * 1) `##一、游戏定义**名称**：…` 这类「井号后无空格 + 正文接在同一行」的输出，
 *    标题必须单独成块，加粗不再和标题挤在一行；
 * 2) `##二、轮次与先手规则1.每局…` 的标题与有序列表拆开，列表正常成块；
 * 3) `-模式 A…` / `1.每局…` 省略标记空格时也按列表渲染；
 * 4) 规范写法（`## 标题`、`- 项`、`1. 项`）保持原样，不因宽容处理改变既有口径。
 *
 * 运行（在 AgentHub-web 目录）：
 *   node --experimental-strip-types --test tests/markdown-block-tolerance.test.ts
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { renderSimpleMarkdown } from '../src/utils/simpleMarkdown.ts'

test('无空格标题后紧跟加粗：标题单独成块，加粗回到正文', () => {
  const html = renderSimpleMarkdown('##一、游戏定义**名称**：井字棋（Tic-Tac-Toe）单页双人版**棋盘**：3×3共9格')
  assert.match(html, /^<h2>一、游戏定义<\/h2>/, '标题只保留标题本身')
  assert.match(html, /<p><strong>名称<\/strong>：井字棋/, '加粗从新段落开始')
  assert.ok(!html.includes('<h2>一、游戏定义<strong>'), '标题不能把加粗一起吞进去')
})

test('无空格标题后紧跟有序列表：标题与列表拆成两块', () => {
  const html = renderSimpleMarkdown([
    '##二、轮次与先手规则1.每局 X固定先手；新一局再以 X先手。',
    '2.每次落子后立即换手。'
  ].join('\n'))
  assert.match(html, /^<h2>二、轮次与先手规则<\/h2><ol>/, '标题后立即开始有序列表')
  assert.match(html, /<li>每局 X固定先手/, '第一项不再和标题同处一行')
  assert.match(html, /<li>每次落子后立即换手。/)
})

test('无空格标题以标题词收尾、正文直接接在后面：仍能拆开', () => {
  const html = renderSimpleMarkdown('##六、人机对战（模式 B）的决策规则程序执 O，必须按以下优先级决策。')
  assert.match(html, /^<h2>六、人机对战（模式 B）的决策规则<\/h2>/, '标题到「规则」结束')
  assert.match(html, /<p>程序执 O，必须按以下优先级决策。<\/p>/, '正文另起一段')
})

test('单独成行的无空格标题仍是一整条标题，不硬拆', () => {
  const html = renderSimpleMarkdown('##四、胜负判定（判定顺序必须严格按此执行）')
  assert.equal(html, '<h2>四、胜负判定（判定顺序必须严格按此执行）</h2>')
  // 括号里的「逐条可测」属于标题，不能把「标准」误当正文起点
  assert.equal(renderSimpleMarkdown('##八、验收标准（逐条可测）'), '<h2>八、验收标准（逐条可测）</h2>')
})

test('省略标记空格的列表也按列表渲染', () => {
  const html = renderSimpleMarkdown('-模式 A「双人同屏」：两名玩家轮流落子。\n-模式 B「人机对战」：玩家执 X。')
  assert.match(html, /^<ul><li>模式 A/, '短横线列表正常成块')
  assert.match(html, /<li>模式 B/, '第二项不并进第一段')

  const ordered = renderSimpleMarkdown('1.每局 X固定先手。\n2.每次落子后立即换手。')
  assert.match(ordered, /^<ol><li>每局 X固定先手。<\/li><li>每次落子后立即换手。<\/li><\/ol>$/)
})

test('规范 Markdown 的标题与列表行为不变', () => {
  assert.equal(renderSimpleMarkdown('## 标题'), '<h2>标题</h2>')
  assert.equal(renderSimpleMarkdown('- 一\n- 二'), '<ul><li>一</li><li>二</li></ul>')
  assert.equal(renderSimpleMarkdown('1. 一\n2. 二'), '<ol><li>一</li><li>二</li></ol>')
})

test('日期等非列表行不被误判成有序列表', () => {
  assert.equal(renderSimpleMarkdown('2026.11 版本说明'), '<p>2026.11 版本说明</p>')
  assert.equal(renderSimpleMarkdown('-5℃ 到 -10℃'), '<p>-5℃ 到 -10℃</p>')
})

test('验收标准表仍按表格成块，标题在上方独立一行', () => {
  const html = renderSimpleMarkdown([
    '##八、验收标准（逐条可测）',
    '',
    '|编号 |验收项 |通过条件 |',
    '|---|---|---|',
    '| A1 |先手 |新局首个落子必须是 X |'
  ].join('\n'))
  assert.match(html, /^<h2>八、验收标准（逐条可测）<\/h2>/, '标题独立成行')
  assert.match(html, /<div class="md-table-wrap"><table class="md-table">/, '表仍在标题之后正常渲染')
})
