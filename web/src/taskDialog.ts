import { computed, onBeforeUnmount, ref, watch, type Ref } from 'vue'
import { canCreate, type Actor } from './actors'
import { applications } from './attempts'
import type { Task } from './relay'
import type TaskDetails from './TaskDetails.vue'
import type { DeskSession } from './taskDesk'
import type { FamilyRead } from './workbench'

export function useTaskDialog(session: DeskSession, actor: Ref<Actor>, returnToList: () => void) {
  const { state, listing, updates, error, modal, replaceTask } = session
  const { unverified, verified } = session.writes
  const { checkApplications } = session.checks
  const { overview, taskId, members, detail } = state
  const { listDirty } = listing
  const failedLink = ref<{ id: string, message: string }>()
  const templateId = ref('')
  const sourceTask = computed(() => members.value.find(t => t.id === detail.value?.sourceTaskId))
  const retryTask = computed(() => applications(members.value, 'sourceTaskId', taskId.value).at(-1))
  const previousVersion = computed(() => members.value.find(t => t.id === detail.value?.revisionOf))
  const revisionTask = computed(() => applications(members.value, 'revisionOf', taskId.value).at(-1))
  const attempts = computed(() => {
    const task = detail.value
    if (task?.sourceTaskId) return applications(members.value, 'sourceTaskId', task.sourceTaskId)
    if (task?.revisionOf) return applications(members.value, 'revisionOf', task.revisionOf)
    return []
  })

  let opening = 0
  const detailPanel = ref<InstanceType<typeof TaskDetails>>()
  // A late link response must never reopen a closed panel or replace a new input/decision.
  watch([modal, listing.path, () => detailPanel.value?.hasPendingAction], () => {
    cancelOpen()
    failedLink.value = undefined
  }, { flush: 'sync' })
  function cancelOpen() { ++opening }
  onBeforeUnmount(cancelOpen)
  const hasPendingAction = computed(() => !!detailPanel.value?.hasPendingAction)

  async function openTask(id: string) {
    const ticket = ++opening
    error.value = ''
    failedLink.value = undefined
    if (overview.value) {
      const pending = unverified.value.get(id)
      if (pending?.snapshot && !pending.application) {
        if (!members.value.some(t => t.id === id)) state.acceptFamily([pending.snapshot])
      } else {
        const known = overview.value.rows.find(row => row.id === id)
        try {
          const family = await updates.freshFamily(id, Math.max(known?.version ?? 1, pending?.version ?? 1))
          if (ticket !== opening) return
          listing.suspend()
          state.acceptFamily(family)
          family.forEach(updates.acknowledge)
          checkApplications(family)
          if (pending && !pending.application && family.some(t => t.id === id && t.version > pending.version)) verified(id)
          if (known && known.version !== family.find(t => t.id === id)?.version) listDirty.value = true
        } catch (e) {
          if (ticket !== opening) return
          const message = (e as Error).message
          if (modal.value === 'details') failedLink.value = { id, message }
          else error.value = message
          return
        }
      }
    }
    taskId.value = id
    modal.value = 'details'
  }
  function newTask(id = '') {
    ++opening
    if (!canCreate(actor.value)) return
    templateId.value = id
    modal.value = 'new'
  }
  function closeForm() {
    if (modal.value === 'edit' && detail.value) {
      modal.value = 'details'
      return
    }
    if (modal.value === 'edit') error.value = '找不到该任务，列表已更新。'
    modal.value = null
  }
  function edited(task: Task) {
    save(task)
    modal.value = 'details'
  }
  function createdDraft(task: Task, family?: FamilyRead) {
    if (family) {
      // A replay can reveal a different version or new descendants on another page.
      listDirty.value = !!overview.value
      updates.publish(task)
    }
    save(task, true, family)
  }
  function applicationSaved(task: Task) {
    updates.publish(task)
    listDirty.value = true
    session.reports.invalidateDelivery(task)
  }
  function save(task: Task, created = false, family?: FamilyRead) {
    // An idempotent create can reopen an existing task with a still-unverified action.
    if (!created || task.version > (unverified.value.get(task.id)?.version ?? 0)) verified(task.id)
    listing.suspend()
    if (family) {
      confirmFamily(family)
    } else {
      if (task.version > (state.currentVersion(task.id)?.version ?? 0)) updates.publish(task)
      replaceTask(task)
    }
    if (created) {
      returnToList()
      taskId.value = task.id
      modal.value = 'details'
    }
  }

  function confirmFamily({ members, legacy }: FamilyRead) {
    if (legacy) {
      state.acceptRead(legacy)
      session.checks.verifySnapshots(legacy.catalogue)
      return
    }
    state.acceptFamily(members)
    members.forEach(updates.acknowledge)
    checkApplications(members)
  }

  function checkedApplication(id: string, family: FamilyRead) {
    if (detail.value?.id !== id || !unverified.value.get(id)?.application) return
    listing.suspend()
    confirmFamily(family)
    verified(id)
    listDirty.value = !!overview.value
  }

  return { templateId, sourceTask, previousVersion, revisionTask, retryTask, attempts, failedLink, detailPanel,
    hasPendingAction, openTask, cancelOpen, newTask, closeForm, edited, createdDraft, applicationSaved, save,
    checkedApplication }
}
