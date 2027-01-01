<script setup lang="ts">
import { en, t } from './i18n'
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ChevronRight, CircleCheck, Download, Inbox, Info, RotateCcw } from '@lucide/vue'
import ChannelIcon from './ChannelIcon.vue'
import { deliveryReport, outstandingCsv, readReport, type Report } from './deliveryReport'
import { channels, localTime, fetchJson, taskTitle, type Channel, type Task } from './relay'

const props = defineProps<{
  tasks: Task[], remote: boolean, revision: number, localRevision: number, isolated: number, verifying: boolean
  reportToken?: string, pendingDeliveries: { id: string, channel: Channel }[]
}>()
const emit = defineEmits<{ open: [id: string], reported: [token: string | null] }>()
const selected = ref<Channel | 'ALL'>('ALL')
const pendingDelivery = computed(() => props.pendingDeliveries.find(item =>
  selected.value === 'ALL' || selected.value === item.channel))
const serverReport = shallowRef<Report>()
const hasReport = computed(() => !props.remote || !!serverReport.value)
const appliedRevision = ref(props.localRevision)
const appliedDay = ref(Math.floor(Date.now() / 86_400_000))
const retryDelays = [2000, 5000, 15000]
const pending = ref(false)
const reportError = ref('')
const exportError = ref('')
const expanded = ref('')
// A completed message can become ineligible for retry at midnight without any task write.
const utcDay = ref(appliedDay.value)
// A local write or a date boundary can invalidate both recipients and follow-up advice.
const stale = computed(() => props.remote && (appliedRevision.value !== props.localRevision || appliedDay.value !== utcDay.value))
let midnight: number
function updateDay() {
  window.clearTimeout(midnight)
  const now = Date.now()
  utcDay.value = Math.floor(now / 86_400_000)
  midnight = window.setTimeout(updateDay, (utcDay.value + 1) * 86_400_000 - now)
}
updateDay()
document.addEventListener('visibilitychange', updateDay)
onBeforeUnmount(() => {
  window.clearTimeout(midnight)
  document.removeEventListener('visibilitychange', updateDay)
})
const report = computed(() => props.remote ? serverReport.value ?? deliveryReport([]) :
  deliveryReport(props.tasks, selected.value, props.isolated, utcDay.value))
const advicePaused = computed(() => !!pendingDelivery.value || stale.value || !!reportError.value)
const exportPaused = computed(() => advicePaused.value || props.verifying || !!report.value.isolated || !!props.isolated)
// Only a change of scope supersedes a response. While a report for this scope is
// running, combine any number of changes into one subsequent read.
watch([selected, () => props.remote, utcDay], ([channel, remote, day], previous, onCleanup) => {
  reportError.value = exportError.value = ''
  if (channel !== previous?.[0]) expanded.value = ''
  if (!remote || channel !== previous?.[0]) serverReport.value = undefined
  pending.value = false
  if (!remote) return

  let current = true
  let queued = false
  let retryTimer: number | undefined
  let retries = 0
  let servedToken: string | null = null
  let servedRevision = -1
  function covered() {
    return !reportError.value && !!props.reportToken && servedToken === props.reportToken &&
      servedRevision === props.revision && appliedRevision.value === props.localRevision
  }
  async function refresh() {
    if (covered()) return
    window.clearTimeout(retryTimer)
    if (pending.value) {
      queued = true
      return
    }
    pending.value = true
    do {
      queued = false
      const local = props.localRevision
      const revision = props.revision
      try {
        const { data: result, headers } = await fetchJson<Report>('delivery-report' + (channel === 'ALL' ? '' : '?channel=' + channel))
        if (!current) return
        serverReport.value = readReport(result)
        servedToken = headers.get('X-Relay-Report-Token')
        emit('reported', servedToken)
        servedRevision = revision
        appliedDay.value = day
        appliedRevision.value = local
        retries = 0
        reportError.value = exportError.value = ''
      } catch (e) {
        if (!current) return
        reportError.value = (e as Error).message
      }
    } while (queued && !covered())
    pending.value = false
    if (reportError.value && retries < retryDelays.length) {
      retryTimer = window.setTimeout(refresh, retryDelays[retries++])
    }
  }
  const stop = watch([() => props.revision, () => props.localRevision, () => props.reportToken], refresh, { immediate: true })
  onCleanup(() => {
    current = false
    window.clearTimeout(retryTimer)
    stop()
  })
}, { immediate: true })

function downloadRemaining() {
  if (exportPaused.value) return
  exportError.value = ''
  try {
    const file = new Blob([outstandingCsv(report.value)], { type: 'text/csv;charset=utf-8' })
    const link = document.createElement('a')
    const url = URL.createObjectURL(file)
    link.href = url
    link.download = 'relaydesk-remaining-' + selected.value + '.csv'
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch (e) { exportError.value = (e as Error).message }
}
const total = computed(() => report.value.total)
const retry = computed(() => report.value.retry)
const expired = computed(() => report.value.expired)
function taskUnit(count: number, original = false) {
  return t(original ? '个首发任务' : '个任务', { s: count === 1 ? '' : 's' })
}
function attempts(n: number) {
  return t('{n} 人次', { n, s: n === 1 ? '' : 's' })
}
const recipientUnit = computed(() => en.value ? '' : ' 人次')
const expiredGroups = computed(() => [
  { title: t('过期首发'), metric: 'expiredInitial', ...expired.value.initial },
  { title: t('过期重试'), metric: 'expiredRetry', ...expired.value.retry },
])
const scope = computed(() => selected.value === 'ALL' ? t('全部通道') : channels[selected.value].name)
function rate(count: number, attempted: number) {
  return attempted ? (Math.round(1000 * count / attempted) / 10).toFixed(1) + '%' : '—'
}
function share(count: number, attempted: number) {
  return (attempted ? 100 * count / attempted : 0) + '%'
}
const portions = computed(() => {
  const { delivered, recovered, remaining } = total.value
  return [
    { id: 'delivered', name: t('首次送达'), count: delivered },
    { id: 'recovered', name: t('重试恢复'), count: recovered },
    { id: 'remaining', name: t('仍未送达'), count: remaining },
  ] as const
})
const emptyTitle = computed(() => {
  if (!total.value.tasks) return t('暂无已完成的首发任务')
  if (!total.value.attempted) return t('暂无实际投递记录')
  return t('已全部送达')
})
</script>

<template>
  <div v-if="reportError" class="notice error" role="alert">
    {{ t('未能更新分析。{error} 请点击顶栏刷新数据。', { error: t(reportError) }) }}
  </div>
  <p v-if="pendingDelivery" class="notice external-update" role="status">
    {{ t('{channel}投递结果待核对，已暂停当前范围的名单导出和跟进建议。', { channel: channels[pendingDelivery.channel].name }) }}
    <button type="button" class="text-btn" @click="emit('open', pendingDelivery.id)">{{ t('核对投递任务') }}</button>
  </p>
  <p v-else-if="serverReport && (stale || reportError)" class="notice external-update" role="status">
    {{ t('当前仅供查看，统计于 {time}。更新前暂停导出和跟进建议。', { time: localTime(serverReport.observedAt, true) }) }}
  </p>
  <p v-else-if="pending && serverReport" class="notice external-update" role="status">
    {{ t('正在更新，当前展示和导出的是 {time} 的统计结果。', { time: localTime(serverReport.observedAt, true) }) }}
  </p>
  <div class="delivery-insights" :aria-busy="pending">
    <div class="overview">
      <div v-if="!hasReport" class="empty board" role="status">
        <strong>{{ scope }}</strong>
        <span>{{ t(pending ? '正在核对投递结果…' : '暂时无法读取统计，可切换通道或刷新数据。') }}</span>
      </div>
      <section v-else class="summary board" :aria-label="t('送达概览')" aria-live="polite">
        <div class="section-title">
          <h2>{{ t('送达概览') }}</h2>
          <span>{{ scope }} · <b data-metric="tasks">{{ total.tasks }}</b> {{ taskUnit(total.tasks, true) }}</span>
        </div>
        <div class="breakdown">
          <div class="ring" :class="{ blank: !total.attempted }" :style="{
            '--first': share(total.delivered, total.attempted),
            '--sent': share(total.delivered + total.recovered, total.attempted),
          }">
            <div>
              <span>{{ t('送达率') }}</span>
              <strong data-metric="rate">{{ rate(total.delivered + total.recovered, total.attempted) }}</strong>
            </div>
          </div>
          <dl class="legend">
            <div v-for="part in portions" :key="part.id" :class="part.id">
              <dt>{{ part.name }}</dt>
              <dd>
                <strong :data-metric="part.id">{{ part.count }}</strong>
                <span :data-metric="part.id === 'delivered' ? 'firstRate' : undefined">{{ rate(part.count, total.attempted) }}</span>
              </dd>
            </div>
          </dl>
        </div>
        <dl class="totals">
          <div><dt>{{ t('首发尝试') }}</dt><dd><strong data-metric="attempted">{{ total.attempted }}</strong>{{ recipientUnit }}</dd></div>
          <div><dt>{{ t('首发失败') }}</dt><dd><strong data-metric="failed">{{ total.failed }}</strong>{{ recipientUnit }}</dd></div>
          <div><dt>{{ t('首发拦截') }}</dt><dd><strong data-metric="blocked">{{ total.blocked }}</strong>{{ recipientUnit }}</dd></div>
        </dl>
      </section>

      <section class="comparison board" :aria-label="t('通道对比')">
        <div class="section-title">
          <h2>{{ t('通道对比') }}</h2>
          <button type="button" class="reset" :aria-pressed="selected === 'ALL'" @click="selected = 'ALL'">{{ t('全部通道') }}</button>
        </div>
        <div class="channel-list">
          <button v-for="item in report.channels" :key="item.channel" type="button"
            :aria-label="t('筛选{channel}', { channel: channels[item.channel].name })" :aria-pressed="selected === item.channel"
            :aria-describedby="'delivery-' + item.channel" @click="selected = item.channel">
            <ChannelIcon :channel="item.channel"/>
            <span class="channel-summary" :id="'delivery-' + item.channel">
              <strong>{{ channels[item.channel].name }}</strong>
              <span v-if="hasReport">{{ attempts(item.attempted) }}</span>
              <b v-if="hasReport">{{ rate(item.delivered + item.recovered, item.attempted) }}</b>
              <span v-if="hasReport" class="track" aria-hidden="true">
                <i class="delivered" :style="{ width: share(item.delivered, item.attempted) }"></i>
                <i class="recovered" :style="{ width: share(item.recovered, item.attempted) }"></i>
                <i class="remaining" :style="{ width: share(item.remaining, item.attempted) }"></i>
              </span>
            </span>
          </button>
        </div>
      </section>
    </div>

    <template v-if="hasReport">
    <section class="retry-overview board" :aria-label="t('已完成重试')">
      <div class="retry-title">
        <RotateCcw :size="18" aria-hidden="true"/>
        <h2>{{ t('已完成重试') }}</h2>
        <span><b data-metric="retryTasks">{{ retry.tasks }}</b> {{ taskUnit(retry.tasks) }}</span>
      </div>
      <dl class="totals">
        <div><dt>{{ t('实际尝试') }}</dt><dd><strong data-metric="retryAttempted">{{ retry.attempted }}</strong>{{ recipientUnit }}</dd></div>
        <div><dt>{{ t('重试送达') }}</dt><dd><strong data-metric="retryDelivered">{{ retry.delivered }}</strong>{{ recipientUnit }}</dd></div>
        <div><dt>{{ t('重试失败') }}</dt><dd><strong data-metric="retryFailed">{{ retry.failed }}</strong>{{ recipientUnit }}</dd></div>
      </dl>
    </section>

    <p class="method">
      <Info :size="15" aria-hidden="true"/>
      <span>{{ t('按已完成的首发任务统计人次，修订计入首发，同一收件人在不同任务中分别计数。送达率为首次送达与重试恢复之和除以首发尝试，拦截不计入分母。重试恢复仅匹配同通道的首发失败项，按原任务和完整收件人编号去重。通道差异来自演练规则和名单，使用 demo-991 至 demo-993 可对比各通道的模拟失败原因。') }}</span>
    </p>

    <section class="unresolved task-list board" :aria-label="t('仍未送达的任务')">
      <div class="section-title remaining-title">
        <h2>{{ t('仍未送达的任务') }}</h2>
        <span>{{ report.unresolved.length }} {{ taskUnit(report.unresolved.length) }} · {{ attempts(total.remaining) }}</span>
        <button v-if="total.remaining" type="button" class="btn" :disabled="exportPaused"
          @click="downloadRemaining"><Download :size="15"/>{{ t('导出未送达名单') }}</button>
      </div>
      <p v-if="verifying" class="expiry-method">{{ t('历史任务核验中，完成后可导出汇总名单。') }}</p>
      <p v-else-if="report.isolated || isolated" class="expiry-method">{{ t('有异常记录待核对，汇总名单可能不完整，暂时无法导出。') }}</p>
      <p v-else-if="exportError" class="notice error" role="alert">{{ t(exportError) }}</p>
      <template v-if="report.unresolved.length">
        <div class="row-layout columns" aria-hidden="true">
          <span>{{ t('首发任务') }}</span><span>{{ t('首发失败') }}</span><span>{{ t('重试恢复') }}</span><span>{{ t('仍未送达') }}</span><span>{{ t('操作') }}</span>
        </div>
        <ul>
          <li v-for="entry in report.unresolved" :key="entry.task.id" class="row-layout task-row unresolved-row" :data-task-id="entry.task.id">
            <div class="task">
              <ChannelIcon :channel="entry.task.channel"/>
              <div>
                <strong :title="taskTitle(entry.task)">{{ taskTitle(entry.task) }}</strong>
                <small>{{ channels[entry.task.channel].name }} · {{ entry.task.id }}</small>
              </div>
            </div>
            <span><small>{{ t('首发失败') }}</small>{{ entry.failed }}</span>
            <span><small>{{ t('重试恢复') }}</small>{{ entry.recovered }}</span>
            <span class="outstanding"><small>{{ t('仍未送达') }}</small>
              <button type="button" class="show-members" :aria-label="t('查看未送达名单 {title}', { title: taskTitle(entry.task) })"
                :aria-expanded="expanded === entry.task.id" @click="expanded = expanded === entry.task.id ? '' : entry.task.id">
                {{ t('{n} 人', { n: entry.remaining }) }} <ChevronRight :size="14"/>
              </button>
            </span>
            <button type="button" class="text-btn" :aria-label="t('查看原任务 {title}', { title: taskTitle(entry.task) })" @click="emit('open', entry.task.id)">
              {{ t('查看原任务') }} <ChevronRight :size="15"/>
            </button>
            <div v-if="expanded === entry.task.id" class="remaining-members">
              <template v-if="entry.recipientOverrides && Object.keys(entry.recipientOverrides).length">
                <p>{{ t('统计于 {time}', { time: localTime(report.observedAt, true) }) }}</p>
                <p v-for="(id, i) of entry.recipients" :key="i">
                  <code>{{ id }}</code> {{ t('最近实际投递编号 {id}', { id: (entry.recipientOverrides[id] ?? entry).lastDeliveryId }) }}
                  <span v-if="!advicePaused"> · {{ t((entry.recipientOverrides[id] ?? entry).followUp) }}</span>
                </p>
              </template>
              <template v-else>
                <strong v-if="!advicePaused">{{ t(entry.followUp) }}</strong>
                <p>{{ t('最近实际投递编号 {id}', { id: entry.lastDeliveryId }) }} · {{ t('统计于 {time}', { time: localTime(report.observedAt, true) }) }}</p>
                <code v-for="(id, i) of entry.recipients" :key="i">{{ id }}</code>
              </template>
            </div>
          </li>
        </ul>
      </template>
      <div v-else class="state" role="status">
        <CircleCheck v-if="total.attempted" class="complete" :size="31"/>
        <Inbox v-else :size="31"/>
        <strong>{{ emptyTitle }}</strong>
        <p v-if="total.attempted">{{ t('当前范围内的 {n} 人次均已送达。', { n: total.attempted }) }}</p>
        <p v-else-if="selected !== 'ALL'">{{ t('可切换到其他通道查看投递结果。') }}</p>
        <p v-else>{{ t('完成模拟发送后，可在这里查看投递结果。') }}</p>
      </div>
    </section>

    <section class="expired task-list board" :class="{ priority: !total.tasks && expired.entries.length }" :aria-label="t('过期任务')">
      <div class="section-title">
        <h2>{{ t('过期任务') }}</h2>
        <span>{{ scope }} · {{ expired.entries.length }} {{ taskUnit(expired.entries.length) }}</span>
      </div>
      <div class="expired-summary">
        <div v-for="group in expiredGroups" :key="group.metric" class="expired-group">
          <div>
            <h3>{{ group.title }}</h3>
            <span><b :data-metric="group.metric + 'Tasks'">{{ group.tasks }}</b> {{ taskUnit(group.tasks) }}</span>
          </div>
          <dl>
            <div><dt>{{ t('未投递') }}</dt><dd><strong :data-metric="group.metric + 'NotSent'">{{ group.notSent }}</strong>{{ recipientUnit }}</dd></div>
            <div><dt>{{ t('已拦截') }}</dt><dd><strong :data-metric="group.metric + 'Blocked'">{{ group.blocked }}</strong>{{ recipientUnit }}</dd></div>
          </dl>
        </div>
      </div>
      <p class="expiry-method">{{ t('过期记录单独统计，未投递与拦截人次均不计入送达率、失败或重试恢复。') }}</p>
      <template v-if="expired.entries.length">
        <div class="row-layout columns" aria-hidden="true">
          <span>{{ t('任务名称') }}</span><span>{{ t('任务类型') }}</span><span>{{ t('未投递') }}</span><span>{{ t('已拦截') }}</span><span>{{ t('操作') }}</span>
        </div>
        <ul>
          <li v-for="entry in expired.entries" :key="entry.task.id" class="row-layout task-row expired-row" :data-task-id="entry.task.id">
            <div class="task">
              <ChannelIcon :channel="entry.task.channel"/>
              <div>
                <strong :title="taskTitle(entry.task)">{{ taskTitle(entry.task) }}</strong>
                <small>{{ channels[entry.task.channel].name }} · {{ entry.task.id }}</small>
              </div>
            </div>
            <span><small>{{ t('任务类型') }}</small>{{ t(entry.task.sourceTaskId ? '重试' : '首发') }}</span>
            <span><small>{{ t('未投递') }}</small>{{ entry.notSent }}</span>
            <span><small>{{ t('已拦截') }}</small>{{ entry.blocked }}</span>
            <button type="button" class="text-btn" :aria-label="t('查看过期任务 {title}', { title: taskTitle(entry.task) })" @click="emit('open', entry.task.id)">
              {{ t('查看详情') }} <ChevronRight :size="15"/>
            </button>
          </li>
        </ul>
      </template>
      <p v-else class="expired-empty">{{ t('暂无过期任务') }}</p>
    </section>
    </template>
  </div>
</template>

<style scoped>
.delivery-insights {
  --first-color: #595fe7;
  --recovery-color: #15b89b;
  --failure-color: #f27b76;
  --pad: clamp(18px, 1.9vw, 26px);
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  font-size: 13px;
  color: var(--sub);
}
.overview { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(325px, 1fr); gap: 20px }
.summary, .comparison { display: flex; flex-direction: column; padding: 18px var(--pad) 20px }
.section-title { display: flex; justify-content: space-between; align-items: center; gap: 8px; min-height: 31px }
.section-title span { font-size: 12px }
.section-title b { font-weight: 600 }
.breakdown { display: flex; align-items: center; gap: clamp(20px, 3.2vw, 52px); padding: 21px 0 24px; flex: 1 }
.ring {
  width: clamp(125px, 11vw, 158px);
  aspect-ratio: 1;
  border-radius: 50%;
  flex-shrink: 0;
  display: grid;
  padding: 13px;
  background: conic-gradient(var(--first-color) 0 var(--first), var(--recovery-color) var(--first) var(--sent), var(--failure-color) var(--sent) 100%);
}
.ring.blank { background: #e9edf6 }
.ring > div {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-direction: column;
  gap: 3px;
  border-radius: 50%;
  background: white;
  font-size: 12px;
}
.ring strong { font-size: clamp(20px, 1.9vw, 27px); color: var(--ink); letter-spacing: -.7px; font-weight: 660 }
dl, dd, ul { margin: 0; padding: 0 }
.legend { flex: 1; min-width: 0 }
.legend > div, .legend dt, .legend dd { display: flex; align-items: center }
.legend > div { justify-content: space-between; gap: 8px; padding: 11px 0 }
.legend > div + div { border-top: 1px solid #eff1f7 }
.legend dt { gap: 9px; color: #485671; white-space: nowrap }
.delivered { --tone: var(--first-color) }
.recovered { --tone: var(--recovery-color) }
.remaining { --tone: var(--failure-color) }
.legend dt::before { content: ''; width: 9px; height: 9px; background: var(--tone); border-radius: 3px }
.legend dd { gap: clamp(10px, 1.5vw, 23px); text-align: right }
.legend dd strong { font-size: 16px; font-weight: 630; color: #26324a }
.legend dd span { width: 53px; font-size: 12px }
.totals { display: grid; grid-template-columns: repeat(3, 1fr); padding-top: 16px; border-top: 1px solid var(--line); font-size: 12px }
.totals > div { text-align: center }
.totals > div + div { border-left: 1px solid var(--line) }
.totals dd { margin-top: 4px }
.totals strong { font-size: 19px; color: var(--ink); font-weight: 630 }
.reset { font-weight: 540; font-size: 12px; color: var(--accent); padding: 7px 11px; border-radius: 7px }
.reset:hover, .reset[aria-pressed=true] { background: var(--soft) }
.channel-list { display: grid; gap: 9px; flex: 1; margin-top: 17px }
.channel-list button {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--line);
  text-align: left;
}
.channel-list button:hover { border-color: #c2c7fa; background: #fafaff }
.channel-list button[aria-pressed=true] { border-color: #989ff4; background: #f6f7ff; box-shadow: inset 0 0 0 1px #e6e8ff }
.channel-summary {
  flex: 1;
  display: grid;
  grid-template-columns: auto 1fr auto;
  align-items: baseline;
  gap: 10px 8px;
  font-size: 12px;
}
.channel-summary strong { font-size: 13px; font-weight: 580; color: #3a4760 }
.channel-summary b { color: var(--ink); font-weight: 620; font-size: 15px }
.track { grid-column: 1/-1; display: flex; height: 6px; background: #edf0f7; border-radius: 5px; overflow: hidden }
.track i { background: var(--tone) }
.retry-overview { display: flex; align-items: center; gap: 20px; margin-top: 16px; padding: 16px var(--pad) }
.retry-title { display: flex; align-items: center; gap: 9px }
.retry-title svg { color: #0e907c }
.retry-title span { margin-left: 4px; font-size: 12px }
.retry-overview .totals { flex: 1; border: 0; padding: 0 }
.retry-overview .totals > div { display: flex; align-items: baseline; justify-content: center; flex-wrap: wrap; gap: 2px 12px }
.retry-overview dd { margin: 0 }
.retry-overview [data-metric="retryDelivered"] { color: #07836d }
.method { display: flex; align-items: flex-start; gap: 7px; font-size: 12px; padding: 14px 2px 18px }
.method svg { margin-top: 3px }
.task-list { order: 1; margin-bottom: 16px }
.task-list .section-title { padding: 19px var(--pad) }
.expired.priority { order: 0 }
.expired-summary {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  margin: 0 var(--pad);
  border: 1px solid #ebe8ee;
  border-radius: 10px;
  background: #fcfafb;
}
.expired-group {
  display: grid;
  grid-template-columns: minmax(78px, .75fr) 2fr;
  align-items: center;
  padding: 14px clamp(14px, 1.6vw, 22px);
  font-size: 12px;
}
.expired-group + .expired-group { border-left: 1px solid #ebe8ee }
.expired-group h3 { margin: 0 0 5px; font-weight: 600; font-size: 14px; color: #7a4c61 }
.expired-group dl { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px; text-align: center }
.expired-group strong { color: var(--ink); font-size: 17px; font-weight: 620 }
.expiry-method { padding: 12px var(--pad) 14px; font-size: 12px }
.expired-empty { border-top: 1px solid var(--line); padding: 18px var(--pad); text-align: center }
.row-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) repeat(3, minmax(80px, 13%)) 108px;
  align-items: center;
  padding: 0 var(--pad);
  gap: 12px;
  text-align: right;
}
.columns { background: #f8f9fc; border-top: 1px solid #eef0f6; font-size: 12px; min-height: 42px }
.columns :first-child { text-align: left }
.task-row { border-top: 1px solid #edf0f5; color: #45516a; min-height: 70px; position: relative; font-size: 14px }
.task-row:hover { background: #fafbff }
.task { display: flex; align-items: center; gap: 12px; text-align: left; min-width: 0 }
.task > div { min-width: 0 }
.task strong, .task small { display: block; overflow: hidden; white-space: nowrap; text-overflow: ellipsis }
.task strong { font-size: 14px; font-weight: 580; color: #26324a }
.task small { color: #7e8ba2; font-size: 11px; margin-top: 4px }
.task-row > span small { display: none }
.outstanding { color: var(--red); font-weight: 630 }
.task-row .text-btn { justify-self: end; min-height: 38px }
.expired-row .text-btn::after { position: absolute; inset: 0; content: '' }
.remaining-title { flex-wrap: wrap }
.remaining-title .btn { font-size: 12px; min-height: 34px }
.show-members { display: inline-flex; gap: 2px; align-items: center; padding: 8px 0; background: none; color: var(--red); font-weight: 630 }
.show-members[aria-expanded=true] svg { transform: rotate(90deg) }
.remaining-members { grid-column: 1/-1; text-align: left; padding: 12px; margin-bottom: 12px; background: #f5f7fc; border-radius: 8px; overflow-wrap: anywhere }
.remaining-members p { font-size: 12px; margin: 4px 0 }
.remaining-members code { display: inline-block; padding: 3px 8px; background: white; margin: 4px 6px 0 0; font-size: 12px; border-radius: 4px }
.state { padding: 32px 16px 42px; text-align: center; border-top: 1px solid var(--line) }
.state svg { color: #8c99b4 }
.state .complete { color: #119d7d }
.state strong { display: block; margin: 10px 0 4px; color: #384663; font-weight: 590; font-size: 15px }
.delivery-insights:lang(en) .section-title,
.delivery-insights:lang(en) .retry-title { flex-wrap: wrap }
.delivery-insights:lang(en) .legend dt { white-space: normal }
.delivery-insights:lang(en) .legend dt::before { flex-shrink: 0 }
.delivery-insights:lang(en) .totals { align-items: end }
.delivery-insights:lang(en) .totals dt { padding-inline: 3px }
.delivery-insights:lang(en) .task-row .text-btn { white-space: normal; text-align: right }
.delivery-insights:lang(en) .task-row > span small { text-align: center }
.delivery-insights:lang(en) .task strong,
.delivery-insights:lang(en) .task small { white-space: normal }
.delivery-insights:lang(en) .task { padding-block: 8px }
.delivery-insights:lang(en) .task-row { overflow-wrap: anywhere }
@media (max-width: 810px) {
  .overview { grid-template-columns: minmax(0, 1fr); gap: 14px }
  .breakdown { justify-content: space-evenly; gap: 16px }
  .legend { max-width: 330px }
  .channel-list { margin-top: 12px; gap: 7px }
  .channel-list button { padding: 10px 12px }
  .row-layout { grid-template-columns: minmax(0, 1fr) repeat(3, 72px) 96px; gap: 8px }
  .retry-overview { display: block; margin-top: 14px }
  .retry-title span { margin-left: auto }
  .retry-overview .totals { margin-top: 14px }
  .expired-summary { grid-template-columns: minmax(0, 1fr) }
  .expired-group + .expired-group { border-left: 0; border-top: 1px solid #ebe8ee }
}
@media (max-width: 620px) {
  .delivery-insights { --pad: 15px }
  .summary, .comparison { padding-block: 12px 15px }
  .section-title h2, .retry-title h2 { font-size: 16px }
  .task-list .section-title { padding-block: 16px }
  .retry-overview .totals > div { display: block }
  .retry-overview dd { margin-top: 4px }
  .columns { display: none }
  .task-row { grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px 6px; padding-block: 13px }
  .task { grid-column: 1/3; gap: 8px }
  .task-row .text-btn { grid-column: 3; grid-row: 1; font-size: 12px }
  .task-row > span { display: flex; flex-direction: column; align-items: center; gap: 4px }
  .task-row > span small { display: block; font-size: 11px; color: var(--sub); font-weight: 400 }
  .method { padding-block: 11px 14px }
}
@media (max-width: 440px) {
  .breakdown { gap: 13px; padding-block: 15px 19px }
  .ring { width: 106px; padding: 10px }
  .ring strong { font-size: 19px }
  .legend dt { gap: 6px; font-size: 12px }
  .legend dd { gap: 4px }
  .legend dd span { width: 46px; font-size: 11px }
  .legend dd strong { font-size: 14px }
  .legend > div { padding: 9px 0; gap: 4px }
  .totals strong { font-size: 17px }
  .channel-list button { gap: 9px }
}
@media (max-width: 400px) {
  .delivery-insights:lang(en) .breakdown { flex-direction: column }
  .delivery-insights:lang(en) .legend { width: 100% }
  .delivery-insights:lang(en) .ring { width: 120px }
  .delivery-insights:lang(en) .expired-group { grid-template-columns: 1fr; gap: 12px }
  .delivery-insights:lang(en) .expired-group > div { display: flex; justify-content: space-between; gap: 6px }
  .delivery-insights:lang(en) .channel-summary { grid-template-columns: minmax(0, 1fr) auto }
  .delivery-insights:lang(en) .channel-summary span:not(.track) { grid-row: 2; grid-column: 1 / -1 }
}
@media (max-width: 350px) {
  .ring { width: 90px; padding: 8px }
  .ring strong { font-size: 17px }
  .legend dd { flex-direction: column; align-items: end; gap: 0 }
}
</style>
