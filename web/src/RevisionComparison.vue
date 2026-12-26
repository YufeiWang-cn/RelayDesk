<script setup lang="ts">
import { computed } from 'vue'
import { channels, type Task, type Template } from './relay'

const props = defineProps<{ before: Task, after: Task, templates: Template[] }>()
const versions = computed(() => [
  { id: 'before', label: '上一版', task: props.before },
  { id: 'after', label: '修订版', task: props.after },
])
const changes = computed(() => {
  const { before, after } = props
  const oldList = before.receipts.map(r => r.recipient)
  const newList = after.receipts.map(r => r.recipient)
  const oldIds = new Set(oldList)
  const newIds = new Set(newList)
  const commonBefore = oldList.filter(id => newIds.has(id))
  const commonAfter = newList.filter(id => oldIds.has(id))
  return {
    title: before.title !== after.title,
    channel: before.channel !== after.channel,
    template: before.templateId !== after.templateId || (before.templateVersion ?? 1) !== (after.templateVersion ?? 1),
    content: before.content !== after.content,
    added: newList.filter(id => !oldIds.has(id)),
    removed: oldList.filter(id => !newIds.has(id)),
    reordered: commonBefore.some((id, i) => commonAfter[i] !== id),
    common: commonBefore.length,
  }
})
function templateName(id: string) {
  return props.templates.find(t => t.id === id)?.name || id
}
</script>

<template>
  <section class="revision-comparison" aria-label="修订前后差异">
    <article v-for="version in versions" :key="version.id" :class="version.id">
      <h3>{{ version.label }}</h3>
      <strong :class="{ changed: changes.title }">{{ version.task.title }}</strong>
      <div class="metadata">
        <span :class="{ changed: changes.channel }">{{ channels[version.task.channel].name }}</span>
        <span :class="{ changed: changes.template }">
          {{ templateName(version.task.templateId) }} V{{ version.task.templateVersion ?? 1 }}
        </span>
      </div>
      <p :class="[version.id + '-content', { changed: changes.content }]">{{ version.task.content }}</p>
    </article>
    <div class="members-diff">
      <h3>收件人变化 <span>{{ before.receipts.length }} 人 → {{ after.receipts.length }} 人</span></h3>
      <p class="added-recipients"><b>新增 {{ changes.added.length }} 人</b>{{ changes.added.join('、') }}</p>
      <p class="removed-recipients"><b>移除 {{ changes.removed.length }} 人</b>{{ changes.removed.join('、') }}</p>
      <p class="recipient-order">
        {{ changes.common ? '共同收件人的顺序' + (changes.reordered ? '已调整' : '未变') : '没有共同收件人，无法比较顺序。' }}
      </p>
      <details>
        <summary>查看两版完整名单</summary>
        <p v-for="version in versions" :key="version.id">
          <b>{{ version.label }}</b>{{ version.task.receipts.map(r => r.recipient).join(' → ') }}
        </p>
      </details>
    </div>
  </section>
</template>

<style scoped>
.revision-comparison {
  padding-top: 16px;
  color: #47546b;
  font-size: 13px;
  display: grid;
  gap: 12px;
  overflow-wrap: anywhere;
}
article, .members-diff { border: 1px solid var(--line); padding: 14px; border-radius: 10px; min-width: 0 }
article.before { background: #f8f9fc }
article.after { border-color: #dce0fa }
h3 { font-size: 13px; font-weight: 580; color: #66748c; margin-bottom: 8px }
.after h3, .after .changed { color: #4147bf }
article strong { display: block; color: var(--ink); font-size: 14px }
.metadata { display: flex; flex-wrap: wrap; gap: 6px 12px; color: var(--sub); margin-top: 6px; font-size: 12px }
article p { margin-top: 9px; white-space: pre-wrap }
.members-diff h3 { display: flex; justify-content: space-between; color: var(--ink) }
.members-diff h3 span { color: var(--sub); font-weight: 450 }
.members-diff p { margin-top: 6px; max-height: 120px; overflow-y: auto }
b { font-weight: 550; margin-right: 8px }
.added-recipients b { color: #087958 }
.removed-recipients b { color: #b83c50 }
.recipient-order { font-size: 12px; color: var(--sub) }
summary { color: var(--accent); cursor: pointer; margin-top: 9px; line-height: 2 }
</style>
