<script setup lang="ts">
import { computed, ref } from 'vue'
import { CircleAlert, FilePlus2, RefreshCw, Save } from '@lucide/vue'
import Panel from './Panel.vue'
import ChannelIcon from './ChannelIcon.vue'
import RecipientGroups from './RecipientGroups.vue'
import { canCreate, type Actor } from './actors'
import { beginDraftRequest, finishDraftRequest } from './pendingDraft'
import { ApiError, canEditDraft, channels, recipientStats, rejectionReason, request, type Channel, type Task, type Template } from './relay'

const props = defineProps<{
  templates: Template[], initialId: string, initialChannel: Channel | 'ALL',
  actor: Actor, draft?: Task, previousVersion?: Task, loading: boolean, loadError: string
}>()
const emit = defineEmits<{ created: [task: Task], edited: [task: Task], close: [], conflict: [] }>()
// Keep the opening version and template snapshot even when a conflict refreshes the list.
const original = props.draft
const title = ref(original?.title ?? '')
const titleCount = computed(() => Array.from(title.value.trim()).length)
const templateId = ref(original?.templateId || props.initialId || props.templates.find(t => t.channel === props.initialChannel)?.id || props.templates[0]?.id || '')
const choices = computed(() => {
  if (!original) return props.templates
  const items = [...props.templates]
  const index = items.findIndex(t => t.id === original.templateId)
  const snapshot = {
    id: original.templateId, name: items[index]?.name || original.templateId,
    channel: original.channel, content: original.content,
  }
  if (index < 0) items.unshift(snapshot)
  else items[index] = snapshot
  return items
})
const selected = computed(() => choices.value.find(t => t.id === templateId.value))
const recipients = ref(original?.receipts.map(r => r.recipient).join(', ') ?? '')
const entries = computed(() => recipients.value.split(/[\s,，、;；]+/).filter(Boolean))
const stats = computed(() => recipientStats(entries.value))
const unique = computed(() => stats.value.unique.length)
const blocked = computed(() => stats.value.blocked)
const problem = computed(() => stats.value.problem)
const managingGroup = ref(false)
const busy = ref(false)
const stale = ref(false)
const error = ref('')
async function submit() {
  const actor = props.actor
  if (busy.value || managingGroup.value || stale.value || !canCreate(actor) || (original && !canEditDraft(original, actor))) return
  error.value = ''
  if (!title.value.trim()) { error.value = '请填写任务名称。'; return }
  if (titleCount.value > 60) { error.value = '任务名称最多 60 个字符。'; return }
  if (!selected.value) { error.value = '请选择消息模板。'; return }
  if (!entries.value.length) { error.value = '请添加至少一位收件人。'; return }
  if (problem.value) return
  busy.value = true
  const body = { title: title.value.trim(), templateId: templateId.value, recipients: entries.value }
  let pending: Awaited<ReturnType<typeof beginDraftRequest>> | undefined
  try {
    if (original) {
      const task = await request<Task>('tasks/' + encodeURIComponent(original.id) + '/edit', {
        actor, body: { ...body, version: original.version },
      })
      emit('edited', task)
      return
    }
    pending = await beginDraftRequest(actor, body)
    const task = await request<Task>('tasks', { actor, body, key: pending.key })
    if (!task?.id) throw new ApiError('未收到有效的任务编号。', 0)
    finishDraftRequest(pending)
    emit('created', task)
  } catch (e) {
    error.value = (e as Error).message
    if (pending) {
      if (e instanceof ApiError && (e.status === 400 || e.status === 403 || e.status === 409)) {
        finishDraftRequest(pending)
      } else {
        error.value = '创建结果未确认，请保持内容不变，点击「创建草稿」重试。' +
          (pending.persisted ? '本标签页刷新后，使用相同身份和内容重试可复用原请求。' : '浏览器无法暂存请求，请勿刷新页面。')
      }
    }
    if (e instanceof ApiError && e.status === 409) {
      if (original) {
        stale.value = true
        error.value += ' 本次输入已保留在表单中，请返回核对最新任务后再编辑。'
      }
      emit('conflict')
    }
  } finally { busy.value = false }
}
</script>

<template>
  <Panel :title="original ? '编辑草稿' : '新建任务'" :busy="busy || managingGroup || (stale && loading)" @close="emit('close')">
    <form id="new-task" @submit.prevent="submit">
      <div v-if="original?.revisionOf" class="rejection-note">
        <strong>上一版驳回原因</strong>
        <p>{{ rejectionReason(previousVersion) }}</p>
      </div>
      <fieldset :disabled="busy || managingGroup">
        <label for="title">任务名称 <small>{{ titleCount }} / 60</small></label>
        <input id="title" v-model="title" placeholder="输入便于识别的名称" required autofocus/>
        <label for="template">消息模板</label>
        <select id="template" v-model="templateId" required>
          <option v-for="item in choices" :key="item.id" :value="item.id">{{ channels[item.channel].name }} · {{ item.name }}</option>
        </select>
        <div class="preview" v-if="selected">
          <div class="line"><ChannelIcon :channel="selected.channel"/>{{ channels[selected.channel].name }}预览</div>
          <p>{{ selected.content }}</p>
        </div>
        <label for="recipients">虚拟收件人
          <button type="button" class="text-btn" :disabled="!!recipients.trim()" @click="recipients = 'demo-001, demo-002, demo-010, demo-013, demo-025'">填入示例</button>
        </label>
        <textarea id="recipients" v-model="recipients" placeholder="demo-001, demo-002" rows="4" required spellcheck="false"></textarea>
        <p class="hint">可用编号 demo-001 至 demo-999，用逗号、空格或换行分隔。每次最多 100 项，自动去重。</p>
        <p v-if="problem" class="invalid" role="alert">{{ problem }}</p>
        <p v-else-if="entries.length" class="summary">
          共 {{ unique }} 位收件人<span v-if="unique < entries.length">，已合并 {{ entries.length - unique }} 项重复编号</span><span v-if="blocked">，其中 {{ blocked }} 位将被拦截</span>
        </p>
      </fieldset>
    </form>
    <RecipientGroups v-if="canCreate(actor)" :actor="actor" :entries="entries" :disabled="busy || stale" @lock="managingGroup = $event"
      @append="recipients = $event.join(', '); error = ''"/>
    <template #footer>
      <div v-if="error" class="notice error" role="alert"><CircleAlert/>{{ error }}</div>
      <template v-if="stale && loadError">
        <div class="notice error" role="alert"><CircleAlert/>{{ loadError }}</div>
        <button type="button" class="btn" :disabled="loading" @click="emit('conflict')">重试刷新</button>
      </template>
      <button v-else type="button" class="btn" :disabled="busy || managingGroup || (stale && loading)" @click="emit('close')">
        {{ stale ? '返回核对最新任务' : '取消' }}
      </button>
      <button type="submit" form="new-task" class="btn primary" :disabled="busy || managingGroup || stale || !!problem">
        <RefreshCw v-if="busy" class="spin"/><Save v-else-if="original"/><FilePlus2 v-else/>
        {{ original ? '保存修改' : '创建草稿' }}
      </button>
    </template>
  </Panel>
</template>
