<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import {
  ArrowRight, ChartColumn, Check, ChevronLeft, ChevronRight, CircleAlert, CircleCheck, CircleHelp, ClipboardCheck,
  FileText, Inbox, Layers, ListChecks, Menu, Plus, RefreshCw, Search, Send, ShieldCheck, X,
} from '@lucide/vue'
import ChannelIcon from './ChannelIcon.vue'
import ActorPicker from './ActorPicker.vue'
import { canCreate, type Actor } from './actors'
import { applications } from './attempts'
import { dueForCheck } from './deliveryPolicy'
import DeliveryInsights from './DeliveryInsights.vue'
import SchedulerHealth from './SchedulerHealth.vue'
import IsolationNotice from './IsolationNotice.vue'
import { useTaskUpdates } from './taskUpdates'
import { findApplication, useUnverified } from './unverified'
import Panel from './Panel.vue'
import TaskForm from './TaskForm.vue'
import TaskDetails from './TaskDetails.vue'
import { channelIds, channels, localTime, request, stages, validSnapshot, type Channel, type Stage, type Task, type Template } from './relay'

import { asSummary, listPath, pageSize, readWorkbench, type Filter, type Overview } from './workbench'

const pages = {
  tasks: { title: '群发任务', description: '管理任务审批、模拟发送与投递回执。' },
  templates: { title: '消息模板', description: '选择预设内容，快速创建群发任务。' },
  insights: { title: '投递分析', description: '核对首发、重试恢复和过期未投递记录。' },
}
type Page = keyof typeof pages
const overview = shallowRef<Overview>()
const reportRevision = ref(0)
const localReportRevision = ref(0)
function invalidateDelivery(task: Task) {
  // The write has committed. A slow or unavailable summary must not keep an old CSV current.
  if (task.sourceTaskId || task.status === 'COMPLETED' || task.status === 'EXPIRED') localReportRevision.value++
}
const listDirty = ref(false)
// Snapshots are replaced as a unit. Avoid deeply observing historical events and receipts.
const tasks = shallowRef<Task[]>([])
const isolation = ref({ count: 0, read: 0 })
const actor = ref<Actor>('AUTHOR')
const { unverified, storageUnavailable, trackWrite, markUnverified, verified } = useUnverified()
const pendingDeliveries = computed(() => [...unverified.value].flatMap(([id, item]) =>
  item.reportChannel ? [{ id, channel: item.reportChannel }] : []))
// A manual check or a background read can resolve the write before the next list refresh.
watch(unverified, (now, before) => {
  for (const [id, item] of before) {
    if (item.reportChannel && !now.has(id)) {
      localReportRevision.value++
      break
    }
  }
}, { flush: 'sync' })
const failedLink = ref<{ id: string, message: string }>()
const templates = ref<Template[]>([])
const page = ref<Page>('tasks')
const showMenu = ref(false)
const modal = ref<'new' | 'edit' | 'details' | 'help' | null>(null)
const taskId = ref('')
const templateId = ref('')
const detail = computed(() => tasks.value.find(t => t.id === taskId.value))
const sourceTask = computed(() => tasks.value.find(t => t.id === detail.value?.sourceTaskId))
const retryTask = computed(() => applications(tasks.value, 'sourceTaskId', taskId.value).at(-1))
const previousVersion = computed(() => tasks.value.find(t => t.id === detail.value?.revisionOf))
const revisionTask = computed(() => applications(tasks.value, 'revisionOf', taskId.value).at(-1))
const attempts = computed(() => {
  const task = detail.value
  if (task?.sourceTaskId) return applications(tasks.value, 'sourceTaskId', task.sourceTaskId)
  if (task?.revisionOf) return applications(tasks.value, 'revisionOf', task.revisionOf)
  return []
})
const channel = ref<Channel | 'ALL'>('ALL')
const stage = ref<Filter>('ALL')
const query = ref('')
const currentPage = ref(1)
const loading = ref(false)
const ready = ref(false)
const error = ref('')
const title = computed(() => pages[page.value].title)
const counts = computed(() => {
  const list = tasks.value
  return [
    { label: '全部任务', id: 'ALL', count: overview.value?.all ?? list.length, icon: Layers },
    { label: '待审核', id: 'AUDIT', count: overview.value?.audit ?? list.filter(t => t.status === 'PENDING' || t.status === 'REVIEW').length, icon: ClipboardCheck },
    { label: '待发送', id: 'APPROVED', count: overview.value?.approved ?? list.filter(t => t.status === 'APPROVED').length, icon: Send },
    { label: '已完成', id: 'COMPLETED', count: overview.value?.completed ?? list.filter(t => t.status === 'COMPLETED').length, icon: CircleCheck },
  ] as const
})
const keyword = computed(() => query.value.trim().toLowerCase())
const filtered = computed(() => tasks.value.filter(t =>
  (channel.value === 'ALL' || t.channel === channel.value) &&
  (stage.value === 'ALL' || stage.value === t.status ||
    (stage.value === 'AUDIT' && (t.status === 'PENDING' || t.status === 'REVIEW'))) &&
  (!keyword.value || (t.title + ' ' + t.id).toLowerCase().includes(keyword.value))))
const totalRows = computed(() => overview.value?.total ?? filtered.value.length)
const numPages = computed(() => Math.max(1, Math.ceil(totalRows.value / pageSize)))
const rows = computed(() => overview.value?.rows ??
  filtered.value.slice((currentPage.value - 1) * pageSize, currentPage.value * pageSize).map(asSummary))
const filteredTemplates = computed(() => templates.value.filter(t =>
  (channel.value === 'ALL' || channel.value === t.channel) &&
  (t.name + ' ' + t.content).toLowerCase().includes(keyword.value)))
const hasFilters = computed(() => !!query.value || stage.value !== 'ALL' || channel.value !== 'ALL')
watch([query, channel, stage], () => { currentPage.value = 1 })
watch(numPages, n => { if (!overview.value) currentPage.value = Math.min(currentPage.value, n) })
const listRequest = computed(() => listPath(currentPage.value, channel.value, stage.value, query.value))
const shownPath = ref('')
const changingFilter = computed(() => !!overview.value && listRequest.value !== shownPath.value)
const searchTimer = ref<number>()
const listPending = computed(() => loading.value || searchTimer.value !== undefined)
let listingRequest: AbortController | undefined
function cancelSearch() {
  window.clearTimeout(searchTimer.value)
  searchTimer.value = undefined
}
watch([listRequest, page, query, channel, stage], ([path, current, keyword, ch, state], [, previous, prior, oldCh, oldState]) => {
  cancelSearch()
  if (!overview.value || modal.value) return
  if (listingRequest) {
    ++reloadId
    listingRequest.abort()
    listingRequest = undefined
    loading.value = false
  }
  if (current !== 'tasks' || path === shownPath.value) return
  // v-model commits IME input only when composition ends. Paste, clear, page and filter changes
  // can be served immediately, while individual keystrokes share a trailing request.
  if (current === previous && ch === oldCh && state === oldState && keyword.trim() &&
      keyword !== prior && Math.abs(keyword.length - prior.length) <= 1) {
    searchTimer.value = window.setTimeout(() => {
      searchTimer.value = undefined
      if (!modal.value && page.value === 'tasks') load(undefined, true)
    }, 200)
  } else load(undefined, true)
})
watch(modal, (active, previous) => {
  if (!active && previous && overview.value && (listDirty.value || listRequest.value !== shownPath.value)) load(undefined, true)
})
watch(title, name => { document.title = name + ' · RelayDesk' })

let reloadId = 0
let opening = 0
const detailPanel = ref<InstanceType<typeof TaskDetails>>()
// A late link response must never reopen a closed panel or replace a new input/decision.
watch([modal, listRequest, () => detailPanel.value?.hasPendingAction], () => {
  ++opening
  failedLink.value = undefined
}, { flush: 'sync' })
function currentVersion(id: string) {
  const task = tasks.value.find(t => t.id === id)
  const row = overview.value?.rows.find(t => t.id === id)
  return task && (!row || task.version >= row.version) ? task : row
}
let lastReportToken: string | null = null
const updates = useTaskUpdates(currentVersion, checkDueTasks, () => overview.value?.token, token => {
  if (page.value === 'insights' && token !== lastReportToken) {
    lastReportToken = token
    localReportRevision.value++
  }
})

// A pending entry is unique to one task and its pre-write version. Page changes
// can raise the required version, but cannot supersede the pending write itself.
const verifications = new WeakMap<object, { minimum: number }>()
async function verifyRow(row: Pick<Task, 'id' | 'version'>) {
  const prior = unverified.value.get(row.id)
  if (!prior || prior.application || row.version <= prior.version) return
  const running = verifications.get(prior)
  if (running) {
    running.minimum = Math.max(running.minimum, row.version)
    return
  }
  const check = { minimum: row.version }
  verifications.set(prior, check)
  try {
    while (true) {
      const before = check.minimum
      const candidate = await request<Task>('tasks/' + encodeURIComponent(row.id))
      if (prior !== unverified.value.get(row.id) || !validSnapshot(candidate) || candidate.id !== row.id) return
      check.minimum = Math.max(check.minimum, currentVersion(row.id)?.version ?? 0, updates.pending.get(row.id) ?? 0)
      if (candidate.version < check.minimum) {
        // Only a genuinely newer version observed during this read warrants another GET.
        if (check.minimum > before) continue
        return
      }
      // An open pending snapshot has its own explicit reconciliation flow.
      if (detail.value?.id === row.id) return
      updates.publish(candidate)
      verified(row.id)
      return
    }
  } catch {
    // The pending badge remains. Opening the task or refreshing the list will recheck it.
  } finally { verifications.delete(prior) }
}

// A derived write leaves its parent at the original version. Only its linked
// generation can establish success, including after reload or another tab's edit.
function checkApplications(family: Task[]) {
  for (const [id, prior] of unverified.value) {
    if (!prior.application) continue
    const saved = findApplication(id, prior.application, family)
    if (saved) {
      updates.publish(saved)
      verified(id)
    }
  }
}
function checkedApplication(id: string, family: Task[]) {
  if (detail.value?.id !== id || !unverified.value.get(id)?.application) return
  tasks.value = family
  family.forEach(updates.acknowledge)
  checkApplications(family)
  verified(id)
  listDirty.value = true
}

async function load(edit?: Task, background = false) {
  cancelSearch()
  listingRequest?.abort()
  const controller = new AbortController()
  listingRequest = controller
  if (edit) markUnverified(edit)
  const id = ++reloadId
  const path = listRequest.value
  loading.value = true
  error.value = ''
  try {
    const [listing, tm] = await Promise.all([
      readWorkbench(path, () => id === reloadId && loading.value, controller.signal),
      background ? templates.value : request<Template[]>('templates'),
    ])
    if (id !== reloadId || !listing) return
    const { isolated, overview: next } = listing
    // Filters may have changed while discovering whether the server supports summaries.
    if (next && path !== listRequest.value) {
      templates.value = tm
      return load(undefined, true)
    }
    // Keep an open editor's original input. Only replace the snapshots behind the panel.
    const active = modal.value === 'details' || modal.value === 'edit' ? detail.value : undefined
    const ts = next && active ? await updates.freshFamily(active.id, active.version) : listing.tasks
    if (id !== reloadId) return
    if (edit && !ts.some(task => task.id === edit.id && task.version > edit.version)) {
      throw new Error('尚未查到草稿变更，请稍后再次核对。')
    }
    checkApplications(ts)
    for (const [key, prior] of unverified.value) {
      if (prior.application) continue
      const fresh = ts.find(t => t.id === key)
      if (fresh && fresh.version > prior.version) {
        updates.publish(fresh)
        verified(key)
      }
    }
    for (const task of ts) updates.acknowledge(task)
    if (next) {
      for (const row of next.rows) updates.acknowledge(row)
      // A full summary refresh also includes new records outside the current filter.
      if (!background) updates.clear()
      currentPage.value = next.page
      shownPath.value = listPath(next.page, channel.value, stage.value, query.value)
    }
    // Keep manual refresh explicit. Background list changes need not invalidate delivery totals.
    if (!background || !next?.reportToken ||
      next.isolated !== overview.value?.isolated || next.pending !== overview.value?.pending) reportRevision.value++
    overview.value = next
    listDirty.value = false
    isolation.value = { count: isolated, read: id }
    tasks.value = ts
    templates.value = tm
    ready.value = true
    // A summary alone cannot establish that all receipts were durably recorded.
    for (const row of next?.rows ?? []) void verifyRow(row)
    if (modal.value === 'details' && !detail.value) {
      modal.value = null
      error.value = '找不到该任务，列表已更新。'
    }
  } catch (e) {
    if (id === reloadId) error.value = (e as Error).message
  } finally {
    if (listingRequest === controller) listingRequest = undefined
    if (id === reloadId) loading.value = false
  }
}
function navigate(next: Page, ch: Channel | 'ALL' = 'ALL', status: Filter = 'ALL') {
  ++opening
  showMenu.value = false
  page.value = next
  stage.value = status
  channel.value = ch
  query.value = ''
  currentPage.value = 1
}
async function openTask(id: string) {
  const ticket = ++opening
  error.value = ''
  failedLink.value = undefined
  if (overview.value) {
    const pending = unverified.value.get(id)
    if (pending?.snapshot && !pending.application) {
      if (!tasks.value.some(t => t.id === id)) tasks.value = [pending.snapshot]
    } else {
      const known = overview.value.rows.find(row => row.id === id)
      try {
        const family = await updates.freshFamily(id, Math.max(known?.version ?? 1, pending?.version ?? 1))
        if (ticket !== opening) return
        ++reloadId
        loading.value = false
        tasks.value = family
        family.forEach(updates.acknowledge)
        checkApplications(family)
        if (pending && !pending.application && family.some(t => t.id === id && t.version > pending.version)) verified(id)
        if (known && known.version !== family[0]?.version) listDirty.value = true
      } catch (e) {
        if (ticket !== opening) return
        const message = (e as Error).message
        if (modal.value === 'details') failedLink.value = { id, message }
        else error.value = message
        return
      }
    }
  }
  taskId.value = id
  modal.value = 'details'
}
function newTask(id = '') {
  ++opening
  if (!canCreate(actor.value)) return
  templateId.value = id
  modal.value = 'new'
}
function closeForm() {
  if (modal.value === 'edit' && detail.value) {
    modal.value = 'details'
    return
  }
  if (modal.value === 'edit') error.value = '找不到该任务，列表已更新。'
  modal.value = null
}
function edited(task: Task) {
  save(task)
  modal.value = 'details'
}
function applicationSaved(task: Task) {
  updates.publish(task)
  listDirty.value = true
  invalidateDelivery(task)
}
function save(task: Task, created = false, family?: Task[]) {
  // An idempotent create can reopen an existing task with a still-unverified action.
  if (!created || task.version > (unverified.value.get(task.id)?.version ?? 0)) verified(task.id)
  ++reloadId
  loading.value = false
  if (family) {
    tasks.value = family
    family.forEach(updates.acknowledge)
  } else {
    const idx = tasks.value.findIndex(t => t.id === task.id)
    if (idx === -1 || task.version > tasks.value[idx].version) updates.publish(task)
    replaceSnapshot(idx, task)
  }
  if (created) {
    navigate('tasks')
    taskId.value = task.id
    modal.value = 'details'
  }
}
function replaceSnapshot(index: number, task: Task) {
  invalidateDelivery(task)
  const next = tasks.value.slice()
  if (index < 0) next.unshift(task)
  else next[index] = task
  tasks.value = next
  if (overview.value) {
    listDirty.value = true
    overview.value = { ...overview.value, rows: overview.value.rows.map(row => row.id === task.id ? asSummary(task) : row) }
  }
}
const nextCheck = new WeakMap<Task, number>()
let pollTimer: number | undefined
let polling = false
function canCheck(task: Task) {
  if (loading.value || document.hidden) return false
  if (modal.value === 'details') return task.id === taskId.value && !detailPanel.value?.hasPendingAction
  return modal.value === null && page.value !== 'templates'
}
watch(() => [modal.value, detailPanel.value?.hasPendingAction, loading.value], () => {
  if (updates.pending.size) checkDueTasks()
}, { flush: 'post' })
async function checkDueTasks() {
  if (polling || listPending.value || document.hidden) return
  if (overview.value && !modal.value && page.value !== 'templates') {
    polling = true
    const id = reloadId
    try {
      const { token } = await request<{ token: string }>('task-changes')
      if (id === reloadId && !listPending.value && !modal.value && token !== overview.value?.token) await load(undefined, true)
    } catch {
      // Keep the last complete page on a temporary outage. The next interval will retry.
    } finally { polling = false }
    return
  }
  const current = detail.value
  if (overview.value && modal.value === 'details' && current && updates.affectsFamily(current) && canCheck(current)) {
    const generation = reloadId
    polling = true
    try {
      const family = await updates.freshFamily(current.id, current.version)
      if (generation !== reloadId || detail.value !== current || !canCheck(current)) return
      const refreshed = family.find(t => t.id === current.id)!
      tasks.value = family.map(t => t === refreshed && t.version === current.version ? current : t)
      checkApplications(family)
      if (refreshed.version > current.version) verified(current.id)
      family.forEach(updates.acknowledge)
      listDirty.value = true
    } catch {
      // Keep the notification until an authoritative family read succeeds.
    } finally { polling = false }
    return
  }
  const now = Date.now()
  const due = tasks.value.filter(task => (dueForCheck(task, now) || (updates.pending.has(task.id) && !unverified.value.has(task.id)))
    && (nextCheck.get(task) ?? 0) <= now && canCheck(task))
  if (!due.length) return
  polling = true
  const generation = reloadId
  try {
    // Limit each pass and rotate overdue tasks so one slow service cannot start a request storm.
    due.sort((a, b) => (nextCheck.get(a) ?? 0) - (nextCheck.get(b) ?? 0))
    await Promise.all(due.slice(0, 3).map(async task => {
      try {
        const fresh = await request<Task>('tasks/' + encodeURIComponent(task.id))
        nextCheck.set(task, Date.now() + 2000)
        const index = tasks.value.indexOf(task)
        if (generation !== reloadId || index < 0 || !canCheck(task)) return
        if (validSnapshot(fresh, task) && fresh.version > task.version) {
          replaceSnapshot(index, fresh)
          verified(task.id)
          updates.acknowledge(fresh)
        }
      } catch {
        nextCheck.set(task, Date.now() + 15000)
      }
    }))
  } finally { polling = false }
}
onMounted(() => {
  load()
  pollTimer = window.setInterval(checkDueTasks, 2500)
  document.addEventListener('visibilitychange', checkDueTasks)
})
onBeforeUnmount(() => {
  ++reloadId
  ++opening
  cancelSearch()
  listingRequest?.abort()
  window.clearInterval(pollTimer)
  document.removeEventListener('visibilitychange', checkDueTasks)
})
</script>

<template>
  <div class="shell" @keydown.esc="showMenu = false">
    <button v-if="showMenu" class="menu-scrim" aria-label="关闭导航" @click="showMenu = false"></button>
    <aside :class="{ open: showMenu }">
      <div class="brand"><img src="/relay.svg" width="36" height="36" alt=""/>RelayDesk
        <button class="icon-btn mobile" aria-label="关闭导航" @click="showMenu = false"><X/></button>
      </div>
      <nav aria-label="工作区">
        <h3>工作区</h3>
        <button :class="{ chosen: page === 'tasks' && channel === 'ALL' }" @click="navigate('tasks')">
          <ListChecks/> 群发任务
        </button>
        <button :class="{ chosen: page === 'templates' }" @click="navigate('templates')">
          <FileText/> 消息模板
        </button>
        <button :class="{ chosen: page === 'insights' }" @click="navigate('insights')">
          <ChartColumn/> 投递分析
        </button>
        <h3>投递通道</h3>
        <button v-for="c in channelIds" :key="c" :class="{ chosen: page === 'tasks' && channel === c }" @click="navigate('tasks', c)">
          <component :is="channels[c].icon"/> {{ channels[c].name }} <small>{{ c }}</small>
        </button>
      </nav>
      <div class="aside-base">
        <button class="guide" @click="modal = 'help'; showMenu = false">
          <ShieldCheck :size="22"/>
          <strong>安全模拟环境</strong>
          <span>仅使用虚拟收件人，所有消息均在本地模拟投递。</span>
          <b>查看规则 <ArrowRight :size="14"/></b>
        </button>
      </div>
    </aside>
    <main>
      <header class="topbar">
        <button class="icon-btn mobile" aria-label="显示导航" @click="showMenu = true"><Menu/></button>
        <strong>多渠道消息投递沙箱</strong>
        <div class="tools">
          <span class="mode"><i></i>本地模拟</span>
          <ActorPicker v-model="actor" :disabled="loading || !!modal"/>
          <button class="icon-btn" title="刷新数据" aria-label="刷新数据" :disabled="loading" @click="load()">
            <RefreshCw :class="{ spin: loading }"/>
          </button>
          <button class="icon-btn" title="模拟规则" aria-label="模拟规则" @click="modal = 'help'"><CircleHelp/></button>
        </div>
      </header>
      <div class="workspace">
        <div class="heading">
          <div>
            <h1>{{ title }}</h1>
            <p>{{ pages[page].description }}</p>
          </div>
          <button v-if="canCreate(actor)" class="btn primary" :disabled="!templates.length" @click="newTask()"><Plus/>新建任务</button>
        </div>
        <p v-if="!canCreate(actor) && page !== 'insights'" class="actor-hint">如需新建任务或管理分组，请切换为「创建人」或「管理员」。</p>
        <div v-if="error" class="notice error" role="alert">
          <CircleAlert :size="17"/> {{ error }} <button class="text-btn" @click="load()">重试</button>
        </div>
        <p v-if="overview?.pending" class="notice external-update" role="status">
          正在核验历史任务，还剩 {{ overview.pending }} 条。当前只列出已核验的任务，完成后会自动更新。
        </p>
        <IsolationNotice v-if="isolation.count" :key="isolation.read" :count="isolation.count" :loading="loading" @refresh="load()"/>
        <div v-if="updates.pending.size && !modal" class="notice external-update" role="status">
          其他标签页有任务更新。<button class="text-btn" :disabled="loading" @click="load()">刷新任务列表</button>
        </div>
        <div v-if="page === 'tasks'" class="metrics">
          <button v-for="m in counts" :key="m.id" :class="['metric', m.id, { active: stage === m.id && channel === 'ALL' && !query }]"
            :aria-pressed="stage === m.id && channel === 'ALL' && !query" @click="navigate('tasks','ALL',m.id)">
            <span>{{ m.label }}</span><strong>{{ ready ? m.count : '–' }}</strong>
            <i><component :is="m.icon" /></i>
          </button>
        </div>

        <template v-if="page === 'insights'">
          <DeliveryInsights v-if="ready" :tasks="tasks" :remote="!!overview" :revision="reportRevision"
            @reported="lastReportToken = $event"
            :local-revision="localReportRevision"
            :report-token="overview?.reportToken" :pending-deliveries="pendingDeliveries"
            :isolated="isolation.count" :verifying="!!overview?.pending" @open="openTask"/>
          <div v-else-if="loading" class="empty"><RefreshCw class="spin"/><strong>正在加载</strong></div>
          <SchedulerHealth/>
        </template>
        <section v-else :class="{ board: page === 'tasks' }">
          <header class="board-head">
            <h2 v-if="page === 'tasks'">任务列表</h2>
            <div class="filters">
              <label class="search">
                <Search :size="17"/>
                <input type="search" v-model="query" :placeholder="page === 'tasks' ? '搜索任务名称或编号' : '搜索模板名称或内容'" aria-label="搜索"/>
              </label>
              <select v-model="channel" aria-label="投递通道">
                <option value="ALL">全部通道</option>
                <option v-for="c in channelIds" :key="c" :value="c">{{ channels[c].name }}</option>
              </select>
              <select v-if="page === 'tasks'" v-model="stage" aria-label="任务状态">
                <option value="ALL">全部状态</option>
                <option value="AUDIT">待审核</option>
                <option v-for="(label, name) in stages" :key="name" :value="name">{{ label }}</option>
              </select>
            </div>
          </header>
          <div class="empty" v-if="!ready || (page === 'tasks' && changingFilter) || !(page === 'tasks' ? rows : filteredTemplates).length">
            <RefreshCw class="spin" v-if="listPending"/><Inbox v-else/>
            <strong>{{ listPending ? '正在加载' : !ready || (page === 'tasks' && changingFilter) ? '数据暂不可用' : hasFilters ? '没有符合条件的结果' : page === 'tasks' ? '暂无群发任务' : '暂无可用模板' }}</strong>
            <button v-if="ready && hasFilters" class="text-btn" @click="navigate(page)">清空筛选</button>
            <button v-else-if="ready && page === 'tasks' && templates.length && canCreate(actor)" class="text-btn" @click="newTask()">创建第一条任务</button>
          </div>
          <template v-else-if="page === 'tasks'">
            <table>
              <thead>
                <tr><th>任务名称</th><th>投递通道</th><th>收件人</th><th>任务状态</th><th>创建时间</th><th>操作</th></tr>
              </thead>
              <tbody>
                <tr v-for="task in rows" :key="task.id" @click="openTask(task.id)">
                  <td class="task-title">
                    <strong :title="task.title">{{ task.title }}</strong>
                    <small :title="task.id">{{ task.id }}</small>
                  </td>
                  <td class="task-channel"><ChannelIcon :channel="task.channel"/>{{ channels[task.channel].name }}</td>
                  <td class="task-count">{{ task.recipientCount }} <span>人</span></td>
                  <td class="task-stage">
                    <span v-if="unverified.has(task.id)" class="badge PENDING">待核对</span>
                    <span v-else :class="['badge',task.status]">{{ stages[task.status] }}</span>
                  </td>
                  <td class="task-time">
                    {{ localTime(task.createdAt) }}
                    <time v-if="!unverified.has(task.id) && task.status === 'SCHEDULED' && task.scheduledAt" :datetime="task.scheduledAt"
                      :title="'计划发送时间（本机）' + localTime(task.scheduledAt, true)">
                      定时 {{ localTime(task.scheduledAt, true).slice(5) }}
                    </time>
                  </td>
                  <td class="task-open"><button class="text-btn" :aria-label="'查看 ' + task.title" @click.stop="openTask(task.id)">详情 <ChevronRight :size="15"/></button></td>
                </tr>
              </tbody>
            </table>
            <footer class="paging">
              <span>共 {{ totalRows }} 条</span>
              <button class="icon-btn" :disabled="currentPage === 1" aria-label="上一页" @click="currentPage--"><ChevronLeft/></button>
              <b>{{ currentPage }} / {{ numPages }}</b>
              <button class="icon-btn" :disabled="currentPage === numPages" aria-label="下一页" @click="currentPage++"><ChevronRight/></button>
            </footer>
          </template>
          <div v-else class="templates">
            <article v-for="item in filteredTemplates" :key="item.id">
              <div class="line"><ChannelIcon :channel="item.channel"/><span>{{ channels[item.channel].name }} · {{ item.channel }}</span>
                <span class="template-version">V{{ item.version }}</span>
              </div>
              <h2>{{ item.name }}</h2>
              <small v-if="item.dateVariable" class="catalog-variable">需填写{{ item.dateVariable.label }}</small>
              <p>{{ item.content }}</p>
              <button v-if="canCreate(actor)" class="text-btn" @click="newTask(item.id)">使用模板 <ArrowRight :size="16"/></button>
            </article>
          </div>
        </section>
      </div>
    </main>
    <TaskForm v-if="modal === 'new' || modal === 'edit'" :actor="actor" :templates="templates" :initial-id="templateId"
      :initial-channel="channel" :draft="modal === 'edit' ? detail : undefined" :loading="loading" :load-error="error"
      :previous-version="modal === 'edit' ? previousVersion : undefined"
      :external-update="modal === 'edit' && updates.pending.has(taskId)"
      :storage-unavailable="storageUnavailable" @writing="trackWrite"
      @close="closeForm" @created="save($event, true)" @edited="edited" @conflict="load"/>
    <TaskDetails v-if="modal === 'details' && detail" ref="detailPanel" v-model:actor="actor" :key="detail.id" :task="detail" :templates="templates"
      :source-task="sourceTask" :retry-task="retryTask" :loading="loading" :load-error="error"
      :external-update="updates.pending.has(detail.id) || updates.affectsFamily(detail)"
      :remote="!!overview" :read-family="updates.freshFamily" @application-saved="applicationSaved"
      :link-error="failedLink?.message" @retry-link="failedLink && openTask(failedLink.id)"
      :previous-version="previousVersion" :revision-task="revisionTask" :attempts="attempts"
      :unverified="unverified.has(detail.id)" :pending-since="unverified.get(detail.id)?.since"
      :pending-application="unverified.get(detail.id)?.application" @checked-application="checkedApplication"
      :storage-unavailable="storageUnavailable" @writing="trackWrite" @uncertain="markUnverified"
      @close="modal = null" @edit="modal = 'edit'" @changed="save" @conflict="load" @open="openTask"
      @created="(task, family) => save(task, true, family)"/>
    <Panel v-if="modal === 'help'" compact title="模拟投递规则" @close="modal = null">
      <div class="rules">
        <h3>演示身份</h3>
        <p>身份切换仅模拟操作分工，不作真实登录验证。创建人和管理员可建任务、维护分组。创建任务的身份负责提交和投递。管理员也能取消任务。</p>
        <p>请手动切换为初审员、复核员完成两级审核。管理员可参与其中一级，任何身份都不能审核自己创建的任务或包办两级审核。</p>
        <h3>从草稿到回执</h3>
        <p>保存草稿后，可继续编辑。确认提交初审后，分别确认初审与复核结果。两次审核都可以填写意见并驳回。复核通过后还需选择模拟发送或定时发送。</p>
        <h3>定时发送</h3>
        <p>复核通过后可选择本机未来时间。服务每轮检查后等待 2 秒，有积压时一轮最多处理 5 批，重启后同样按任务的延迟策略处理。延迟未超过上限时仍可自动投递，也可在投递前撤销定时。</p>
        <h3>超时与人工确认</h3>
        <p>超过最大延迟后不能撤销定时。系统按任务策略将其标记为「已过期」或「待人工确认」，并清除排期。只有创建该任务的身份能恢复待发送，之后还需手动模拟发送或重新排期。创建人和管理员也可取消待人工确认的任务。</p>
        <h3>正文有效期</h3>
        <p>调研截止日期和活动日期按 UTC 计算。次日 00:00 起，即使仍在允许延迟的时间内，未完成审核、待发送、已排期或待人工确认的任务也会过期，不再投递。普通草稿可编辑日期后再提交。</p>
        <h3>驳回后修订</h3>
        <p>普通任务被驳回后保留原件和意见，创建修订草稿并修改后重新审核。失败重试任务不支持修订。</p>
        <p>打开「修订对比」可核对标题、通道、模板版本、正文和收件人变化。调研修订稿需补齐截止日期后才能提交初审。</p>
        <h3>模板日期与版本</h3>
        <p>新建或改用调研、活动模板时，请选择今天（UTC）或之后的日期。旧版普通草稿只改名称或收件人会保留原文。填写或修改日期后，预览将采用当前版本的模板。</p>
        <h3>虚拟收件人</h3>
        <p>每次可输入 1 至 100 项，编号范围为 demo-001 至 demo-999。重复编号会自动合并。</p>
        <h3>模拟结果</h3>
        <p>demo-013 和 demo-099 会被拦截。尾号为 0 的编号首次投递失败。另有三个通道演练编号，其他编号首次送达。所有通道均不会向外部发送消息。</p>
        <p>用 demo-991、demo-992、demo-993 比较通道。短信依次为临时失败、送达、持续失败，邮件依次为持续失败、临时失败、送达，RCS 依次为送达、持续失败、临时失败。</p>
        <h3>投递分析与回执</h3>
        <p>投递分析分别统计已完成的首发与重试。过期任务单独列出，未投递和拦截人次均不进入送达率。打开已完成或已过期任务的「收件人与回执」，可按当前筛选导出 CSV。过期记录时间为系统处理时间（UTC）。</p>
        <h3>重试失败项</h3>
        <p>重试仅面向原任务发送失败的收件人。实际重试投递一次后不能再次重试。临时失败会恢复，持续失败和编号能被 20 整除的仍会失败。</p>
        <h3>重新申请</h3>
        <p>尚未投递的重试被驳回或取消后，创建人可重新申请，沿用原文和失败名单。模板日期已过时无法重新申请重试。</p>
        <p>已取消的修订可保留修改重新申请。已驳回的修订则从该版本继续修订。新草稿都要重新提交初审。原件会打开最新申请，可在详情中查看历次申请。</p>
      </div>
      <template #footer><button class="btn primary" @click="modal = null"><Check/>知道了</button></template>
    </Panel>
  </div>
</template>
