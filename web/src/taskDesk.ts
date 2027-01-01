import { onMounted, ref, watch, type Ref } from 'vue'
import type { Actor } from './actors'
import type { Channel, Task } from './relay'
import { useListQuery } from './listQuery'
import { useReportUpdates } from './reportUpdates'
import { useTaskDialog } from './taskDialog'
import { useTaskPolling } from './taskPolling'
import { useTaskPage, useTaskState } from './taskState'
import { useTaskUpdates } from './taskUpdates'
import { useUnverified } from './unverified'
import { useWriteChecks } from './writeChecks'
import { listPath, readLegacyFamily, readWorkbench, type FamilyRead, type Filter } from './workbench'

export type Page = 'tasks' | 'templates' | 'insights'

function useSession(page: Ref<Page>, refresh: () => void, poll: () => void) {
  const modal = ref<'new' | 'edit' | 'details' | 'help' | null>(null)
  const error = ref('')
  const state = useTaskState()
  const listing = useListQuery({
    onTasks: () => page.value === 'tasks',
    enabled: () => !!state.overview.value && !modal.value,
    refresh,
  })
  const writes = useUnverified()
  const reports = useReportUpdates(writes, () => page.value === 'insights')
  const updates = useTaskUpdates(state.currentVersion, poll, () => state.overview.value?.token, reports.observeReport)
  const checks = useWriteChecks(writes, updates, state.currentVersion,
    id => !!modal.value && state.detail.value?.id === id)

  function replaceTask(task: Task) {
    reports.invalidateDelivery(task)
    state.replace(task)
    if (state.overview.value) listing.listDirty.value = true
  }
  return { modal, error, state, listing, writes, reports, updates, checks, replaceTask }
}

export type DeskSession = ReturnType<typeof useSession>

export function useTaskDesk(actor: Ref<Actor>, refreshTemplates: () => Promise<void>) {
  const page = ref<Page>('tasks')
  const showMenu = ref(false)
  const session = useSession(page, refresh, () => poll())
  const { modal, error, state, listing, updates, writes, reports, checks } = session
  const { overview, detail, ready, isolation } = state
  const { channel, stage, query, currentPage, listDirty } = listing
  const dialog = useTaskDialog(session, actor, () => navigate('tasks'))
  const poll = useTaskPolling(session, dialog.hasPendingAction, () => page.value !== 'templates', refresh)

  function navigate(next: Page, ch: Channel | 'ALL' = 'ALL', status: Filter = 'ALL') {
    dialog.cancelOpen()
    showMenu.value = false
    page.value = next
    stage.value = status
    channel.value = ch
    query.value = ''
    currentPage.value = 1
  }

  async function readFamily(id: string, version: number): Promise<FamilyRead> {
    if (overview.value) return { members: await updates.freshFamily(id, version) }
    const generation = listing.generation()
    const before = state.catalogue.value
    const panel = modal.value
    return readLegacyFamily(id, version, () => generation === listing.generation() &&
      panel === modal.value && before === state.catalogue.value && !overview.value)
  }

  function refresh() { return load(undefined, true) }
  watch(modal, (active, previous) => {
    if (!active && previous && overview.value && (listDirty.value || listing.changing.value)) void refresh()
  })
  onMounted(() => { void load() })

  async function load(edit?: Task, background = false): Promise<void> {
    const reading = listing.begin()
    if (edit) writes.markUnverified(edit)
    const id = listing.generation()
    const current = () => id === listing.generation() && listing.loading.value
    error.value = ''
    const refreshReport = !background && !modal.value && page.value === 'insights'
    if (refreshReport) reports.reportRevision.value++
    if (!background) void refreshTemplates()
    if (!background && !modal.value && overview.value) checks.verifyApplications()
    try {
      const result = await readWorkbench(reading.path, current, reading.controller.signal)
      if (!current() || !result) return
      const next = result.kind === 'summary' ? result.overview : undefined
      if (next && reading.path !== listing.path.value) return refresh()

      // Keep the editor's opening input. Only replace snapshots behind it once
      // both the page and the linked records, when needed, have been verified.
      const active = modal.value === 'details' || modal.value === 'edit' ? detail.value : undefined
      const family = next && active ? await updates.freshFamily(active.id, active.version) : []
      if (!current()) return
      const snapshots = result.kind === 'legacy' ? result.catalogue : family
      if (edit && !snapshots.some(t => t.id === edit.id && t.version > edit.version)) {
        throw new Error('尚未查到草稿变更，请稍后再次核对。')
      }
      checks.verifySnapshots(snapshots)
      if (next) {
        next.rows.forEach(updates.acknowledge)
        if (!background) updates.clear()
        currentPage.value = next.page
        listing.shownPath.value = listPath(next.page, channel.value, stage.value, query.value)
      }
      const initial = !ready.value
      reports.onListRead(overview.value, next, refreshReport, background)
      state.acceptRead(result, family)
      listDirty.value = false

      if (next && !active) {
        if (initial) checks.verifyApplications()
        else if (background) checks.verifyApplications(next.rows)
      }
      // A summary alone cannot establish that all receipts were durably recorded.
      for (const row of next?.rows ?? []) void checks.verifyRow(row)
      if (modal.value === 'details' && !detail.value) {
        modal.value = null
        error.value = '找不到该任务，列表已更新。'
      }
    } catch (e) {
      if (current()) error.value = (e as Error).message
    } finally { listing.finish(reading) }
  }

  return { page, showMenu, isolation, modal, error, state, listing, updates, writes, reports, dialog,
    list: useTaskPage(state, listing), navigate, load, readFamily }
}
