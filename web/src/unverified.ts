import { ref, shallowRef } from 'vue'
import { channels, type Channel, type Task } from './relay'

// A reload may cancel the browser request after the server has already received the write.
// Only writes that can affect delivery carry a fourth field, the affected channel.
// Pending snapshots and recipients never leave memory.
const slot = 'relaydesk.pending-actions.v1'
interface Pending { version: number, since: number, snapshot?: Task, reportChannel?: Channel }

export function useUnverified() {
  const storageUnavailable = ref(false)
  const restored = new Map<string, Pending>()
  try {
    const saved: unknown = JSON.parse(sessionStorage.getItem(slot) ?? '[]')
    if (Array.isArray(saved)) for (const row of saved) {
      if (!Array.isArray(row)) continue
      const [id, version, since, channel] = row
      if (typeof id === 'string' && /^[a-zA-Z0-9_-]{1,40}$/.test(id) &&
          Number.isSafeInteger(version) && version > 0 && Number.isSafeInteger(since) && since > 0) {
        const reportChannel = typeof channel === 'string' && Object.hasOwn(channels, channel) ? channel as Channel : undefined
        restored.set(id, { version, since: Math.min(since, Date.now()), reportChannel })
      }
    }
  } catch { storageUnavailable.value = true }

  const unverified = shallowRef(restored)
  let writing: (Pending & { id: string }) | undefined
  function record(id: string, entry: Pending) {
    const row = [id, entry.version, entry.since]
    if (entry.reportChannel) row.push(entry.reportChannel)
    return row
  }
  function persist() {
    const rows = [...unverified.value].map(([id, entry]) => record(id, entry))
    if (writing && !unverified.value.has(writing.id)) rows.push(record(writing.id, writing))
    try {
      if (rows.length) sessionStorage.setItem(slot, JSON.stringify(rows))
      else sessionStorage.removeItem(slot)
      storageUnavailable.value = false
    } catch { storageUnavailable.value = true }
  }
  function trackWrite(task?: Task, dispatch = false) {
    writing = task && {
      id: task.id, version: task.version, since: Date.now(),
      reportChannel: dispatch || task.sourceTaskId || task.status === 'SCHEDULED' ? task.channel : undefined,
    }
    persist()
  }
  function markUnverified(snapshot: Task) {
    unverified.value = new Map(unverified.value).set(snapshot.id, {
      version: snapshot.version, since: Date.now(), snapshot,
      reportChannel: writing?.id === snapshot.id ? writing.reportChannel : undefined,
    })
    persist()
  }
  function verified(id: string) {
    if (!unverified.value.has(id)) return
    const rest = new Map(unverified.value)
    rest.delete(id)
    unverified.value = rest
    persist()
  }
  return { unverified, storageUnavailable, trackWrite, markUnverified, verified }
}
