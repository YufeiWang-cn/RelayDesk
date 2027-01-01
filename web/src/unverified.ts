import { ref, shallowRef } from 'vue'
import { channels, type Channel, type Task } from './relay'
import { generation } from './attempts'

// A reload may cancel the browser request after the server has already received the write.
// The optional fourth field marks a delivery channel. Applications also store their origin and generation.
// Pending snapshots and recipients never leave memory.
const slot = 'relaydesk.pending-actions.v1'
export type DerivedWrite = 'RETRY_DRAFT' | 'REVISION' | 'REAPPLY'
export interface Application {
  field: 'sourceTaskId' | 'revisionOf', origin: string, generation: number
}
interface Pending { version: number, since: number, snapshot?: Task, reportChannel?: Channel, application?: Application }

export function findApplication(id: string, application: Application, family: Task[]) {
  return family.find(task => task[application.field] === application.origin &&
    generation(task) === application.generation &&
    (application.generation === 1 ? id === application.origin && !task.previousAttemptId : task.previousAttemptId === id))
}

function applicationFor(task: Task, action: DerivedWrite): Application {
  const next = action === 'REAPPLY'
  const field = action === 'RETRY_DRAFT' || (next && task.sourceTaskId) ? 'sourceTaskId' : 'revisionOf'
  return { field, origin: next ? task[field]! : task.id, generation: next ? generation(task) + 1 : 1 }
}

export function useUnverified() {
  const storageUnavailable = ref(false)
  const restored = new Map<string, Pending>()
  try {
    const saved: unknown = JSON.parse(sessionStorage.getItem(slot) ?? '[]')
    if (Array.isArray(saved)) for (const row of saved) {
      if (!Array.isArray(row)) continue
      const [id, version, since, channel, field, origin, attempt] = row
      if (typeof id === 'string' && /^[a-zA-Z0-9_-]{1,40}$/.test(id) &&
          Number.isSafeInteger(version) && version > 0 && Number.isSafeInteger(since) && since > 0) {
        const reportChannel = typeof channel === 'string' && Object.hasOwn(channels, channel) ? channel as Channel : undefined
        const application: Application | undefined = (field === 'sourceTaskId' || field === 'revisionOf') &&
          typeof origin === 'string' && /^[a-zA-Z0-9_-]{1,40}$/.test(origin) && Number.isSafeInteger(attempt) && attempt > 0
          ? { field, origin, generation: attempt } : undefined
        restored.set(id, { version, since: Math.min(since, Date.now()), reportChannel, application })
      }
    }
  } catch { storageUnavailable.value = true }

  const unverified = shallowRef(restored)
  let writing: (Pending & { id: string }) | undefined
  function record(id: string, entry: Pending) {
    const row = [id, entry.version, entry.since]
    if (entry.reportChannel || entry.application) row.push(entry.reportChannel ?? '')
    if (entry.application) row.push(entry.application.field, entry.application.origin, entry.application.generation)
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
  function trackWrite(task?: Task, action: boolean | DerivedWrite = false) {
    const application = task && typeof action === 'string' ? applicationFor(task, action) : undefined
    writing = task && {
      id: task.id, version: task.version, since: Date.now(), application,
      reportChannel: action === true || application?.field === 'sourceTaskId' || task.sourceTaskId ||
        task.status === 'SCHEDULED' ? task.channel : undefined,
    }
    persist()
  }
  function markUnverified(snapshot: Task) {
    unverified.value = new Map(unverified.value).set(snapshot.id, {
      version: snapshot.version, since: Date.now(), snapshot,
      reportChannel: writing?.id === snapshot.id ? writing.reportChannel : undefined,
      application: writing?.id === snapshot.id ? writing.application : undefined,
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
