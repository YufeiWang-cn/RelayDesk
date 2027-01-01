<script setup lang="ts">
import { en, t } from './i18n'
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { CircleAlert, RefreshCw } from '@lucide/vue'
import { request } from './relay'

defineProps<{ count: number, loading: boolean }>()
defineEmits<{ refresh: [] }>()
const reasons = {
  UNREADABLE_SNAPSHOT: '任务内容无法读取',
  ID_MISMATCH: '任务编号不一致',
  VERSION_MISMATCH: '任务版本不一致',
  PROJECTION_FAILED: '摘要或排期索引写入失败，等待后台复查',
  SUMMARY_WRITE_FAILED: '摘要写入失败，后台将重试。已核实的排期仍会正常检查',
  INVALID_ORIGIN: '关联任务编号不符合存储要求，或修订指向自身',
  INVALID_APPROVAL_HISTORY: '审核记录缺失、顺序或审核身份不一致',
  RETRY_HISTORY_CONFLICT: '重试代次不一致或同一首发已有实际重试，请核对申请历史',
  SCHEDULE_TIME_MISMATCH: '任务计划时间与最后一次有效排期记录不一致',
  RETRY_SOURCE_UNAVAILABLE: '重试原件缺失、已隔离或暂时无法核对',
  RETRY_SOURCE_MISMATCH: '重试与原件的状态、通道、模板内容或失败名单不一致，或重试指向自身',
  BODY_DATE_MISMATCH: '正文日期与保存的模板信息不一致',
  BLOCKED_RECIPIENT_MISMATCH: '收件人拦截状态与投递规则不一致',
  INVALID_RECIPIENT_LIST: '收件人编号重复、超过 100 项或没有可投递的收件人',
}
interface Item { id: string, code: keyof typeof reasons, relatedIds?: string[] }
const items = ref<Item[]>([])
const failed = ref(false)
let disposed = false
onBeforeUnmount(() => { disposed = true })
onMounted(async () => {
  try {
    const data = await request<{ items: Item[] }>('task-diagnostics')
    if (!Array.isArray(data?.items) || !data.items.every(item => typeof item?.id === 'string')) throw new Error()
    if (!disposed) items.value = data.items
  } catch {
    if (!disposed) failed.value = true
  }
})
</script>

<template>
  <section class="isolated" :aria-label="t('任务数据检查')">
    <CircleAlert :size="18" aria-hidden="true"/>
    <div>
      <strong role="status">{{ t('已隔离 {n} 条异常记录', { n: count }) }}</strong>
      <p>{{ t('任务列表、关联历史和投递统计可能不完整。请先核对异常编号，避免重复创建或发送。') }}</p>
      <details>
        <summary>{{ t('查看异常编号和恢复方法') }}</summary>
        <p v-if="failed">{{ t('暂时无法读取异常明细，请重新检查。') }}</p>
        <ul v-else-if="items.length">
          <li v-for="item in items" :key="item.id">
            <code>{{ item.id }}</code> · {{ t(reasons[item.code] ?? '记录待检查') }}
            <span v-if="item.relatedIds?.length">
              {{ t('。请一并核对首发编号 {ids}', { ids: item.relatedIds.join(en ? ', ' : '、') }) }}
            </span>
          </li>
        </ul>
        <p v-else>{{ t('尚无可显示的明细，可重新检查最新状态。') }}</p>
        <p>{{ t('先停止服务并备份当前数据库，再从可信备份恢复。重启后重新检查。检查不会删除记录或重写正文。') }}</p>
      </details>
    </div>
    <button class="text-btn" :disabled="loading" @click="$emit('refresh')">
      <RefreshCw :size="15" :class="{ spin: loading }"/>{{ t('重新检查') }}
    </button>
  </section>
</template>

<style scoped>
.isolated { display: flex; flex-wrap: wrap; align-items: flex-start; gap: 10px; padding: 16px 18px; margin-bottom: 18px;
  background: #fff8eb; border: 1px solid #f5dfb8; color: #804b15; font-size: 13px; border-radius: 12px }
.isolated > div { flex: 1 1 260px; min-width: 0 }
strong { font-size: 14px }
p, details { margin-top: 6px; line-height: 1.65 }
summary { cursor: pointer; font-weight: 600 }
ul { max-height: 160px; overflow: auto; margin: 8px 0; padding-left: 18px; overflow-wrap: anywhere }
button { margin-left: auto }
</style>
