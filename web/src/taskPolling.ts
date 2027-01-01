import { onBeforeUnmount, onMounted, watch, type Ref } from 'vue'
import { dueForCheck } from './deliveryPolicy'
import { request, validSnapshot, type Task } from './relay'
import type { DeskSession } from './taskDesk'

export function useTaskPolling(
  session: DeskSession,
  hasPendingAction: Ref<boolean>,
  listVisible: () => boolean,
  reload: () => Promise<void>,
) {
  const { state, modal, listing, updates, writes, checks, replaceTask } = session
  const { overview, detail, taskId } = state
  const nextCheck = new WeakMap<Task, number>()
  let timer: number | undefined
  let polling = false

  function canCheck(task: Task) {
    if (listing.loading.value || document.hidden) return false
    if (modal.value === 'details') return task.id === taskId.value && !hasPendingAction.value
    return modal.value === null && listVisible()
  }

  async function checkList(generation: number) {
    const { token } = await request<{ token: string }>('task-changes')
    if (generation === listing.generation() && !listing.pending.value && !modal.value &&
      token !== overview.value?.token) await reload()
  }

  async function checkFamily(current: Task, generation: number) {
    const family = await updates.freshFamily(current.id, current.version)
    if (generation !== listing.generation() || detail.value !== current || !canCheck(current)) return
    const refreshed = family.find(t => t.id === current.id)!
    state.acceptFamily(family.map(t => t === refreshed && t.version === current.version ? current : t))
    checks.checkApplications(family)
    if (refreshed.version > current.version) writes.verified(current.id)
    family.forEach(updates.acknowledge)
    listing.listDirty.value = true
  }

  async function checkSnapshots(tasks: Task[], generation: number) {
    const now = Date.now()
    const due = tasks.filter(task => (dueForCheck(task, now) || (updates.pending.has(task.id) && !writes.unverified.value.has(task.id)))
      && (nextCheck.get(task) ?? 0) <= now && canCheck(task))
    // Limit each pass and rotate overdue tasks so one slow service cannot start a request storm.
    due.sort((a, b) => (nextCheck.get(a) ?? 0) - (nextCheck.get(b) ?? 0))
    await Promise.all(due.slice(0, 3).map(async task => {
      try {
        const fresh = await request<Task>('tasks/' + encodeURIComponent(task.id))
        nextCheck.set(task, Date.now() + 2000)
        if (generation !== listing.generation() || !canCheck(task) ||
          !(overview.value ? state.members.value : state.catalogue.value).includes(task)) return
        if (validSnapshot(fresh, task) && fresh.version > task.version) {
          replaceTask(fresh)
          writes.verified(task.id)
          updates.acknowledge(fresh)
        }
      } catch {
        nextCheck.set(task, Date.now() + 15000)
      }
    }))
  }

  async function checkDueTasks() {
    if (polling || listing.pending.value || document.hidden) return
    polling = true
    const generation = listing.generation()
    const current = detail.value
    try {
      if (overview.value && !modal.value && listVisible()) await checkList(generation)
      else if (overview.value && modal.value === 'details' && current && updates.affectsFamily(current) && canCheck(current)) {
        await checkFamily(current, generation)
      } else {
        await checkSnapshots(overview.value ? state.members.value : state.catalogue.value, generation)
      }
    } catch {
      // Preserve the last complete page and notification until an authoritative read succeeds.
    } finally { polling = false }
  }

  watch([modal, hasPendingAction, listing.loading], () => {
    if (updates.pending.size) void checkDueTasks()
  }, { flush: 'post' })
  onMounted(() => {
    timer = window.setInterval(checkDueTasks, 2500)
    document.addEventListener('visibilitychange', checkDueTasks)
  })
  onBeforeUnmount(() => {
    window.clearInterval(timer)
    document.removeEventListener('visibilitychange', checkDueTasks)
  })
  return checkDueTasks
}
