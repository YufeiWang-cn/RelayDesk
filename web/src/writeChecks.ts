import type { useTaskUpdates } from './taskUpdates'
import { findApplication, type useUnverified } from './unverified'
import { request, validSnapshot, type Task } from './relay'
import type { TaskSummary } from './workbench'

// Ordinary writes advance a version. Applications leave the original unchanged,
// so only a read of the matching origin, generation and predecessor confirms one.
export function useWriteChecks(
  { unverified, verified }: ReturnType<typeof useUnverified>,
  updates: ReturnType<typeof useTaskUpdates>,
  currentVersion: (id: string) => Pick<Task, 'version'> | undefined,
  inDialog: (id: string) => boolean,
) {
  // A pending entry is unique to one task and its pre-write version. Page changes
  // can raise the required version, but cannot supersede the pending write itself.
  const verifications = new WeakMap<object, { minimum: number }>()
  async function verifyRow(row: Pick<Task, 'id' | 'version'>) {
    const prior = unverified.value.get(row.id)
    if (!prior || prior.application || row.version <= prior.version) return
    const running = verifications.get(prior)
    if (running) {
      running.minimum = Math.max(running.minimum, row.version)
      return
    }
    const check = { minimum: row.version }
    verifications.set(prior, check)
    try {
      while (true) {
        const before = check.minimum
        const candidate = await request<Task>('tasks/' + encodeURIComponent(row.id))
        if (prior !== unverified.value.get(row.id) || !validSnapshot(candidate) || candidate.id !== row.id) return
        check.minimum = Math.max(check.minimum, currentVersion(row.id)?.version ?? 0, updates.pending.get(row.id) ?? 0)
        if (candidate.version < check.minimum) {
          // Only a genuinely newer version observed during this read warrants another GET.
          if (check.minimum > before) continue
          return
        }
        // An open pending snapshot has its own explicit reconciliation flow.
        if (inDialog(row.id)) return
        updates.publish(candidate)
        verified(row.id)
        return
      }
    } catch {
      // The pending badge remains. Opening the task or refreshing the list will recheck it.
    } finally { verifications.delete(prior) }
  }

  const checks = new Map<string, Promise<Task[]>>()
  function checkApplications(family: Task[], background?: { origin: string, start: typeof unverified.value }) {
    for (const [id, prior] of unverified.value) {
      if (!prior.application) continue
      if (background && (prior.application.origin !== background.origin || inDialog(id) ||
          background.start.get(id) !== prior)) continue
      const saved = findApplication(id, prior.application, family)
      if (saved) {
        updates.publish(saved)
        verified(id)
      }
    }
  }

  // Share one GET across repeated refreshes for this origin. Remember the pending
  // objects so a late reply cannot clear a later write or replace an open snapshot.
  function verifyApplications(rows?: TaskSummary[]) {
    for (const [id, prior] of unverified.value) {
      const app = prior.application
      if (!app || inDialog(id) || checks.has(app.origin)) continue
      if (rows && !rows.some(row => row[app.field] === app.origin)) continue
      const start = unverified.value
      const reading = updates.freshFamily(app.origin)
      checks.set(app.origin, reading)
      void reading.then(family => {
        checkApplications(family, { origin: app.origin, start })
      }).catch(() => {
        // Keep the original marker and export lock. A manual read can still recover.
      }).finally(() => checks.delete(app.origin))
    }
  }
  function verifySnapshots(snapshots: Task[]) {
    checkApplications(snapshots)
    for (const [key, prior] of unverified.value) {
      if (prior.application) continue
      const fresh = snapshots.find(t => t.id === key)
      if (fresh && fresh.version > prior.version) {
        updates.publish(fresh)
        verified(key)
      }
    }
    snapshots.forEach(updates.acknowledge)
  }

  return { checkApplications, verifyApplications, verifyRow, verifySnapshots }
}
