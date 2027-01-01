import { computed, ref, shallowRef, watch } from 'vue'
import type { useListQuery } from './listQuery'
import type { Task } from './relay'
import { asSummary, legacyFamily, legacyPage, pageSize, type WorkbenchRead } from './workbench'

// The catalogue is a full set of verified cursor pages. A remote family is always
// partial and must never become the input to local totals or a delivery report.
export function useTaskState() {
  let revision = 0
  const snapshot = shallowRef<WorkbenchRead & { read: number }>()
  const isolation = computed(() => ({ count: snapshot.value?.isolated ?? 0, read: snapshot.value?.read ?? 0 }))
  const ready = computed(() => !!snapshot.value)
  const overview = computed(() => snapshot.value?.kind === 'summary' ? snapshot.value.overview : undefined)
  const catalogue = computed(() => snapshot.value?.kind === 'legacy' ? snapshot.value.catalogue : [])
  const remoteFamily = shallowRef<Task[]>([])
  const taskId = ref('')
  const members = computed(() => snapshot.value?.kind === 'legacy'
    ? legacyFamily(catalogue.value, taskId.value) : remoteFamily.value)
  const detail = computed(() => members.value.find(t => t.id === taskId.value))

  function acceptRead(read: WorkbenchRead, family: Task[] = []) {
    snapshot.value = { ...read, read: ++revision }
    remoteFamily.value = read.kind === 'summary' ? family : []
  }

  function currentVersion(id: string) {
    const task = overview.value ? remoteFamily.value.find(t => t.id === id) : catalogue.value.find(t => t.id === id)
    const row = overview.value?.rows.find(t => t.id === id)
    return task && (!row || task.version >= row.version) ? task : row
  }

  function acceptFamily(family: Task[]) {
    remoteFamily.value = family
  }

  function replace(task: Task) {
    const read = snapshot.value
    const next = (read?.kind === 'legacy' ? read.catalogue : remoteFamily.value).slice()
    const index = next.findIndex(previous => previous.id === task.id)
    if (index < 0) next.unshift(task)
    else next[index] = task
    if (read?.kind === 'legacy') {
      snapshot.value = { ...read, catalogue: next }
      return
    }
    remoteFamily.value = next
    if (read?.kind === 'summary') {
      const rows = read.overview.rows.map(row => row.id === task.id ? asSummary(task) : row)
      snapshot.value = { ...read, overview: { ...read.overview, rows } }
    }
  }

  return { overview, catalogue, isolation, members, detail, taskId, ready, acceptRead, acceptFamily, currentVersion, replace }
}

export type TaskState = ReturnType<typeof useTaskState>

export function useTaskPage({ overview, catalogue }: TaskState, listing: ReturnType<typeof useListQuery>) {
  const { currentPage, stage, channel, query } = listing
  const page = computed(() => overview.value ??
    legacyPage(catalogue.value, currentPage.value, channel.value, stage.value, query.value))
  const numPages = computed(() => Math.max(1, Math.ceil(page.value.total / pageSize)))
  watch(numPages, n => { if (!overview.value) currentPage.value = Math.min(currentPage.value, n) })
  const changingFilter = computed(() => !!overview.value && listing.changing.value)
  return { page, numPages, changingFilter }
}
