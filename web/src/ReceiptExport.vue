<script setup lang="ts">
import { t } from './i18n'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { CircleAlert, Download, RefreshCw } from '@lucide/vue'
import { receiptLabels, type ReceiptStatus } from './relay'

const props = defineProps<{
  taskId: string, expired: boolean, visible: boolean, status: ReceiptStatus | 'ALL', count: number, loading: boolean
}>()
type Scope = Pick<typeof props, 'status' | 'count'>
// Keep the requested filter even when the user changes tabs, filters or language mid-download.
function range({ status, count }: Scope) {
  const name = status === 'ALL' ? t('全部回执') : receiptLabels[status]
  return t('{range} · {n} 行', { range: name, n: count, s: count === 1 ? '' : 's' })
}
const pending = ref<Scope>()
const recent = ref<ReceiptStatus | 'ALL'>()
const error = ref<{ scope: Scope, reason: string, status?: number }>()
const allowed = computed(() => props.expired
  ? ['ALL', 'NOT_SENT', 'BLOCKED'].includes(props.status)
  : ['ALL', 'DELIVERED', 'FAILED', 'BLOCKED'].includes(props.status))
const disabled = computed(() => props.loading || !!pending.value || !props.count || !allowed.value || recent.value === props.status)
let active: AbortController | undefined
let cooldown: number | undefined

watch(() => props.status, () => { error.value = undefined })
onBeforeUnmount(() => {
  window.clearTimeout(cooldown)
  active?.abort()
  active = undefined
})

async function download() {
  if (disabled.value) return
  const { taskId, expired, status } = props
  const controller = new AbortController()
  active = controller
  const scope = { status, count: props.count }
  pending.value = scope
  error.value = undefined
  const timer = window.setTimeout(() => controller.abort(), 15000)
  try {
    const response = await fetch('/api/tasks/' + encodeURIComponent(taskId) + '/receipts.csv?status=' + status, {
      headers: { Accept: 'text/csv, application/json' }, signal: controller.signal, cache: 'no-store',
    })
    const mime = response.headers.get('Content-Type')?.split(';')[0]?.trim().toLowerCase()
    if (!response.ok || mime !== 'text/csv') {
      const data = await response.json().catch(() => undefined)
      if (active === controller) error.value = {
        scope, status: response.status,
        reason: data?.message || (response.ok ? '服务未返回 CSV 文件。' : '导出请求失败（{status}）。'),
      }
      return
    }
    // Keep the original bytes, including the UTF-8 BOM used by spreadsheet software.
    const file = await response.blob()
    if (active !== controller || controller.signal.aborted) return
    if (!file.size) { error.value = { scope, reason: '服务返回了空文件。' }; return }
    const link = document.createElement('a')
    const url = URL.createObjectURL(file)
    try {
      link.href = url
      link.download = 'relaydesk-' + taskId.replace(/[^a-zA-Z0-9_-]/g, '_') + (expired ? '-EXPIRED-' : '-') + status + '.csv'
      document.body.append(link)
      link.click()
      recent.value = status
      window.clearTimeout(cooldown)
      cooldown = window.setTimeout(() => { recent.value = undefined }, 600)
    } finally {
      link.remove()
      window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    }
  } catch {
    if (active === controller) error.value = {
      scope, reason: controller.signal.aborted ? '导出请求超时。' : '无法下载文件，请检查本地服务。',
    }
  } finally {
    window.clearTimeout(timer)
    active = undefined
    pending.value = undefined
  }
}
</script>

<template>
  <div v-if="visible" class="receipt-export">
    <span aria-live="polite">{{ pending ? t('正在导出 {range}', { range: range(pending) }) : range(props) }}</span>
    <button class="btn" :disabled="disabled" @click="download">
      <RefreshCw v-if="pending" class="spin"/><Download v-else/>{{ t('导出 CSV') }}
    </button>
    <small v-if="expired" class="expiry-time-note">{{ t('过期记录时间为系统处理时间（UTC）。') }}</small>
  </div>
  <p v-else-if="pending" class="hint" role="status">{{ t('正在导出 {range}', { range: range(pending) }) }}</p>
  <div v-if="error" class="notice error" role="alert">
    <CircleAlert/>{{ t('{range} 导出失败。{error}', { range: range(error.scope), error: t(error.reason, { status: error.status }) }) }}
    {{ t(visible ? '可重新点击「导出 CSV」。' : '请返回「收件人与回执」重试。') }}
  </div>
</template>

<style scoped>
.receipt-export {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
  padding: 8px 10px 8px 12px;
  border-radius: 9px;
  margin-bottom: 8px;
  background: #f7f8fc;
  color: #56617c;
  font-size: 13px;
}
.receipt-export span { flex: 1 1 110px; line-height: 1.6 }
.expiry-time-note { flex-basis: 100%; color: #606d87; font-size: 12px; line-height: 1.5 }
.receipt-export .btn { color: var(--accent); height: 36px; padding: 0 11px; font-size: 13px; margin-left: auto }
.receipt-export .btn svg { width: 16px; height: 16px }
</style>
