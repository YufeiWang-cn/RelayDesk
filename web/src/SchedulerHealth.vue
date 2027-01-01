<script setup lang="ts">
import { en, t } from './i18n'
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Activity, ChevronDown, CircleAlert, RefreshCw } from '@lucide/vue'
import { localTime, request } from './relay'

const outcomes = [
  ['dispatched', '自动投递'], ['expired', '已过期'], ['held', '转待人工确认'],
  ['changed', '任务已变更'], ['conflicts', '写入冲突'],
] as const
const failures = [
  ['scanFailures', '扫描失败'], ['readFailures', '读取失败'],
  ['processingFailures', '处理失败'], ['restoreFailures', '恢复失败'],
] as const
const counters = [...outcomes, ...failures]
interface Snapshot {
  observedAt: string
  dueChecks: number
  isolatedDueChecks?: number
  oldestDelayMillis: number
  worker: Record<typeof counters[number][0], number> & {
    lastScanAt: string | null
    lastSuccessfulScanAt: string | null
    maxDispatchDelayMillis: number
  }
}

const snapshot = ref<Snapshot>()
const loading = ref(false)
const error = ref('')
const failureCount = computed(() => {
  const worker = snapshot.value?.worker
  return worker ? failures.reduce((sum, [key]) => sum + worker[key], 0) : 0
})

function validTime(value: string | null) {
  return typeof value === 'string' && Number.isFinite(Date.parse(value))
}
function valid(data: Snapshot) {
  const worker = data?.worker
  return worker && validTime(data.observedAt) &&
    (worker.lastScanAt === null || validTime(worker.lastScanAt)) &&
    (worker.lastSuccessfulScanAt === null || validTime(worker.lastSuccessfulScanAt)) &&
    [data.dueChecks, data.isolatedDueChecks ?? 0, data.oldestDelayMillis, worker.maxDispatchDelayMillis, ...counters.map(([key]) => worker[key])]
      .every(n => Number.isSafeInteger(n) && n >= 0)
}

function elapsed(ms: number) {
  if (ms < 1000) return t('{ms} 毫秒', { ms })
  if (ms < 60_000) return t('{s} 秒', { s: ms / 1000 })
  if (ms < 3_600_000) return t('{m} 分 {s} 秒', { m: Math.floor(ms / 60_000), s: Math.floor(ms / 1000) % 60 })
  return t('{h} 时 {m} 分', { h: Math.floor(ms / 3_600_000), m: Math.floor(ms / 60_000) % 60 })
}

let timer: number | undefined
let generation = 0
function pause() {
  window.clearTimeout(timer)
  // The shared request helper owns its timeout. Ignore responses from a previous visible interval.
  generation++
  loading.value = false
}
async function refresh() {
  if (document.hidden || loading.value) return
  window.clearTimeout(timer)
  const current = generation
  loading.value = true
  try {
    const data = await request<Snapshot>('scheduler')
    if (current !== generation) return
    if (!valid(data)) throw new Error('调度数据不完整，请重试。')
    snapshot.value = data
    error.value = ''
  } catch (e) {
    if (current === generation) error.value = (e as Error).message
  } finally {
    if (current === generation) {
      loading.value = false
      if (!document.hidden) timer = window.setTimeout(refresh, 30_000)
    }
  }
}
function visibilityChanged() {
  if (document.hidden) pause()
  else refresh()
}
onMounted(() => {
  document.addEventListener('visibilitychange', visibilityChanged)
  refresh()
})
onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', visibilityChanged)
  pause()
})
</script>

<template>
  <section class="board scheduler-health" :aria-label="t('调度状态')" :aria-busy="loading">
    <header>
      <div class="title">
        <Activity :size="19" aria-hidden="true"/>
        <h2>{{ t('调度状态') }}</h2>
        <span>{{ t('全局数据，不受通道筛选影响') }}</span>
      </div>
      <button type="button" class="text-btn" :disabled="loading" :aria-label="t(error ? '重试' : '刷新调度状态')" @click="refresh">
        <RefreshCw :size="14" :class="{ spin: loading }"/>{{ t(error ? '重试' : '刷新') }}
      </button>
    </header>
    <div v-if="error" role="alert" class="warning">
      <CircleAlert :size="16"/>
      <span>{{ t(snapshot ? '数据未更新，仍显示上次结果。' : '暂时无法获取调度状态。') }}{{ t(error) }}</span>
    </div>
    <p v-else-if="!snapshot" class="pending" role="status">{{ t('正在读取调度状态…') }}</p>
    <template v-if="snapshot">
      <div class="overview">
        <div>
          <h3>{{ t('当前积压') }}</h3>
          <dl class="metrics-row">
            <div>
              <dt>{{ t('待检查任务') }}</dt>
              <dd><strong data-scheduler="dueChecks">{{ snapshot.dueChecks }}</strong>{{ en ? '' : ' 项' }}</dd>
            </div>
            <div>
              <dt>{{ t('最长等待') }}</dt>
              <dd :title="t('{ms} 毫秒', { ms: snapshot.oldestDelayMillis })" data-scheduler="oldestDelayMillis">
                {{ elapsed(snapshot.oldestDelayMillis) }}
              </dd>
            </div>
          </dl>
        </div>
        <div>
          <h3>{{ t('本次启动以来') }}</h3>
          <dl class="metrics-row">
            <div>
              <dt>{{ t('最大调度延迟') }}</dt>
              <dd :title="t('{ms} 毫秒', { ms: snapshot.worker.maxDispatchDelayMillis })" data-scheduler="maxDispatchDelayMillis">
                {{ elapsed(snapshot.worker.maxDispatchDelayMillis) }}
              </dd>
            </div>
            <div>
              <dt>{{ t('异常次数') }}</dt>
              <dd><strong data-scheduler="failures" :class="{ problem: failureCount }">{{ failureCount }}</strong>{{ en ? '' : ' 次' }}</dd>
            </div>
          </dl>
        </div>
      </div>
      <p class="caption">{{ t('待检查项包含已到发送时间的排期和正文已到期的任务。') }}
        <span v-if="snapshot.isolatedDueChecks" data-scheduler="isolatedDueChecks" class="problem">
          {{ t('另有 {n} 项到期检查已隔离，由后台单独复查。', { n: snapshot.isolatedDueChecks }) }}
        </span>
      </p>
      <details>
        <summary>
          <span>{{ t('调度明细') }} <ChevronDown :size="15" aria-hidden="true"/></span>
          <span class="observed">{{ t('采集时间（本机）') }}<time :datetime="snapshot.observedAt">{{ localTime(snapshot.observedAt, true) }}</time></span>
        </summary>
        <dl class="scans">
          <div>
            <dt>{{ t('最近扫描') }}</dt>
            <dd><time v-if="snapshot.worker.lastScanAt" :datetime="snapshot.worker.lastScanAt">{{ localTime(snapshot.worker.lastScanAt, true) }}</time><span v-else>{{ t('尚未扫描') }}</span></dd>
          </div>
          <div>
            <dt>{{ t('最近成功扫描') }}</dt>
            <dd><time v-if="snapshot.worker.lastSuccessfulScanAt" :datetime="snapshot.worker.lastSuccessfulScanAt">{{ localTime(snapshot.worker.lastSuccessfulScanAt, true) }}</time><span v-else>{{ t('暂无成功记录') }}</span></dd>
          </div>
        </dl>
        <div class="detail-grid">
          <div>
            <h3>{{ t('累计处理结果') }}</h3>
            <dl class="counts">
              <div v-for="[key, label] in outcomes" :key="key">
                <dt>{{ t(label) }}</dt><dd :data-scheduler="key">{{ snapshot.worker[key] }}</dd>
              </div>
            </dl>
          </div>
          <div>
            <h3>{{ t('累计异常次数') }}</h3>
            <dl class="counts">
              <div v-for="[key, label] in failures" :key="key">
                <dt>{{ t(label) }}</dt><dd :data-scheduler="key">{{ snapshot.worker[key] }}</dd>
              </div>
            </dl>
          </div>
        </div>
        <p>{{ t('任务已变更表示取消、撤销定时或改期等操作使任务不再到期。写入冲突表示更新条件不再满足。这两项都不计入异常次数。') }}</p>
      </details>
    </template>
  </section>
</template>

<style scoped>
.scheduler-health {
  --pad: clamp(18px, 1.9vw, 26px);
  padding: 16px var(--pad) 0;
  color: var(--sub);
  font-size: 13px;
}
header, .title, summary, summary span, .warning, .counts > div, .scans > div {
  display: flex;
  align-items: center;
  gap: 8px;
}
header, summary, .counts > div, .scans > div { justify-content: space-between }
.title { flex-wrap: wrap; gap: 5px 9px }
.title svg { color: var(--accent) }
.title span, p, .observed { font-size: 12px }
header .text-btn { gap: 6px; min-height: 34px; flex-shrink: 0 }
.pending { padding: 20px 0 24px }
.warning { margin: 12px 0 16px; padding: 10px 12px; color: #984b16; background: #fff5e8; border-radius: 8px; line-height: 1.65; overflow-wrap: anywhere }
.overview, .detail-grid, .scans, .metrics-row { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px }
.overview { margin: 13px 0 10px }
.overview > div { padding: 14px 18px; border: 1px solid #e7ebf5; border-radius: 10px; background: #f8faff }
.overview > div + div { border-color: #e3eeed; background: #f6fbfa }
h3 { margin: 0 0 10px; color: #515ca0; font-size: 13px; font-weight: 610 }
.overview > div + div h3 { color: #217768 }
dl, dd { margin: 0 }
.metrics-row { font-size: 12px; gap: 10px }
.metrics-row dd { margin-top: 5px; line-height: 26px; overflow-wrap: anywhere }
.metrics-row strong, .metrics-row dd[data-scheduler] { color: var(--ink); font-size: 18px; font-weight: 620 }
.metrics-row strong.problem { color: var(--red) }
.caption { margin-bottom: 12px }
details { border-top: 1px solid var(--line) }
summary { padding: 13px 0; color: var(--accent); cursor: pointer; list-style: none; flex-wrap: wrap }
summary::-webkit-details-marker { display: none }
details[open] summary svg { transform: rotate(180deg) }
.observed { color: var(--sub); flex-wrap: wrap; row-gap: 3px }
.scans { color: #53617b; font-size: 12px }
.scans > div { flex-wrap: wrap }
.detail-grid { margin: 18px 0 12px }
.detail-grid h3 { color: #36435e }
.counts > div { padding: 7px 0; border-top: 1px solid #eef0f6 }
.counts dd { color: var(--ink); font-weight: 600 }
details p { margin-bottom: 16px }
@media (max-width: 700px) {
  .scheduler-health { --pad: 15px; padding-top: 13px }
  .title span { flex-basis: 100% }
  h2 { font-size: 16px }
  .overview, .scans, .detail-grid { grid-template-columns: minmax(0, 1fr); gap: 10px }
  .detail-grid { gap: 16px }
  .scheduler-health:lang(en) .metrics-row { align-items: end }
  .overview > div { padding: 12px 14px }
  .metrics-row strong, .metrics-row dd[data-scheduler] { font-size: 16px }
}
</style>
