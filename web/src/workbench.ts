import { channels, fetchJson, readTasks, request, stages, validSnapshot, type Channel, type Stage, type Task } from './relay'

export type TaskSummary = Pick<Task, 'id' | 'version' | 'title' | 'channel' | 'status' | 'createdAt' | 'scheduledAt' |
  'sourceTaskId' | 'revisionOf'> &
  { recipientCount: number }
export interface Overview {
  rows: TaskSummary[], page: number, total: number, all: number, audit: number, approved: number, completed: number,
  isolated: number, pending?: number, token: string, reportToken?: string
}
export type Filter = Stage | 'ALL' | 'AUDIT'
export const pageSize = 8

export function listPath(page: number, channel: Channel | 'ALL', stage: Filter, query: string) {
  const params = new URLSearchParams()
  if (page > 1) params.set('page', String(page))
  if (channel !== 'ALL') params.set('channel', channel)
  if (stage !== 'ALL') params.set('stage', stage)
  if (query.trim()) params.set('q', query.trim())
  return params.size ? 'tasks?' + params : 'tasks'
}

export function asSummary(task: Task): TaskSummary {
  const { id, version, title, channel, status, createdAt, scheduledAt, sourceTaskId, revisionOf } = task
  return { id, version, title, channel, status, createdAt, scheduledAt, sourceTaskId, revisionOf, recipientCount: task.receipts.length }
}

export async function readWorkbench(path: string, current: () => boolean, signal?: AbortSignal) {
  const { data, headers } = await fetchJson<Overview | Task[]>(path, undefined, true, signal)
  if (Array.isArray(data)) {
    const legacy = await readTasks(current, { data, headers })
    return legacy && { ...legacy, overview: undefined }
  }
  if (!data || !Array.isArray(data.rows) || typeof data.token !== 'string' || !data.token ||
    (data.reportToken !== undefined && (typeof data.reportToken !== 'string' || !data.reportToken)) ||
    ![data.page, data.total, data.all, data.audit, data.approved, data.completed, data.isolated, data.pending ?? 0]
      .every(n => Number.isSafeInteger(n) && n >= 0) || data.page < 1 || data.total > data.all ||
    data.page > Math.max(1, Math.ceil(data.total / pageSize)) ||
    data.rows.length !== Math.min(pageSize, data.total - (data.page - 1) * pageSize) ||
    !data.rows.every(row => row && typeof row.id === 'string' && row.id && typeof row.title === 'string' &&
      [row.sourceTaskId, row.revisionOf].every(id => id == null || (typeof id === 'string' && id && id !== row.id)) &&
      !(row.sourceTaskId && row.revisionOf) &&
      Number.isSafeInteger(row.version) && row.version > 0 && Object.hasOwn(channels, row.channel) &&
      Object.hasOwn(stages, row.status) && Number.isSafeInteger(row.recipientCount) && row.recipientCount > 0 &&
      Number.isFinite(Date.parse(row.createdAt)) && (row.status !== 'SCHEDULED' || Number.isFinite(Date.parse(row.scheduledAt!)))) ||
    new Set(data.rows.map(row => row.id)).size !== data.rows.length) {
    throw new Error('任务摘要不完整，请刷新后重试。')
  }
  return { tasks: [] as Task[], isolated: data.isolated, overview: data }
}

export async function readFamily(id: string, minimumVersion = 1) {
  const { data: tasks, headers } = await fetchJson<Task[]>('tasks/' + encodeURIComponent(id) + '/family')
  if (!Array.isArray(tasks) || !tasks.every(t => validSnapshot(t)) ||
    new Set(tasks.map(t => t.id)).size !== tasks.length ||
    !tasks.some(t => t.id === id && t.version >= minimumVersion)) throw new Error('任务详情不完整，请刷新后重试。')
  return { tasks, listToken: headers.get('X-Relay-List-Token'), reportToken: headers.get('X-Relay-Report-Token') }
}

export async function matchesFamily(id: string, members: Map<string, Task>) {
  const versions = await request<Pick<Task, 'id' | 'version'>[]>('tasks/' + encodeURIComponent(id) + '/family-versions')
  return Array.isArray(versions) && versions.length === members.size &&
    new Set(versions.map(row => row.id)).size === members.size &&
    versions.every(row => members.has(row.id) && members.get(row.id)!.version === row.version)
}
