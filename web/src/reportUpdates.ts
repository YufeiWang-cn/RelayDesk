import { computed, ref, watch } from 'vue'
import type { Task } from './relay'
import type { useUnverified } from './unverified'
import type { Overview } from './workbench'

// Manual refresh and a confirmed delivery can invalidate a CSV before the next
// list response. Keep those signals distinct from the server's report token.
export function useReportUpdates({ unverified }: ReturnType<typeof useUnverified>, visible: () => boolean) {
  const reportRevision = ref(0)
  const localReportRevision = ref(0)
  function invalidateDelivery(task: Task) {
    // The write has committed. A slow or unavailable summary must not keep an old CSV current.
    if (task.sourceTaskId || task.status === 'COMPLETED' || task.status === 'EXPIRED') localReportRevision.value++
  }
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

  let lastReportToken: string | null = null
  function reported(token: string | null) {
    lastReportToken = token
  }
  function observeReport(token: string) {
    if (visible() && token !== lastReportToken) {
      lastReportToken = token
      localReportRevision.value++
    }
  }

  function onListRead(before: Overview | undefined, next: Overview | undefined, refreshReport: boolean, background: boolean) {
    if ((!refreshReport && (!background || !next?.reportToken)) ||
      next?.isolated !== before?.isolated || next?.pending !== before?.pending) reportRevision.value++
  }
  return { reportRevision, localReportRevision, invalidateDelivery, pendingDeliveries, observeReport, reported, onListRead }
}
