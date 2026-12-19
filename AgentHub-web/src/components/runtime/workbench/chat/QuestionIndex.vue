<template>
  <!--
    对话区右缘的用户问题索引。所属域：runtime（前端展示）。
    默认只露一列短横线；悬停展开贴边窄列表；点选或移开后收回。
    只有一条用户问题时整列不渲染。
  -->
  <nav
    v-if="questions.length > 1"
    class="question-index"
    :class="{ 'is-open': expanded }"
    aria-label="当前会话的用户问题"
    @mouseenter="onEnter"
    @mouseleave="onLeave"
  >
    <!-- 收起态：一根短横线对应一条用户问题，当前条用主题色 -->
    <ol v-if="!expanded" class="question-ticks">
      <li v-for="item in questions" :key="item.key">
        <span
          class="question-tick"
          :class="{ 'is-active': item.key === activeKey }"
          :title="item.text"
        />
      </li>
    </ol>
    <!-- 展开态：贴右缘的窄列表，不是盖住中间正文的浮层 -->
    <ol v-else class="question-list">
      <li v-for="item in questions" :key="item.key">
        <button
          type="button"
          class="question-item"
          :class="{ 'is-active': item.key === activeKey }"
          :title="item.text"
          @click="onPick(item.key)"
        >
          {{ item.text }}
        </button>
      </li>
    </ol>
  </nav>
</template>

<script setup lang="ts">
/**
 * 工作台对话区右侧用户问题索引。所属域：runtime（前端展示）。
 *
 * <p>职责：按传入的当前会话用户问题画短横线 / 窄列表，并把点选的 key 交给父级去滚对话。
 * 不读会话列表、不改中间对话的展示与默认滚动。
 *
 * <p>交互：悬停展开，不必先点击；点选后立刻收回短横线，鼠标仍停在上面也不马上再展开，
 * 等移开后再允许下一次悬停。
 */
import { ref } from 'vue'
import type { UserQuestionItem } from './questionIndex'

defineProps<{
  /** 当前会话的用户问题，按发生顺序 */
  questions: UserQuestionItem[]
  /** 当前视口对应的问题 key */
  activeKey: string
}>()

const emit = defineEmits<{
  /** 点了某一条：父级把中间对话滚到对应的用户问题 */
  (e: 'select', key: string): void
}>()

/** 是否展开成问题列表 */
const expanded = ref(false)
/**
 * 点选后暂时锁住展开。
 * 定位完成时鼠标往往还在索引上，若不锁会立刻再次展开，看不到「收回短横线」。
 */
const holdCollapsed = ref(false)

/** 鼠标进入：未处于点选锁定时展开列表。 */
function onEnter() {
  if (!holdCollapsed.value) {
    expanded.value = true
  }
}

/** 鼠标离开：收回短横线，并解除点选锁定。 */
function onLeave() {
  expanded.value = false
  holdCollapsed.value = false
}

/**
 * 点选一条问题：通知父级定位，并立刻收回短横线。
 *
 * @param key 用户轮次 key
 */
function onPick(key: string) {
  emit('select', key)
  expanded.value = false
  holdCollapsed.value = true
}
</script>

<style scoped>
.question-index {
  position: absolute;
  top: 12px;
  right: 0;
  bottom: 96px;
  z-index: 4;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  width: 22px;
  overflow: auto;
  pointer-events: auto;
}

.question-index.is-open {
  width: 168px;
}

.question-ticks {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 6px;
  margin: 0;
  padding: 8px 6px 8px 10px;
  list-style: none;
}

.question-tick {
  display: block;
  width: 10px;
  height: 2px;
  border-radius: 1px;
  background: #d1d5db;
}

.question-tick.is-active {
  background: var(--ah-primary, #635bff);
}

.question-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
  width: 100%;
  max-height: 100%;
  margin: 0;
  padding: 8px 8px 8px 10px;
  overflow: auto;
  list-style: none;
  background: transparent;
}

.question-item {
  display: block;
  width: 100%;
  overflow: hidden;
  padding: 4px 0;
  border: 0;
  background: transparent;
  color: var(--ah-text-secondary, #6b7280);
  font: inherit;
  font-size: 12px;
  line-height: 1.4;
  text-align: right;
  text-overflow: ellipsis;
  white-space: nowrap;
  cursor: pointer;
}

.question-item.is-active {
  color: var(--ah-primary, #635bff);
}

.question-item:hover,
.question-item:focus-visible {
  color: var(--ah-text, #1f2937);
}

.question-item.is-active:hover,
.question-item.is-active:focus-visible {
  color: var(--ah-primary, #635bff);
}

.question-item:focus-visible {
  outline: 2px solid var(--ah-primary, #635bff);
  outline-offset: 2px;
}
</style>
