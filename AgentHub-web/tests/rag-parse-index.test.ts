/**
 * RAG 解析文本按需索引单测。所属域：rag。
 *
 * 锁三件事：
 * 1) 懒索引的归一化文本与完整扫描一致；
 * 2) 按需补齐的原文下标与全量 map 一致，含行首 Markdown 记号与空白折叠；
 * 3) 只取前缀下标时，末位不能被误写成原文长度。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { createLazyParseIndex, normalizeWithIndex } from '../src/composables/ragParseIndex.ts'

const SAMPLE = '# 标题\n\n第一段  正文\n- 列表项\n2. 第二项\n结尾'

test('懒索引归一化文本与全量扫描一致', () => {
  const full = normalizeWithIndex(SAMPLE)
  const lazy = createLazyParseIndex(SAMPLE)
  assert.equal(lazy.text(), full.text)
})

test('按需原文下标与全量 map 一致', () => {
  const full = normalizeWithIndex(SAMPLE)
  const lazy = createLazyParseIndex(SAMPLE)
  for (let i = 0; i <= full.text.length; i++) {
    assert.equal(lazy.originAt(i), full.map[i], `下标 ${i}`)
  }
})

test('先取前缀再取末尾时，末位仍是原文长度', () => {
  const full = normalizeWithIndex(SAMPLE)
  const lazy = createLazyParseIndex(SAMPLE)
  assert.equal(lazy.originAt(0), full.map[0])
  assert.equal(lazy.originAt(3), full.map[3])
  assert.equal(lazy.originAt(full.text.length), SAMPLE.length)
})
