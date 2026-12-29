import { onBeforeUnmount, onMounted, reactive } from 'vue'
import type { Task } from './relay'
import { readFamily } from './workbench'

// A same-origin notification is only a hint. The receiving tab must read the task from the API.
export function useTaskUpdates(current: (id: string) => Pick<Task, 'id' | 'version'> | undefined, check: () => void,
                               listToken: () => string | undefined) {
  const pending = reactive(new Map<string, number>())
  // Creating another attempt never increments the original's version.
  const origins = reactive(new Map<string, string>())
  // A list refresh can acknowledge a change before a pending detail request returns.
  // Keep the affected IDs only for the lifetime of those reads.
  const reads = new Set<Set<string>>()
  let channel: BroadcastChannel | undefined

  onMounted(() => {
    try {
      channel = new BroadcastChannel('relaydesk.task-updates.v1')
    } catch {
      return // Storage partition or browser policy forbids cross-tab messaging.
    }
    channel.onmessage = ({ data }) => {
      const { id, version, origin } = data ?? {}
      if (typeof id !== 'string' || !/^[a-zA-Z0-9-]{1,40}$/.test(id) || !Number.isSafeInteger(version)) return
      const task = current(id)
      if (version <= Math.max(task?.version ?? 0, pending.get(id) ?? 0)) return
      pending.set(id, version)
      if (typeof origin === 'string' && /^[a-zA-Z0-9-]{1,40}$/.test(origin)) origins.set(id, origin)
      for (const changes of reads) {
        changes.add(id)
        const parent = origins.get(id)
        if (parent) changes.add(parent)
      }
      if (task || origins.has(id)) check()
    }
  })
  onBeforeUnmount(() => channel?.close())

  async function freshFamily(id: string, minimumVersion = 1) {
    for (let attempt = 0; attempt < 2; attempt++) {
      const token = listToken()
      const changes = new Set<string>()
      reads.add(changes)
      try {
        const family = await readFamily(id, minimumVersion)
        if (token === listToken() && family.every(t => !changes.has(t.id) &&
          t.version >= Math.max(current(t.id)?.version ?? 0, pending.get(t.id) ?? 0))) return family
      } finally {
        reads.delete(changes)
      }
    }
    throw new Error('任务或关联申请已变化，请重新打开详情。')
  }

  function acknowledge(task: Pick<Task, 'id' | 'version'>) {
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
