/**
 * 工具调用行容器标记的单测（node:test，无浏览器）。所属域：runtime（前端投影）。
 *
 * 覆盖四件事：
 * 1) 容器调用带【容器】，目录隔离不带；
 * 2) 旧数据没有字段/标记时不臆补；
 * 3) 同名工具中途降级：已完成的容器调用保留，后续目录调用不并进容器那条；
 * 4) 工作流节点工具行与方案卡同一口径。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readSandboxMarker } from '../src/components/runtime/sandboxMarker.ts'
import {
  aggregateToolPills,
  toolSandboxTag
} from '../src/components/runtime/workbench/workbenchToolPill.ts'
import type { ToolStepLike } from '../src/components/runtime/workbench/workbenchToolPill.ts'
import {
  aggregateWorkflowToolPills,
  workflowNodeToolLabel
} from '../src/components/runtime/workbench/workbenchWorkflowNode.ts'

/** 造一条已完成的工具调用 + 结果。 */
function call(name: string, result: string, sandbox?: 'container'): ToolStepLike[] {
  return [
    {
      type: 'tool_call',
      title: `调用工具 ${name}`,
      text: '',
      state: 'done',
      ...(sandbox ? { sandbox } : {})
    },
    { type: 'tool_result', title: '工具结果', text: result }
  ]
}

test('readSandboxMarker 剔除标记并给出容器标记', () => {
  const scan = readSandboxMarker('[SANDBOX_CONTAINER]正文')
  assert.equal(scan.container, true)
  assert.equal(scan.text, '正文')
  const legacy = readSandboxMarker('旧会话正文')
  assert.equal(legacy.container, false)
  assert.equal(legacy.text, '旧会话正文')
})

test('容器调用胶囊带 sandbox，目录隔离与旧数据都不带', () => {
  const container = aggregateToolPills('card', call('workspaceWriteFile', 'ok', 'container'))
  assert.equal(container.length, 1)
  assert.equal(container[0].sandbox, 'container')
  assert.equal(toolSandboxTag(container[0].sandbox), ' 【容器】')

  const directory = aggregateToolPills('card', call('workspaceWriteFile', 'ok'))
  assert.equal(directory.length, 1)
  assert.equal(directory[0].sandbox, undefined)
  assert.equal(toolSandboxTag(directory[0].sandbox), '')
})

test('旧投影只在结果正文里带标记时也能识别，且详情不露出机械字符', () => {
  const pills = aggregateToolPills('card', call('workspaceReadFile', '[SANDBOX_CONTAINER]文件内容'))
  assert.equal(pills.length, 1)
  assert.equal(pills[0].sandbox, 'container')
  assert.equal(pills[0].detail.includes('SANDBOX_CONTAINER'), false)
  assert.equal(pills[0].detail.includes('文件内容'), true)
})

test('同名工具中途降级：容器与目录拆成两条，已完成容器调用保留标记', () => {
  const steps: ToolStepLike[] = [
    ...call('workspaceWriteFile', '第一次容器写入', 'container'),
    ...call('workspaceWriteFile', '降级后目录写入')
  ]
  const pills = aggregateToolPills('card', steps)
  assert.equal(pills.length, 2, '同名但后端不同，不能合成一条')
  assert.equal(pills[0].sandbox, 'container')
  assert.equal(pills[0].total, 1)
  assert.equal(pills[1].sandbox, undefined)
  assert.equal(pills[1].total, 1)
})

test('工作流节点工具行：容器调用句尾带【容器】，目录与旧数据不带', () => {
  const container = aggregateWorkflowToolPills([
    { name: 'workspaceReadFile', content: '[SANDBOX_CONTAINER]内容', state: 'done' }
  ])
  assert.equal(workflowNodeToolLabel(container[0], 'SUCCESS', '工作区读取'), '已调用【工作区读取】 【容器】')

  const directory = aggregateWorkflowToolPills([
    { name: 'workspaceReadFile', content: '内容', state: 'done' }
  ])
  assert.equal(workflowNodeToolLabel(directory[0], 'SUCCESS', '工作区读取'), '已调用【工作区读取】')

  const legacy = aggregateWorkflowToolPills([
    { name: 'workspaceReadFile', content: '旧回放内容', state: 'done' }
  ])
  assert.equal(workflowNodeToolLabel(legacy[0], 'SUCCESS', '工作区读取'), '已调用【工作区读取】')
})

test('工作流同名工具中途降级同样拆两条，容器那条保留标记', () => {
  const pills = aggregateWorkflowToolPills([
    { name: 'workspaceWriteFile', content: '[SANDBOX_CONTAINER]容器写', state: 'done' },
    { name: 'workspaceWriteFile', content: '目录写', state: 'done' }
  ])
  assert.equal(pills.length, 2)
  assert.equal(pills[0].sandbox, 'container')
  assert.equal(workflowNodeToolLabel(pills[0], 'SUCCESS', '工作区写入'), '已调用【工作区写入】 【容器】')
  assert.equal(pills[1].sandbox, undefined)
  assert.equal(workflowNodeToolLabel(pills[1], 'SUCCESS', '工作区写入'), '已调用【工作区写入】')
})
