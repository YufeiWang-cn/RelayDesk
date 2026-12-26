<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ArrowRight, CircleAlert, CircleCheck, Clock, Pencil, RefreshCw, RotateCcw } from '@lucide/vue'
import ChannelIcon from './ChannelIcon.vue'
import Panel from './Panel.vue'
import ReceiptExport from './ReceiptExport.vue'
import {
  actionLabels, ApiError, canEditDraft, channels, eventLabels, localTime, receiptLabels, rejectionReason, request, stages,
  type Action, type ReceiptStatus, type Stage, type Task, type Template,
} from './relay'

const props = defineProps<{
  task: Task, sourceTask?: Task, retryTask?: Task, templates: Template[], loading: boolean, loadError: string
  previousVersion?: Task, revisionTask?: Task
}>()
const emit = defineEmits<{ changed: [task: Task], created: [task: Task], open: [id: string], edit: [], close: [], conflict: [] }>()
type Operation = Action | 'RETRY_DRAFT' | 'REVISION'
const nextStep: Partial<Record<Stage, Action>> = {
  DRAFT: 'SUBMIT', PENDING: 'APPROVE', REVIEW: 'CONFIRM', APPROVED: 'DISPATCH', SCHEDULED: 'UNSCHEDULE',
}
const primary = computed(() => nextStep[props.task.status])
const currentTemplate = computed(() => props.templates.find(t => t.id === props.task.templateId))
const canReject = computed(() => props.task.status === 'PENDING' || props.task.status === 'REVIEW')
const filter = ref<ReceiptStatus | 'ALL'>('ALL')
const receipts = computed(() => props.task.receipts.filter(r => filter.value === 'ALL' || r.status === filter.value))
const waiting = computed(() => props.task.receipts.filter(r => r.status === 'WAITING').length)
const blocked = computed(() => props.task.receipts.filter(r => r.status === 'BLOCKED').length)
const failed = computed(() => props.task.receipts.filter(r => r.status === 'FAILED').length)
const canRetry = computed(() => props.task.status === 'COMPLETED' && !props.task.sourceTaskId &&
  !props.retryTask && failed.value > 0)
const canRevise = computed(() => props.task.status === 'REJECTED' && !props.task.sourceTaskId && !props.revisionTask)
const events = computed(() => [...props.task.events].sort((a, b) => Date.parse(a.at) - Date.parse(b.at)))
const tab = ref<'events' | 'receipts'>(props.task.status === 'COMPLETED' ? 'receipts' : 'events')
const busy = ref(false)
const confirm = ref<Operation | null>(null)
defineExpose({ hasPendingAction: computed(() => busy.value || !!confirm.value) })
const scheduleInput = ref('')
const scheduleIso = computed(() => {
  const value = scheduleInput.value
  const date = new Date(value)
  if (!Number.isFinite(date.getTime())) return ''
  const iso = date.toISOString()
  // Reject nonexistent local times during the daylight-saving transition.
  const normalized = value.length === 16 ? value + ':00' : value
  return localTime(iso, true).replace(' ', 'T') === normalized ? iso : ''
})
const note = ref('')
const noteCount = computed(() => Array.from(note.value.trim()).length)
const error = ref('')
const success = ref('')
const stale = ref(false)
watch(() => props.task, (task, previous) => {
  confirm.value = null
  note.value = ''
  if (previous.status === 'SCHEDULED' && task.status === 'COMPLETED') {
    success.value = '定时模拟发送已完成，可查看投递回执。'
    tab.value = 'receipts'
  } else {
    filter.value = 'ALL'
  }
  stale.value = false
})
function promptFor(action: Operation) {
  success.value = ''
  error.value = ''
  if (action === 'SCHEDULE') {
    const suggested = new Date(Date.now() + 5 * 60_000)
    scheduleInput.value = localTime(suggested.toISOString(), true).replace(' ', 'T')
  }
  confirm.value = action
}
async function run(action: Operation) {
  if (busy.value || props.loading || stale.value) return
  error.value = ''
  success.value = ''
  if (action === 'REJECT' && !note.value.trim()) { error.value = '请填写驳回意见。'; return }
  if (action === 'REJECT' && noteCount.value > 200) { error.value = '驳回意见最多 200 个字符。'; return }
  if (action === 'SCHEDULE' && (!scheduleIso.value || Date.parse(scheduleIso.value) <= Date.now())) {
    error.value = '请选择有效的未来时间。'
    return
  }
  busy.value = true
  try {
    const path = 'tasks/' + encodeURIComponent(props.task.id)
    if (action === 'RETRY_DRAFT' || action === 'REVISION') {
      const revision = action === 'REVISION'
      if (!(revision ? canRevise.value : canRetry.value)) return
      const draft = await request<Task>(path + (revision ? '/revision' : '/retry-draft'), { version: props.task.version })
      emit('created', draft)
      return
    }
    const version = props.task.version
    const task = action === 'SCHEDULE'
      ? await request<Task>(path + '/schedule', { version, scheduledAt: scheduleIso.value })
      : await request<Task>(path + '/actions', { version, action, ...(action === 'REJECT' ? { note: note.value.trim() } : {}) })
    success.value = eventLabels[action] + '，当前状态为「' + stages[task.status] + '」。'
    tab.value = task.status === 'COMPLETED' ? 'receipts' : 'events'
    emit('changed', task)
  } catch (e) {
    error.value = (e as Error).message
    if (e instanceof ApiError && e.status === 409) {
      stale.value = true
      confirm.value = null
      error.value += ' 请核对最新状态。'
      emit('conflict')
    }
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <Panel title="任务详情" :busy="busy" @close="emit('close')">
    <div class="detail">
      <div class="detail-title">
        <h2>{{ task.title }}</h2>
        <span :class="['badge',task.status]">{{ stages[task.status] }}</span>
      </div>
      <p class="task-id">{{ task.id }}</p>
      <div v-if="task.status === 'SCHEDULED' && task.scheduledAt" class="schedule-info">
        <Clock :size="17"/>
        <div>计划发送时间（本机）<time :datetime="task.scheduledAt">{{ localTime(task.scheduledAt, true) }}</time></div>
      </div>
      <div v-if="task.sourceTaskId" class="task-source">
        <span :title="sourceTask?.title">来源任务 · {{ sourceTask?.title || task.sourceTaskId }}</span>
        <button v-if="sourceTask" class="text-btn" :disabled="busy || loading" @click="emit('open', sourceTask.id)">
          查看原任务 <ArrowRight :size="14"/>
        </button>
      </div>
      <template v-else-if="task.revisionOf">
        <div class="task-source">
          <span :title="previousVersion?.title">上一版 · {{ task.revisionOf }}</span>
          <button v-if="previousVersion" class="text-btn" :disabled="busy || loading" @click="emit('open', previousVersion.id)">
            查看上一版 <ArrowRight :size="14"/>
          </button>
        </div>
        <div class="rejection-note">
          <strong>上一版驳回原因</strong>
          <p>{{ rejectionReason(previousVersion) }}</p>
        </div>
      </template>
      <div class="preview">
        <div class="line">
          <ChannelIcon :channel="task.channel"/>{{ channels[task.channel].name }} · {{ currentTemplate?.name || task.templateId }}
        </div>
        <p>{{ task.content }}</p>
      </div>
      <div class="tabs">
        <button :class="{ selected: tab === 'events' }" @click="tab = 'events'">操作记录</button>
        <button :class="{ selected: tab === 'receipts' }" @click="tab = 'receipts'">收件人与回执（{{ task.receipts.length }}）</button>
      </div>
      <ol v-if="tab === 'events'" class="timeline">
        <li v-for="(event, i) in events" :key="i">
          <strong>{{ eventLabels[event.action] || event.action }}</strong>
          <time :datetime="event.at">{{ localTime(event.at, true) }}</time>
          <p v-if="event.action === 'SCHEDULE' && event.note">计划于 {{ localTime(event.note, true) }}（本机时间）模拟发送。</p>
          <p v-else-if="event.note">{{ event.note }}</p>
        </li>
      </ol>
      <section v-else class="receipts">
        <div class="receipt-filters">
          <button :class="{ sel: filter === 'ALL' }" @click="filter = 'ALL'">全部 {{ task.receipts.length }}</button>
          <button v-for="(label, name) in receiptLabels" :key="name" :class="{ sel: filter === name }" @click="filter = name">
            {{ label }} {{ task.receipts.filter(r => r.status === name).length }}
          </button>
        </div>
        <ReceiptExport v-if="task.status === 'COMPLETED'" :task-id="task.id" :status="filter"
          :count="receipts.length" :loading="loading || busy"/>
        <p v-if="!receipts.length" class="hint">当前没有此类回执。</p>
        <div class="receipt" v-for="r in receipts" :key="r.recipient">
          <code>{{ r.recipient }}</code>
          <span :class="['badge',r.status]">{{ receiptLabels[r.status] }}</span>
        </div>
      </section>
    </div>
    <template #footer>
      <div v-if="error || (stale && loadError)" class="notice error" role="alert">
        <CircleAlert/>{{ (stale && loadError) || error }}
        <button v-if="stale && !loading" class="text-btn" @click="emit('conflict')">重试刷新</button>
      </div>
      <div v-if="success" class="notice success" role="status"><CircleCheck/>{{ success }}</div>
      <template v-if="confirm">
        <div class="confirm">
          <template v-if="confirm === 'REJECT'">
            <label for="reason">驳回意见 <small>{{ noteCount }} / 200</small></label>
            <textarea v-model="note" :disabled="busy" id="reason" placeholder="请说明驳回原因" rows="3"></textarea>
          </template>
          <p v-else-if="confirm === 'DISPATCH'">确认向 {{ waiting }} 位虚拟收件人模拟投递？已拦截 {{ blocked }} 位，不会发送真实消息。</p>
          <template v-else-if="confirm === 'SCHEDULE'">
            <label for="schedule-at">发送时间（本机时间）</label>
            <input id="schedule-at" v-model="scheduleInput" type="datetime-local" step="1" :disabled="busy" @input="error = ''"/>
            <p class="hint" aria-live="polite">
              {{ scheduleIso ? '计划于 ' + localTime(scheduleIso, true) + ' 向 ' + waiting + ' 位虚拟收件人模拟投递。' : '请选择有效的本机日期和时间。' }}
            </p>
          </template>
          <p v-else-if="confirm === 'UNSCHEDULE'">确认撤销定时？任务将回到「待发送」，可重新排期或手动模拟发送。</p>
          <p v-else-if="confirm === 'RETRY_DRAFT'">仅为 {{ failed }} 位失败收件人创建新草稿，需要重新审核，不会直接投递。</p>
          <template v-else-if="confirm === 'REVISION'">
            <p>创建修订草稿会保留原任务和驳回记录。新草稿可编辑，需重新审核。</p>
            <div class="rejection-note">
              <strong>本版驳回原因</strong>
              <p>{{ rejectionReason(task) }}</p>
            </div>
          </template>
          <p v-else>确认取消该任务？已取消的任务无法再次提交。</p>
        </div>
        <button class="btn" :disabled="busy" @click="confirm = null; error = ''">返回</button>
        <button v-if="confirm === 'RETRY_DRAFT'" class="btn primary" :disabled="busy || loading || !canRetry" @click="run('RETRY_DRAFT')">
          <RefreshCw v-if="busy" class="spin"/>创建重试草稿
        </button>
        <button v-else-if="confirm === 'REVISION'" class="btn primary" :disabled="busy || loading || !canRevise" @click="run('REVISION')">
          <RefreshCw v-if="busy" class="spin"/>创建修订草稿
        </button>
        <button v-else class="btn" :class="confirm === 'CANCEL' || confirm === 'REJECT' ? 'danger' : 'primary'" :disabled="busy || loading" @click="run(confirm)">
          <RefreshCw v-if="busy" class="spin"/>确认{{ actionLabels[confirm] }}
        </button>
      </template>
      <template v-else-if="primary && !stale">
        <button class="text-btn cancel-task" :disabled="busy || loading" @click="promptFor('CANCEL')">取消任务</button>
        <button v-if="canEditDraft(task)" class="btn edit-task" :disabled="busy || loading" @click="emit('edit')">
          <Pencil/>编辑草稿
        </button>
        <button v-if="canReject" class="btn danger-outline" :disabled="busy || loading" @click="promptFor('REJECT')">驳回</button>
        <button v-if="task.status === 'APPROVED'" class="btn schedule-btn" :disabled="busy || loading" @click="promptFor('SCHEDULE')">
          <Clock/>定时发送
        </button>
        <button class="btn primary" :disabled="busy || loading" @click="primary === 'DISPATCH' || primary === 'UNSCHEDULE' ? promptFor(primary) : run(primary)">
          <RefreshCw v-if="busy" class="spin"/>{{ actionLabels[primary] }}
        </button>
      </template>
      <template v-else>
        <button class="btn" @click="emit('close')">关闭</button>
        <button v-if="retryTask && !task.sourceTaskId" class="btn primary" :disabled="loading" @click="emit('open', retryTask.id)">
          查看重试任务 <ArrowRight/>
        </button>
        <button v-else-if="canRetry && !stale" class="btn primary" :disabled="loading" @click="promptFor('RETRY_DRAFT')">
          <RotateCcw/>重试失败项
        </button>
        <button v-else-if="revisionTask && task.status === 'REJECTED' && !task.sourceTaskId" class="btn primary" :disabled="loading" @click="emit('open', revisionTask.id)">
          查看修订任务 <ArrowRight/>
        </button>
        <button v-else-if="canRevise && !stale" class="btn primary" :disabled="loading" @click="promptFor('REVISION')">
          <Pencil/>修订草稿
        </button>
      </template>
    </template>
  </Panel>
</template>
