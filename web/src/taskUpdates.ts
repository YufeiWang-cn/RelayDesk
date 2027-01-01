import { onBeforeUnmount, onMounted, reactive } from 'vue'
import type { Task } from './relay'
import { matchesFamily, readFamily } from './workbench'

type Version = Pick<Task, 'id' | 'version' | 'sourceTaskId' | 'revisionOf'>
type Observation = { version: number, origin?: string }

// A same-origin notification is only a hint. The receiving tab must read the task from the API.
export function useTaskUpdates(current: (id: string) => Version | undefined, check: () => void,
                               listToken: () => string | undefined, observeReport: (token: string) => void) {
  const pending = reactive(new Map<string, number>())
  // Creating another attempt never increments the original's version.
  const origins = reactive(new Map<string, string>())
  // A list refresh can acknowledge a change before a pending detail request returns.
  // Keep relevant versions and application origins across both attempts of that read.
  const reads = new Set<Map<string, Observation>>()
  let channel: BroadcastChannel | undefined

  function observe(id: string, version: number, origin?: string) {
    for (const seen of reads) {
      const last = seen.get(id)
      if (!last || version > last.version || (origin && !last.origin)) {
        seen.set(id, { version: Math.max(version, last?.version ?? 0), origin: origin ?? last?.origin })
      }
    }
  }

  onMounted(() => {
    try {
      channel = new BroadcastChannel('relaydesk.task-updates.v1')
    } catch {
      return // Storage partition or browser policy forbids cross-tab messaging.
    }
    channel.onmessage = ({ data }) => {
      const { id, version, origin } = data ?? {}
      if (typeof id !== 'string' || !/^[a-zA-Z0-9-]{1,40}$/.test(id) || !Number.isSafeInteger(version) || version < 1) return
      const parent = typeof origin === 'string' && /^[a-zA-Z0-9-]{1,40}$/.test(origin) ? origin : undefined
      observe(id, version, parent)
      const task = current(id)
      if (version <= Math.max(task?.version ?? 0, pending.get(id) ?? 0)) return
      pending.set(id, version)
      if (parent) origins.set(id, parent)
      if (task || origins.has(id)) check()
    }
  })
  onBeforeUnmount(() => channel?.close())

  async function freshFamily(id: string, minimumVersion = 1) {
    const seen = new Map<string, Observation>()
    reads.add(seen)
    try {
      for (let attempt = 0; attempt < 2; attempt++) {
        const before = listToken()
        const { tasks: family, listToken: captured, reportToken } = await readFamily(id, minimumVersion)
        const members = new Map(family.map(t => [t.id, t]))
        // A task can leave the filter, or a child may never appear on this page.
        if (before !== listToken() && captured !== listToken()) {
          // A second poll can overtake the version check too. Compare again against
          // the newest observation, without fetching full bodies for unrelated drafts.
          let confirmed = false
          for (let check = 0; check < 3; check++) {
            const observed = listToken()
            if (!await matchesFamily(id, members)) break
            if (observed === listToken()) {
              confirmed = true
              break
            }
          }
          if (!confirmed) continue
        }
        const task = members.get(id)!
        const parent = task.sourceTaskId ?? task.revisionOf
        // A new child or sibling does not increment the version of the task we opened.
        // Unrelated rows on the same page must not invalidate an otherwise fresh read.
        const missing = [...seen].some(([key, hint]) => hint.origin &&
          (hint.origin === id || hint.origin === parent) && !members.has(key))
        if (!missing && family.every(t => t.version >= Math.max(
          current(t.id)?.version ?? 0, pending.get(t.id) ?? 0, seen.get(t.id)?.version ?? 0,
        ))) {
          if (reportToken) observeReport(reportToken)
          return family
        }
      }
    } finally { reads.delete(seen) }
    throw new Error('任务或关联申请已变化，请重新打开详情。')
  }

  function acknowledge(task: Version) {
    observe(task.id, task.version, task.sourceTaskId ?? task.revisionOf ?? undefined)
    if ((pending.get(task.id) ?? Infinity) <= task.version) {
      pending.delete(task.id)
      origins.delete(task.id)
    }
  }
  function affectsFamily(task: Task) {
    for (const origin of origins.values()) {
      if (origin === task.id || origin === task.sourceTaskId || origin === task.revisionOf) return true
    }
    return false
  }
  function clear() {
    pending.clear()
    origins.clear()
  }
  function publish(task: Task) {
    acknowledge(task)
    try {
      const origin = task.sourceTaskId || task.revisionOf
      channel?.postMessage({ id: task.id, version: task.version, ...(origin ? { origin } : {}) })
    } catch {
      // The write already succeeded. Manual refresh and due-time polling remain available.
    }
  }
  return { pending, acknowledge, publish, clear, affectsFamily, freshFamily }
}
