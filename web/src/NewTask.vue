<script setup lang="ts">
import { computed, ref } from 'vue'
import { CircleAlert, FilePlus2, RefreshCw } from '@lucide/vue'
import Panel from './Panel.vue'
import ChannelIcon from './ChannelIcon.vue'
import { ApiError, channels, request, type Channel, type Task, type Template } from './relay'

const props = defineProps<{ templates: Template[], initialId: string, initialChannel: Channel | 'ALL' }>()
const emit = defineEmits<{ created: [task: Task], close: [], conflict: [] }>()
const title = ref('')
const titleCount = computed(() => Array.from(title.value.trim()).length)
const templateId = ref(props.initialId || props.templates.find(t => t.channel === props.initialChannel)?.id || props.templates[0]?.id || '')
const selected = computed(() => props.templates.find(t => t.id === templateId.value))
const recipients = ref('')
const entries = computed(() => recipients.value.split(/[\s,，、;；]+/).filter(Boolean))
const invalid = computed(() => entries.value.filter(r => !/^demo-(?!000)\d{3}$/.test(r)))
const unique = computed(() => new Set(entries.value).size)
const blocked = computed(() => new Set(entries.value.filter(r => r === 'demo-013' || r === 'demo-099')).size)
const problem = computed(() => {
  if (entries.value.length > 100) return '最多可输入 100 项，请减少收件人数量。'
  if (invalid.value.length) return '有 ' + invalid.value.length + ' 项编号无效，请使用 demo-001 至 demo-999。'
  if (blocked.value && blocked.value === unique.value) return '所有收件人均会被拦截，请添加其他虚拟编号。'
  return ''
})
const busy = ref(false)
const error = ref('')
let previousPayload = ''
let key = ''
async function create() {
  if (busy.value) return
  error.value = ''
  if (!title.value.trim()) { error.value = '请填写任务名称。'; return }
  if (titleCount.value > 60) { error.value = '任务名称最多 60 个字符。'; return }
  if (!selected.value) { error.value = '请选择消息模板。'; return }
  if (!entries.value.length) { error.value = '请添加至少一位收件人。'; return }
  if (problem.value) return
  busy.value = true
  const body = { title: title.value.trim(), templateId: templateId.value, recipients: entries.value }
  try {
    const payload = JSON.stringify(body)
    if (previousPayload !== payload) {
      key = crypto.randomUUID()
      previousPayload = payload
    }
    const task = await request<Task>('tasks', body, key)
    emit('created', task)
  } catch (e) {
    error.value = (e as Error).message
    if (e instanceof ApiError && e.status === 409) {
      previousPayload = ''
      emit('conflict')
    }
  } finally { busy.value = false }
}
</script>

<template>
  <Panel title="新建任务" :busy="busy" @close="emit('close')">
    <form id="new-task" @submit.prevent="create">
      <fieldset :disabled="busy">
        <label for="title">任务名称 <small>{{ titleCount }} / 60</small></label>
        <input id="title" v-model="title" placeholder="输入便于识别的名称" required autofocus/>
        <label for="template">消息模板</label>
        <select id="template" v-model="templateId" required>
          <option v-for="item in templates" :key="item.id" :value="item.id">{{ channels[item.channel].name }} · {{ item.name }}</option>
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
    <template #footer>
      <div v-if="error" class="notice error" role="alert"><CircleAlert/>{{ error }}</div>
      <button type="button" class="btn" :disabled="busy" @click="emit('close')">取消</button>
      <button type="submit" form="new-task" class="btn primary" :disabled="busy || !!problem">
        <RefreshCw v-if="busy" class="spin"/><FilePlus2 v-else/>创建草稿
      </button>
    </template>
  </Panel>
</template>
