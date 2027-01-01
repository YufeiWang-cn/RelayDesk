<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ArrowRight, ChevronLeft, ChevronRight, CircleAlert, CircleCheck, Clock, Pencil, RefreshCw, RotateCcw } from '@lucide/vue'
import ChannelIcon from './ChannelIcon.vue'
import ActorPicker from './ActorPicker.vue'
import { labels, t } from './i18n'
import { noticeText, useTaskNotice, type Notice } from './taskNotice'
import { actorNames, taskAccess, type Actor } from './actors'
import { applications, canRequestAgain, generation, isSuccessor } from './attempts'
import { findApplication, type Application, type DerivedWrite } from './unverified'
import { contentDate, delayLimit, expiresAt, policySummary, scheduleWindow } from './deliveryPolicy'
import { localInput, localScheduleChoices, offsetSuffix, utcOffset } from './localSchedule'
import Panel from './Panel.vue'
import type { FamilyRead } from './workbench'
import ReceiptExport from './ReceiptExport.vue'
import DeliveryReceipt from './DeliveryReceipt.vue'
import RevisionComparison from './RevisionComparison.vue'
import {
  actionLabels, ApiError, canEditDraft, channels, eventLabels, hasVisibleText, localTime, needsDeadline, receiptLabels, rejectionReason, request, stages, validRetryRecipients, validSnapshot,
  eventNote, taskContent, taskTitle, templateName,
  type Action, type ReceiptStatus, type Stage, type Task, type Template,
} from './relay'

const props = defineProps<{
  externalUpdate: boolean, remote: boolean, linkError?: string, storageUnavailable: boolean, pendingSince?: number
  readFamily: (id: string, version: number) => Promise<FamilyRead>
  pendingApplication?: Application
  task: Task, sourceTask?: Task, retryTask?: Task, templates: Template[], loading: boolean, loadError: string
  previousVersion?: Task, revisionTask?: Task, attempts: Task[], unverified: boolean
}>()
const emit = defineEmits<{
  changed: [task: Task], created: [task: Task, family?: FamilyRead], open: [id: string], uncertain: [task: Task],
  writing: [task?: Task, action?: boolean | DerivedWrite], retryLink: [], applicationSaved: [task: Task],
  checkedApplication: [id: string, family: FamilyRead],
  edit: [], close: [], conflict: [],
}>()
type Operation = Action | DerivedWrite
const confirmations = labels<Action>({
  SUBMIT: '确认提交初审', APPROVE: '确认初审通过', CONFIRM: '确认复核通过',
  DISPATCH: '确认模拟发送', SCHEDULE: '确认定时发送', UNSCHEDULE: '确认撤销定时',
  RELEASE: '确认恢复待发送', REJECT: '确认驳回', CANCEL: '确认取消任务',
})
const actor = defineModel<Actor>('actor', { required: true })
const access = computed(() => taskAccess(props.task, actor.value))
const missingDeadline = computed(() => needsDeadline(props.task))
const expires = computed(() => expiresAt(props.task))
const delayEnds = computed(() => delayLimit(props.task))
// Keep several scheduler scans before the UTC deadline. Manual choices retain the full legal window.
const scanMargin = 30_000
const lastSuggestion = computed(() => expires.value - scanMargin)
const now = ref(Date.now())
let boundaryTimer: number | undefined
// Recheck on interaction as well as at the boundary, in case the tab slept through a timer.
function syncClock() {
  window.clearTimeout(boundaryTimer)
  now.value = Date.now()
  const next = Math.min(...[lastSuggestion.value, expires.value, delayEnds.value + 1]
    .filter(t => t > now.value))
  if (Number.isFinite(next)) boundaryTimer = window.setTimeout(syncClock, Math.min(next - now.value, 86_400_000))
}
watch(() => props.task, syncClock, { immediate: true })
document.addEventListener('visibilitychange', syncClock)
onBeforeUnmount(() => {
  window.clearTimeout(boundaryTimer)
  document.removeEventListener('visibilitychange', syncClock)
})
const pastDate = computed(() => now.value >= expires.value)
const undatedEvent = computed(() => props.task.templateId === 'event' &&
  props.task.templateVersion === 1 && !props.task.variables?.eventDate)
const eventConfirmed = ref(false)
const needsEventCheck = computed(() => undatedEvent.value &&
  (confirm.value === 'RETRY_DRAFT' || (!!props.task.sourceTaskId &&
    ['REAPPLY', 'DISPATCH', 'SCHEDULE'].includes(confirm.value ?? ''))))
const missingEventCheck = computed(() => needsEventCheck.value && !eventConfirmed.value)
const tooLate = computed(() => props.task.status === 'SCHEDULED' && now.value > delayEnds.value)
const policyNotice = computed(() => {
  const status = props.task.status
  if (status === 'EXPIRED') return t('任务已过期，未投递。无法恢复或继续发送。')
  if (pastDate.value && ['PENDING', 'REVIEW', 'APPROVED', 'SCHEDULED', 'ON_HOLD'].includes(status)) {
    return t('正文有效期已过，已停止后续投递操作。请核对系统处理结果。')
  }
  if (status === 'ON_HOLD') return t('投递超时，待人工确认。原排期已清除，恢复待发送后也不会自动投递。')
  if (tooLate.value) return t('已超过最大延迟，无法取消或撤销定时。请核对系统处理结果。')
  return ''
})
const previousAttempt = computed(() => props.attempts.find(t => isSuccessor(t, props.task)))
const nextAttempt = computed(() => props.attempts.find(t => isSuccessor(props.task, t)))
const reapplyCandidate = computed(() => canRequestAgain(props.task, props.attempts.at(-1)))
const canReapply = computed(() => reapplyCandidate.value && !(props.task.sourceTaskId && (pastDate.value || retryProblem.value)))
function allowed(action: Operation) {
  if (pastDate.value && ['SUBMIT', 'APPROVE', 'CONFIRM', 'RELEASE', 'DISPATCH', 'SCHEDULE', 'UNSCHEDULE'].includes(action)) return false
  if (tooLate.value && (action === 'UNSCHEDULE' || action === 'CANCEL')) return false
  if (pastDate.value && props.task.status !== 'DRAFT' && (action === 'CANCEL' || action === 'REJECT')) return false
  if (action === 'SUBMIT' && missingDeadline.value) return false
  if (action === 'REAPPLY' && !canReapply.value) return false
  return action === 'CANCEL' ? access.value.canCancel : access.value.canAct
}
const nextStep: Partial<Record<Stage, Action>> = {
  DRAFT: 'SUBMIT', PENDING: 'APPROVE', REVIEW: 'CONFIRM', APPROVED: 'DISPATCH', SCHEDULED: 'UNSCHEDULE', ON_HOLD: 'RELEASE',
}
const primary = computed(() => nextStep[props.task.status])
const currentTemplate = computed(() => props.templates.find(t => t.id === props.task.templateId))
const canReject = computed(() => props.task.status === 'PENDING' || props.task.status === 'REVIEW')
const filter = ref<ReceiptStatus | 'ALL'>('ALL')
const receiptFilters = computed(() => {
  const { NOT_SENT, WAITING, ...results } = receiptLabels
  if (props.task.status === 'EXPIRED') return { NOT_SENT, BLOCKED: results.BLOCKED }
  return ['REJECTED', 'CANCELLED'].includes(props.task.status)
    ? { NOT_SENT, ...results } : { WAITING, ...results }
})
const receipts = computed(() => props.task.receipts.filter(r => filter.value === 'ALL' || r.status === filter.value))
const waiting = computed(() => props.task.receipts.filter(r => r.status === 'WAITING').length)
const blocked = computed(() => props.task.receipts.filter(r => r.status === 'BLOCKED').length)
const failed = computed(() => props.task.receipts.filter(r => r.status === 'FAILED').length)
const hasRetryCandidates = computed(() => props.task.status === 'COMPLETED' && !props.task.sourceTaskId &&
  !props.retryTask && failed.value > 0)
const retryProblem = computed(() => {
  if (pastDate.value) return ''
  const source = props.task.sourceTaskId && reapplyCandidate.value ? props.sourceTask : props.task
  if (!source) return t('暂时无法核对原任务，请恢复原任务后再申请重试。')
  if ((hasRetryCandidates.value || (props.task.sourceTaskId && reapplyCandidate.value)) && !validRetryRecipients(source)) {
    return t('原任务失败名单存在重复、超限或没有可投递的收件人，无法申请重试。请核对历史回执。')
  }
  return ''
})
const canRetry = computed(() => hasRetryCandidates.value && !pastDate.value && !retryProblem.value)
const canRevise = computed(() => props.task.status === 'REJECTED' && !props.task.sourceTaskId && !props.revisionTask)
const events = computed(() => [...props.task.events].sort((a, b) => Date.parse(a.at) - Date.parse(b.at)))
const tab = ref<'events' | 'receipts' | 'comparison'>(props.task.status === 'COMPLETED' ? 'receipts' : 'events')
const busy = ref(false)
const confirm = ref<Operation | null>(null)
const confirmation = ref<HTMLDivElement>()
const resultMessage = ref<HTMLDivElement>()
let opener: HTMLButtonElement | null = null
const savedApplication = shallowRef<Task>()
defineExpose({ hasPendingAction: computed(() => busy.value || !!confirm.value || !!savedApplication.value) })
const scheduleInput = ref('')
const scheduleChoices = computed(() => localScheduleChoices(scheduleInput.value))
const scheduleOffset = ref('')
watch(scheduleChoices, choices => {
  const future = choices.filter(c => Date.parse(c.iso) > Date.now())
  const choice = future.find(c => c.offset === scheduleOffset.value) ?? future[0] ?? choices[0]
  scheduleOffset.value = choice?.offset ?? ''
}, { flush: 'sync' })
const scheduleIso = computed(() => scheduleChoices.value.find(c => c.offset === scheduleOffset.value)?.iso ?? '')
watch(scheduleIso, () => { eventConfirmed.value = false }, { flush: 'sync' })
const invalidLocalTime = computed(() => !!scheduleInput.value && !scheduleChoices.value.length)
const scheduleExpired = computed(() => !!scheduleIso.value && Date.parse(scheduleIso.value) >= expires.value)
const tightWindow = computed(() => now.value >= lastSuggestion.value ||
  (!scheduleExpired.value && Date.parse(scheduleIso.value) > lastSuggestion.value))
const lastSchedule = computed(() => Number.isFinite(expires.value)
  ? localInput(new Date(expires.value - 1).toISOString()) : undefined)
function windowLabel(iso: string) {
  const label = scheduleWindow(props.task, iso)
  if (!label) return ''
  const end = Math.min(delayLimit(props.task, iso), expires.value - 1)
  return label + offsetSuffix(new Date(end).toISOString())
}
const note = ref('')
const noteCount = computed(() => Array.from(note.value.trim()).length)
const { text: error, set: setError, append: appendError } = useTaskNotice()
const success = ref<{ version: number, message: Notice }>()
function showSuccess(task: Task, message: Notice) {
  success.value = { version: task.version, message }
}
const stale = ref(false)
let checkingReapplication = false
watch(actor, () => {
  note.value = ''
  success.value = undefined
  if (!stale.value && !props.unverified) setError()
})
// Only clear the pending verification notice. A rejected concurrent change still needs its conflict message.
watch(() => props.unverified, locked => {
  if (!locked) setError()
})
watch(() => props.task, (task, previous) => {
  confirm.value = null
  note.value = ''
  if (success.value?.version !== task.version) success.value = undefined
  if (checkingReapplication) {
    checkingReapplication = false
    if (nextAttempt.value) {
      setError()
      showSuccess(task, '已核对到下一次申请，点击「下一次申请」查看。')
    } else {
      setError('暂未查到下一次申请，请核对任务状态后重试。')
    }
  }
  filter.value = 'ALL'
  if (previous.status === 'SCHEDULED' && task.status === 'COMPLETED') {
    if (!stale.value) showSuccess(task, task.events.at(-1)?.actor === 'SYSTEM'
      ? '定时模拟发送已完成，可查看投递回执。' : '模拟发送已完成，可查看投递回执。')
    tab.value = 'receipts'
  } else if (!stale.value && previous.status !== task.status && (task.status === 'ON_HOLD' || task.status === 'EXPIRED')) {
    setError()
  }
  stale.value = false
})
function preventHeldKey(event: KeyboardEvent) {
  if (event.repeat && event.target instanceof HTMLButtonElement && (event.key === 'Enter' || event.key === ' ')) {
    event.preventDefault()
  }
}
function promptFor(action: Operation) {
  syncClock()
  if (!allowed(action) || confirm.value || busy.value || props.loading || stale.value || props.unverified) return
  opener = document.activeElement instanceof HTMLButtonElement ? document.activeElement : null
  success.value = undefined
  setError()
  if (action === 'SCHEDULE') {
    const suggested = new Date(Math.min(now.value + 5 * 60_000, lastSuggestion.value))
    const available = suggested.getTime() > now.value
    scheduleInput.value = available ? localInput(suggested.toISOString()) : ''
    scheduleOffset.value = available ? utcOffset(suggested) : ''
  }
  confirm.value = action
  eventConfirmed.value = false
  // Start at the input or Back, never the action that commits a decision.
  nextTick(() => confirmation.value?.querySelector<HTMLElement>('input, textarea, button')?.focus())
}
function offerDispatch() {
  syncClock()
  if (confirm.value !== 'SCHEDULE' || busy.value || !allowed('DISPATCH')) return
  confirm.value = 'DISPATCH'
  setError()
  eventConfirmed.value = false
  nextTick(() => confirmation.value?.querySelector<HTMLElement>('input, button')?.focus())
}
function goBack() {
  confirm.value = null
  setError()
  nextTick(() => opener?.focus())
}
const observedSameVersion = ref(false)
const resumeReady = ref(false)
watch(() => props.unverified, (locked, _, onCleanup) => {
  observedSameVersion.value = false
  resumeReady.value = false
  if (!locked) return
  const remaining = Math.max(0, 5000 - (Date.now() - (props.pendingSince ?? Date.now())))
  const timer = window.setTimeout(() => { resumeReady.value = true }, remaining)
  onCleanup(() => window.clearTimeout(timer))
}, { immediate: true })
async function reconcile(acceptCurrent = false) {
  if (acceptCurrent && !(resumeReady.value && observedSameVersion.value)) return
  busy.value = true
  setError()
  observedSameVersion.value = false
  try {
    // Read the authoritative state, never replay the mutation on an ambiguous response.
    const pending = props.pendingApplication
    if (pending) {
      const { id, version } = props.task
      const family = await props.readFamily(id, version)
      const saved = findApplication(id, pending, family.members)
      if (!saved && !acceptCurrent) {
        observedSameVersion.value = true
        setError('暂未查到关联申请，原请求仍可能生效。')
        return
      }
      emit('checkedApplication', id, family)
      showSuccess(props.task, saved ? '已核对关联申请，可查看申请记录。' : '已按当前记录恢复操作，之前的请求仍可能生效。')
      return
    }
    const fresh = await request<Task>('tasks/' + encodeURIComponent(props.task.id))
    if (!validSnapshot(fresh, props.task)) throw new Error('任务数据不完整')
    const unchanged = fresh.version === props.task.version
    if (unchanged && !acceptCurrent) {
      observedSameVersion.value = true
      setError('尚未观察到变更，原请求仍可能生效。')
      return
    }
    showSuccess(fresh, unchanged ? '已按当前版本恢复操作，之前的请求仍可能生效。'
      : () => t('已核对最新状态，当前为「{status}」。', { status: stages[fresh.status] }))
    tab.value = fresh.status === 'COMPLETED' ? 'receipts' : 'events'
    emit('changed', fresh)
  } catch {
    setError('暂时无法核对，请检查本地服务后重试。')
  } finally { busy.value = false }
}
async function openApplication(saved: Task) {
  // The write is confirmed even if the follow-up read navigates away or fails.
  emit('writing')
  if (!props.remote) {
    emit('created', saved)
    return
  }
  // The POST is already confirmed. Publish it even if the following read fails.
  confirm.value = null
  savedApplication.value = saved
  emit('applicationSaved', saved)
  await loadApplication()
}
async function loadApplication() {
  const saved = savedApplication.value
  if (!saved) return
  busy.value = true
  // An idempotent POST may return a cancelled early generation, even after later applications.
  // If a later generation exists, read its own children before showing any actions.
  try {
    const field = saved.sourceTaskId ? 'sourceTaskId' : 'revisionOf'
    let target = saved
    for (let attempt = 0; attempt < 2; attempt++) {
      const family = await props.readFamily(target.id, target.version)
      const latest = applications(family.members, field, saved[field]!).at(-1)
      if (!latest || generation(latest) < generation(target)) break
      if (latest.id === target.id) {
        emit('created', latest, family)
        return
      }
      target = latest
    }
  } catch {
    // Keep the saved ID and offer a read-only retry. Never resend the POST here.
  } finally { busy.value = false }
}
async function run(action: Operation) {
  syncClock()
  if (!allowed(action) || busy.value || props.loading || stale.value || props.unverified || confirm.value !== action || missingEventCheck.value) return
  const checkedEvent = needsEventCheck.value && eventConfirmed.value
  setError()
  success.value = undefined
  if (action === 'REJECT' && !hasVisibleText(note.value)) { setError('请填写可见的驳回意见。'); return }
  if (action === 'REJECT' && noteCount.value > 200) { setError('驳回意见最多 200 个字符。'); return }
  if (action === 'SCHEDULE' && (!scheduleIso.value || Date.parse(scheduleIso.value) <= Date.now())) {
    setError('请选择有效的未来时间。')
    return
  }
  if (action === 'SCHEDULE' && scheduleExpired.value) return
  busy.value = true
  const derived = action === 'RETRY_DRAFT' || action === 'REVISION' || action === 'REAPPLY'
  emit('writing', props.task, derived ? action : action === 'DISPATCH')
  try {
    const path = 'tasks/' + encodeURIComponent(props.task.id)
    const version = props.task.version
    if (action === 'REAPPLY') {
      const successor = await request<Task>(path + '/reapply', {
        actor: actor.value, eventConfirmed: checkedEvent, body: { version, generation: generation(props.task) },
      })
      if (!validSnapshot(successor) || !isSuccessor(props.task, successor)) throw new ApiError('重新申请结果待核对。', 0)
      await openApplication(successor)
      return
    }
    if (action === 'RETRY_DRAFT' || action === 'REVISION') {
      const revision = action === 'REVISION'
      if (!(revision ? canRevise.value : canRetry.value)) return
      const draft = await request<Task>(path + (revision ? '/revision' : '/retry-draft'), {
        actor: actor.value, eventConfirmed: checkedEvent, body: { version },
      })
      if (!validSnapshot(draft) || (revision ? draft.revisionOf : draft.sourceTaskId) !== props.task.id) {
        throw new ApiError('关联任务待核对。', 0)
      }
      await openApplication(draft)
      return
    }
    const task = action === 'SCHEDULE'
      ? await request<Task>(path + '/schedule', { actor: actor.value, eventConfirmed: checkedEvent, body: { version, scheduledAt: scheduleIso.value } })
      : await request<Task>(path + '/actions', {
          actor: actor.value, eventConfirmed: checkedEvent, body: { version, action, ...(action === 'REJECT' ? { note: note.value.trim() } : {}) },
        })
    if (!validSnapshot(task, props.task) || task.version <= version) throw new ApiError('任务响应异常', 0)
    showSuccess(task, action === 'RELEASE' && task.status === 'APPROVED'
      ? '已恢复待发送，尚未投递。请另行选择模拟发送或定时发送。'
      : () => t('{action}，当前状态为「{status}」。', { action: eventLabels[action], status: stages[task.status] }))
    tab.value = task.status === 'COMPLETED' ? 'receipts' : 'events'
    emit('changed', task)
    nextTick(() => resultMessage.value?.focus())
  } catch (e) {
    setError((e as Error).message)
    if ((e instanceof ApiError && e.uncertainWrite) || (derived && !(e instanceof ApiError))) {
      confirm.value = null
      if (derived) {
        emit('uncertain', props.task)
        checkingReapplication = action === 'REAPPLY'
        stale.value = true
        appendError(' 请核对关联任务。')
        emit('conflict')
      } else {
        emit('uncertain', props.task)
        await reconcile()
      }
    } else if (e instanceof ApiError && e.status === 409) {
      stale.value = true
      confirm.value = null
      appendError(' 请核对最新状态。')
      emit('conflict')
    }
  } finally {
    emit('writing')
    busy.value = false
  }
}
</script>

<template>
  <Panel :title="t('任务详情')" :busy="busy" @close="emit('close')">
    <template #toolbar>
      <ActorPicker v-model="actor" :disabled="!!confirm || busy || loading"/>
    </template>
    <div class="detail">
      <p v-if="externalUpdate" class="notice external-update" role="status">
        {{ confirm
          ? t('其他标签页有更新。已保留本次输入，返回后可核对新状态。')
          : t('其他标签页有更新。请核对最新任务状态。') }}
      </p>
      <div class="detail-title">
        <h2>{{ taskTitle(task) }}</h2>
        <span v-if="unverified" class="badge PENDING">{{ t('待核对') }}</span>
        <span v-else :class="['badge',task.status]">{{ stages[task.status] }}</span>
      </div>
      <div class="task-meta">
        <p class="task-id">{{ task.id }}</p>
        <span>{{ t('仅供演示，无需登录') }}</span>
      </div>
      <p v-if="!unverified && !stale && access.hint && (primary || canRetry || canRevise || canReapply)" class="actor-hint">{{ access.hint }}</p>
      <section v-if="attempts.length" class="attempts" :aria-label="t('申请历史')">
        <div class="attempt-nav">
          <strong class="attempt-generation">{{ t(task.sourceTaskId ? '重试' : '修订') }} · {{ t('第 {n} 次申请', { n: generation(task) }) }}</strong>
          <div class="attempt-links">
            <button v-if="previousAttempt" class="text-btn" :disabled="busy || loading || !!confirm" @click="emit('open', previousAttempt.id)">
              <ChevronLeft :size="14"/>{{ t('上一次申请') }}
            </button>
            <button v-if="nextAttempt" class="text-btn" :disabled="busy || loading || !!confirm" @click="emit('open', nextAttempt.id)">
              {{ t('下一次申请') }}<ChevronRight :size="14"/>
            </button>
          </div>
        </div>
        <details v-if="attempts.length > 1">
          <summary>{{ t('申请历史（{n} 次）', { n: attempts.length }) }}</summary>
          <ol>
            <li v-for="item in attempts" :key="item.id">
              <button :disabled="busy || loading || !!confirm || item.id === task.id"
                :aria-current="item.id === task.id ? 'step' : undefined" @click="emit('open', item.id)">
                <span>{{ t('第 {n} 次', { n: generation(item) }) }} · {{ stages[item.status] }}</span>
                <time :datetime="item.createdAt">{{ localTime(item.createdAt) }}</time>
              </button>
            </li>
          </ol>
        </details>
      </section>
      <div v-if="!unverified && task.status === 'SCHEDULED' && task.scheduledAt" class="schedule-info">
        <Clock :size="17"/>
        <div>
          {{ t('计划发送时间（本机）') }}<time :datetime="task.scheduledAt">{{ localTime(task.scheduledAt, true) }}</time>{{ offsetSuffix(task.scheduledAt) }}
          <span class="schedule-window">{{ windowLabel(task.scheduledAt) }}</span>
        </div>
      </div>
      <p v-if="!unverified && policyNotice" class="policy-notice" role="status">{{ policyNotice }}</p>
      <div v-if="task.sourceTaskId" class="task-source">
        <span :title="sourceTask && taskTitle(sourceTask)">{{ t('来源任务') }} · {{ sourceTask ? taskTitle(sourceTask) : task.sourceTaskId }}</span>
        <button v-if="sourceTask" class="text-btn" :disabled="busy || loading || !!confirm" @click="emit('open', sourceTask.id)">
          {{ t('查看原任务') }} <ArrowRight :size="14"/>
        </button>
      </div>
      <template v-else-if="task.revisionOf">
        <div class="task-source">
          <span :title="previousVersion && taskTitle(previousVersion)">{{ t('上一版') }} · {{ task.revisionOf }}</span>
          <button v-if="previousVersion" class="text-btn" :disabled="busy || loading || !!confirm" @click="emit('open', previousVersion.id)">
            {{ t('查看上一版') }} <ArrowRight :size="14"/>
          </button>
        </div>
        <div class="rejection-note">
          <strong>{{ t('上一版驳回原因') }}</strong>
          <p>{{ rejectionReason(previousVersion) }}</p>
          <p v-if="missingDeadline" class="missing-deadline">{{ t('请先编辑草稿，填写调研截止日期后再提交初审。') }}</p>
        </div>
      </template>
      <div class="preview">
        <div class="line">
          <ChannelIcon :channel="task.channel"/>{{ channels[task.channel].name }} · {{ currentTemplate ? templateName(currentTemplate) : task.templateId }}
          <span class="template-version">V{{ task.templateVersion ?? 1 }}</span>
        </div>
        <p>{{ taskContent(task) }}</p>
        <p v-if="undatedEvent" class="undated-event">{{ t('旧版活动没有记录活动日期，系统无法判断活动是否结束。重试前请人工核对。') }}</p>
        <div class="delivery-policy">
          <span>{{ t('定时投递') }} · {{ policySummary(task) }}</span>
          <span v-if="contentDate(task)" class="valid-until">{{ t('正文有效至 {date} 23:59:59 UTC', { date: contentDate(task) }) }}</span>
        </div>
      </div>
      <p v-if="pastDate && task.status === 'DRAFT'" class="actor-hint">
        {{ task.sourceTaskId ? t('模板日期已过，重试草稿不能改写原文或提交初审。') : t('模板日期已过，请先编辑草稿更新日期。') }}
      </p>
      <p v-else-if="pastDate && hasRetryCandidates" class="actor-hint">{{ t('模板日期已过，无法按原文重试失败项。') }}</p>
      <p v-else-if="reapplyCandidate && task.sourceTaskId && pastDate" class="actor-hint">{{ t('模板日期已过，无法重新申请重试。') }}</p>
      <p v-else-if="retryProblem" class="actor-hint">{{ retryProblem }}</p>
      <div class="tabs">
        <button :class="{ selected: tab === 'events' }" @click="tab = 'events'">{{ t('操作记录') }}</button>
        <button :class="{ selected: tab === 'receipts' }" @click="tab = 'receipts'">{{ t('收件人与回执（{n}）', { n: task.receipts.length }) }}</button>
        <button v-if="previousVersion" :class="{ selected: tab === 'comparison' }" @click="tab = 'comparison'">{{ t('修订对比') }}</button>
      </div>
      <ol v-if="tab === 'events'" class="timeline">
        <li v-for="(event, i) in events" :key="i">
          <strong>{{ eventLabels[event.action] || event.action }}</strong>
          <span class="event-actor">{{ actorNames[event.actor ?? 'LEGACY'] }}</span>
          <time :datetime="event.at">{{ localTime(event.at, true) }}</time>
          <p v-if="event.action === 'SCHEDULE' && event.note">{{ t('计划于 {date}（本机时间）模拟发送。', { date: localTime(event.note, true) + offsetSuffix(event.note) }) }}</p>
          <p v-else-if="event.actor === 'SYSTEM' && event.action === 'DISPATCH'">{{ t('系统按排期自动完成模拟投递。') }}</p>
          <p v-else-if="event.action === 'RELEASE'">{{ t('已清除原排期，需单独选择模拟发送或定时发送。') }}</p>
          <p v-else-if="event.note">{{ eventNote(event, task.id) }}</p>
          <p v-if="undatedEvent && task.sourceTaskId && event.actor !== 'SYSTEM' && ['CREATE', 'SCHEDULE', 'DISPATCH'].includes(event.action)"
             class="event-confirmation">
            {{ event.eventConfirmed !== true ? t('历史记录未注明活动时间核对情况。')
              : event.action === 'SCHEDULE' ? t('已人工核对活动在计划发送时仍有效。') : t('已人工核对活动仍有效。') }}
          </p>
        </li>
      </ol>
      <RevisionComparison v-else-if="tab === 'comparison' && previousVersion" :before="previousVersion" :after="task" :templates="templates"/>
      <section class="receipts">
        <div v-if="tab === 'receipts'" class="receipt-filters">
          <button :class="{ sel: filter === 'ALL' }" @click="filter = 'ALL'">{{ t('全部') }} {{ task.receipts.length }}</button>
          <button v-for="(label, name) in receiptFilters" :key="name" :class="{ sel: filter === name }" @click="filter = name">
            {{ label }} {{ task.receipts.filter(r => r.status === name).length }}
          </button>
        </div>
        <ReceiptExport v-if="task.status === 'COMPLETED' || task.status === 'EXPIRED'"
          :key="task.id" :task-id="task.id" :visible="tab === 'receipts'"
          :expired="task.status === 'EXPIRED'" :status="filter" :count="receipts.length" :loading="loading || busy"/>
        <template v-if="tab === 'receipts'">
          <p v-if="!receipts.length" class="hint">{{ t('当前没有此类回执。') }}</p>
          <DeliveryReceipt v-for="r in receipts" :key="r.recipient" :receipt="r"/>
        </template>
      </section>
    </div>
    <template #footer>
      <div v-if="savedApplication" class="notice external-update" role="status">
        <CircleCheck/>{{ busy
          ? t('申请 {id} 已保存，正在核对最新申请。', { id: savedApplication.id })
          : t('申请 {id} 已保存，暂时无法打开最新申请。', { id: savedApplication.id }) }}
        <button v-if="!busy" class="text-btn" :disabled="loading" @click="loadApplication">{{ t('重新查询最新申请') }}</button>
      </div>
      <div v-if="linkError" class="notice error" role="alert">
        <CircleAlert/>{{ t('无法打开关联任务。') }}{{ t(linkError) }}
        <button class="text-btn" :disabled="busy || loading || !!confirm" @click="emit('retryLink')">{{ t('重试打开关联任务') }}</button>
      </div>
      <p v-if="storageUnavailable && (busy || unverified)" class="hint">{{ t('浏览器无法暂存待核对状态，请勿刷新页面。') }}</p>
      <div v-if="unverified" class="notice error" role="alert">
        <CircleAlert/>{{ t('操作结果待核对，当前显示上次记录。') }}{{ busy ? t('正在查询…') : error }}
        <button v-if="!busy" class="text-btn" :disabled="loading" @click="reconcile()">{{ t('重试刷新') }}</button>
      </div>
      <div v-else-if="error || (stale && loadError)" class="notice error" role="alert">
        <CircleAlert/>{{ stale && loadError ? t(loadError) : error }}
        <button v-if="stale && !loading" class="text-btn" @click="emit('conflict')">{{ t('重试刷新') }}</button>
      </div>
      <button v-if="unverified && !busy && observedSameVersion && resumeReady" class="btn"
        :disabled="loading" @click="reconcile(true)">{{ t('接受当前版本并恢复操作') }}</button>
      <div v-if="success && !externalUpdate" ref="resultMessage" class="notice success" role="status" tabindex="-1"><CircleCheck/>{{ noticeText(success.message) }}</div>
      <div v-if="confirm" ref="confirmation" class="action-confirmation" role="group" aria-labelledby="confirm-text"
        @keydown="preventHeldKey">
        <div id="confirm-text" class="confirm">
          <p v-if="policyNotice && !allowed(confirm)" class="invalid" role="alert">{{ policyNotice }}{{ t('请先返回。') }}</p>
          <template v-else-if="confirm === 'REJECT'">
            <label for="reason">{{ t('驳回意见') }} <small>{{ noteCount }} / 200</small></label>
            <textarea v-model="note" :disabled="busy" id="reason" :placeholder="t('请说明驳回原因')" rows="3"></textarea>
          </template>
          <template v-else-if="confirm === 'SUBMIT'">
            <p>{{ t('确认提交初审？提交后将锁定本次消息和 {n} 位收件人的名单。', { n: task.receipts.length }) }}</p>
            <p class="submit-list" tabindex="0" :aria-label="t('本次送审名单')">
              {{ task.receipts.map(r => r.recipient + (r.status === 'BLOCKED' ? t('（拦截）') : '')).join(t('、')) }}
            </p>
          </template>
          <p v-else-if="confirm === 'APPROVE'">{{ t('确认初审通过？任务将进入待复核，仍需单独复核。') }}</p>
          <p v-else-if="confirm === 'CONFIRM'">{{ t('确认复核通过？任务将进入待发送，可投递 {waiting} 位，已拦截 {blocked} 位。此操作不会立即投递。', { waiting, blocked }) }}</p>
          <p v-else-if="confirm === 'RELEASE'">{{ t('确认恢复待发送？不会自动投递，也不会恢复原排期。请另行选择模拟发送或定时发送。') }}</p>
          <p v-else-if="confirm === 'DISPATCH'">{{ t('确认向 {waiting} 位虚拟收件人模拟投递？已拦截 {blocked} 位，不会发送真实消息。', { waiting, blocked }) }}</p>
          <template v-else-if="confirm === 'SCHEDULE'">
            <label for="schedule-at">{{ t('发送时间（本机时间）') }}</label>
            <input id="schedule-at" v-model="scheduleInput" type="datetime-local" step="1" :disabled="busy"
              :max="lastSchedule" :aria-invalid="scheduleExpired || invalidLocalTime" @input="setError()"/>
            <template v-if="scheduleChoices.length > 1">
              <label for="schedule-offset">{{ t('时钟回拨，请选择 UTC 偏移') }}</label>
              <select id="schedule-offset" v-model="scheduleOffset" :disabled="busy" @change="setError()">
                <option v-for="(choice, i) in scheduleChoices" :key="choice.iso" :value="choice.offset" :disabled="Date.parse(choice.iso) <= now">
                  {{ i === 0 ? t('第一次') : t('第二次') }} · {{ choice.offset }}
                </option>
              </select>
            </template>
            <p v-if="invalidLocalTime" class="invalid schedule-error" role="alert">
              {{ t('该本机时间不存在，请避开时钟向前跳过的时段。') }}
            </p>
            <p v-else-if="scheduleExpired" class="invalid schedule-error" role="alert">
              {{ t('计划时间超出正文有效期，请选择 {date}（本机）或更早的时间。', { date: lastSchedule?.replace('T', ' ') }) }}
            </p>
            <p v-else class="hint" aria-live="polite">
              {{ scheduleIso
                ? t('计划于 {date} 向 {waiting} 位虚拟收件人模拟投递。', { date: localTime(scheduleIso, true) + offsetSuffix(scheduleIso), waiting })
                : t('请选择有效的本机日期和时间。') }}
            </p>
            <div class="schedule-policy">
              {{ policySummary(task) }}
              <span class="schedule-window">{{ windowLabel(scheduleIso) }}</span>
            </div>
            <p v-if="tightWindow" class="invalid schedule-warning" role="status">
              {{ t('临近正文截止时间，调度可能来不及执行。可手动选择有效时间，或') }}
              <button type="button" class="text-btn" :disabled="busy || loading" @click="offerDispatch">{{ t('改为立即模拟发送') }}</button>{{ t('。') }}
            </p>
          </template>
          <p v-else-if="confirm === 'UNSCHEDULE'">{{ t('确认撤销定时？任务将回到「待发送」，可重新排期或手动模拟发送。') }}</p>
          <p v-else-if="confirm === 'RETRY_DRAFT'">{{ t('仅为 {failed} 位失败收件人创建新草稿，需要重新审核，不会直接投递。', { failed }) }}</p>
          <template v-else-if="confirm === 'REAPPLY'">
            <p>{{ task.sourceTaskId
              ? t('确认发起第 {n} 次重试申请？新草稿需重新提交初审，不会直接投递。', { n: generation(task) + 1 })
              : t('确认发起第 {n} 次修订申请？新草稿需重新提交初审，不会直接投递。', { n: generation(task) + 1 }) }}</p>
            <p class="hint" v-if="task.sourceTaskId">{{ t('沿用原任务正文和 {n} 位失败收件人，不可编辑。', { n: task.receipts.length }) }}</p>
            <p class="hint" v-else>{{ t('保留取消前的修改和原驳回意见，仍可编辑。') }}</p>
          </template>
          <template v-else-if="confirm === 'REVISION'">
            <p>{{ t('创建修订草稿会保留原任务和驳回记录。新草稿可编辑，需重新审核。') }}</p>
            <div class="rejection-note">
              <strong>{{ t('本版驳回原因') }}</strong>
              <p>{{ rejectionReason(task) }}</p>
            </div>
          </template>
          <p v-else>{{ t('确认取消该任务？已取消的任务无法再次提交。') }}</p>
          <label v-if="needsEventCheck" class="event-check">
            <input type="checkbox" v-model="eventConfirmed" :disabled="busy"/>
            {{ confirm === 'SCHEDULE' ? t('已核对活动在计划发送时仍有效') : t('已核对活动仍有效') }}
          </label>
        </div>
        <button class="btn" :disabled="busy" @click="goBack">{{ t('返回') }}</button>
        <button v-if="confirm === 'RETRY_DRAFT'" class="btn primary" :disabled="busy || loading || !canRetry || missingEventCheck" @click="run('RETRY_DRAFT')">
          <RefreshCw v-if="busy" class="spin"/>{{ t('创建重试草稿') }}
        </button>
        <button v-else-if="confirm === 'REVISION'" class="btn primary" :disabled="busy || loading || !canRevise" @click="run('REVISION')">
          <RefreshCw v-if="busy" class="spin"/>{{ t('创建修订草稿') }}
        </button>
        <button v-else-if="confirm === 'REAPPLY'" class="btn primary" :disabled="busy || loading || !canReapply || missingEventCheck" @click="run('REAPPLY')">
          <RefreshCw v-if="busy" class="spin"/>{{ t('确认重新申请') }}
        </button>
        <button v-else class="btn" :class="confirm === 'CANCEL' || confirm === 'REJECT' ? 'danger' : 'primary'"
          :disabled="busy || loading || !allowed(confirm) || missingEventCheck || (confirm === 'SCHEDULE' && (!scheduleIso || scheduleExpired))" @click="run(confirm)">
          <RefreshCw v-if="busy" class="spin"/>{{ confirmations[confirm] }}
        </button>
      </div>
      <!-- Reserve the original hit area while the decision is pending, including on touch screens. -->
      <fieldset v-if="!savedApplication" class="task-actions" :disabled="!!confirm || unverified" @keydown="preventHeldKey">
        <template v-if="primary && !stale">
          <button v-if="allowed('CANCEL')" class="text-btn cancel-task" :disabled="busy || loading" @click="promptFor('CANCEL')">{{ t('取消任务') }}</button>
          <button v-if="canEditDraft(task, actor)" class="btn edit-task" :disabled="busy || loading" @click="emit('edit')">
            <Pencil/>{{ t('编辑草稿') }}
          </button>
          <button v-if="canReject && allowed('REJECT')" class="btn danger-outline" :disabled="busy || loading" @click="promptFor('REJECT')">{{ t('驳回') }}</button>
          <button v-if="task.status === 'APPROVED' && allowed('SCHEDULE')" class="btn schedule-btn" :disabled="busy || loading" @click="promptFor('SCHEDULE')">
            <Clock/>{{ t('定时发送') }}
          </button>
          <button v-if="allowed(primary)" :key="primary" class="btn primary" :disabled="busy || loading" @click="promptFor(primary)">
            {{ actionLabels[primary] }}
          </button>
          <button v-else class="btn" :disabled="busy || loading" @click="emit('close')">{{ t('关闭') }}</button>
        </template>
        <template v-else>
          <button class="btn" @click="emit('close')">{{ t('关闭') }}</button>
          <button v-if="retryTask && !task.sourceTaskId" class="btn primary" :disabled="loading" @click="emit('open', retryTask.id)">
            {{ t('查看重试任务') }} <ArrowRight/>
          </button>
          <button v-else-if="canRetry && access.canAct && !stale" class="btn primary" :disabled="loading" @click="promptFor('RETRY_DRAFT')">
            <RotateCcw/>{{ t('重试失败项') }}
          </button>
          <button v-else-if="revisionTask && task.status === 'REJECTED' && !task.sourceTaskId" class="btn primary" :disabled="loading" @click="emit('open', revisionTask.id)">
            {{ t('查看修订任务') }} <ArrowRight/>
          </button>
          <button v-else-if="canRevise && access.canAct && !stale" class="btn primary" :disabled="loading" @click="promptFor('REVISION')">
            <Pencil/>{{ t('修订草稿') }}
          </button>
          <button v-else-if="canReapply && access.canAct && !stale" class="btn primary" :disabled="loading" @click="promptFor('REAPPLY')">
            <RotateCcw/>{{ t('重新申请') }}
          </button>
        </template>
      </fieldset>
    </template>
  </Panel>
</template>

<style scoped>
.detail:lang(en) .tabs, .notice:lang(en):has(button) { flex-wrap: wrap }
.detail:lang(en) .task-source { flex-wrap: wrap; gap: 2px 12px }
.detail:lang(en) .task-source span { white-space: normal; overflow-wrap: anywhere }
.detail:lang(en) .task-source button { margin-left: auto }
.detail:lang(en) .attempts li button span { text-align: left }
.action-confirmation:lang(en) .btn { max-width: 100%; white-space: normal; min-height: 39px; height: auto }
.action-confirmation:lang(en) .confirm { min-width: 0 }
.action-confirmation:lang(en) .event-check input { flex-shrink: 0 }
@media (max-width: 400px) {
  .detail:lang(en) .detail-title { flex-wrap: wrap; gap: 6px }
  .detail:lang(en) .tabs { gap: 4px 12px }
  .detail:lang(en) .tabs button { padding: 8px 0 }
}
</style>
