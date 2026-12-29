import { ref, shallowRef } from 'vue'
import type { Task } from './relay'

// A reload may cancel the browser request after the server has already received the write.
// Store only the ID, pre-write version and verification time. Snapshots stay in memory.
const slot = 'relaydesk.pending-actions.v1'
interface Pending { version: number, since: number, snapshot?: Task }

export function useUnverified() {
  const storageUnavailable = ref(false)
  const restored = new Map<string, Pending>()
  try {
    const saved: unknown = JSON.parse(sessionStorage.getItem(slot) ?? '[]')
    if (Array.isArray(saved)) for (const row of saved) {
      if (!Array.isArray(row)) continue
      const [id, version, since] = row
      if (typeof id === 'string' && /^[a-zA-Z0-9_-]{1,40}$/.test(id) &&
          Number.isSafeInteger(version) && version > 0 && Number.isSafeInteger(since) && since > 0) {
        restored.set(id, { version, since: Math.min(since, Date.now()) })
      }
    }
  } catch { storageUnavailable.value = true }

  const unverified = shallowRef(restored)
  let writing: Task | undefined
  function persist() {
    const rows = [...unverified.value].map(([id, entry]) => [id, entry.version, entry.since])
    if (writing && !unverified.value.has(writing.id)) rows.push([writing.id, writing.version, Date.now()])
    try {
      if (rows.length) sessionStorage.setItem(slot, JSON.stringify(rows))
      else sessionStorage.removeItem(slot)
      storageUnavailable.value = false
    } catch { storageUnavailable.value = true }
  }
  function trackWrite(task?: Task) {
    writing = task
    persist()
  }
  function markUnverified(snapshot: Task) {
    unverified.value = new Map(unverified.value).set(snapshot.id, {
      version: snapshot.version, since: Date.now(), snapshot,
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
