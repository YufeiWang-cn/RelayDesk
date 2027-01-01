import { Mail, MessageSquare, MessagesSquare } from '@lucide/vue'
import { labels, t, en } from './i18n'
import { eventNote } from './localizedContent'
export { taskTitle, templateName, templateContent, variableLabel, taskContent, eventNote, failureReason } from './localizedContent'
import { taskAccess, type Actor, type EventActor } from './actors'

export const channels = {
  SMS: { get name() { return t('短信') }, icon: MessageSquare },
  EMAIL: { get name() { return t('邮件') }, icon: Mail },
  RCS: { get name() { return t('富媒体消息') }, icon: MessagesSquare },
}
export type Channel = keyof typeof channels
export const channelIds: Channel[] = ['SMS', 'EMAIL', 'RCS']
export const stages = labels({
  DRAFT: '草稿', PENDING: '待初审', REVIEW: '待复核', APPROVED: '待发送', SCHEDULED: '已排期',
  ON_HOLD: '待人工确认', REJECTED: '已驳回', COMPLETED: '已完成', EXPIRED: '已过期', CANCELLED: '已取消',
})
export type Stage = keyof typeof stages
export const receiptLabels = {
  get WAITING() { return en.value ? 'Waiting' : '待发送' },
  get NOT_SENT() { return t('未投递') },
  get BLOCKED() { return t('已拦截') },
  get DELIVERED() { return t('已送达') },
  get FAILED() { return t('发送失败') },
}
export type ReceiptStatus = keyof typeof receiptLabels
export interface Group {
  id: string
  name: string
  recipients: string[]
  version: number
}
export function recipientStats(entries: string[]) {
  const unique = [...new Set(entries)]
  const invalid = entries.filter(r => !/^demo-(?!000)\d{3}$/.test(r)).length
  const blocked = unique.filter(r => r === 'demo-013' || r === 'demo-099').length
  let problem = ''
  if (entries.length > 100) problem = t('最多可输入 100 项，请减少收件人数量。')
  else if (invalid) problem = t('有 {n} 项编号无效，请使用 demo-001 至 demo-999。', { n: invalid })
  else if (blocked && blocked === unique.length) problem = t('所有收件人均会被拦截，请添加其他虚拟编号。')
  return { unique, invalid, blocked, problem }
}
export interface Template {
  id: string
  name: string
  channel: Channel
  content: string
  version: number
  dateVariable: { key: string, label: string } | null
}
export interface Task {
  id: string
  sourceTaskId?: string | null
  revisionOf?: string | null
  generation?: number
  previousAttemptId?: string | null
  scheduledAt?: string | null
  deliveryPolicy?: { maxDelayMinutes: number, onLate: 'EXPIRE' | 'HOLD' }
  title: string
  templateId: string
  templateVersion?: number
  variables?: Record<string, string>
  channel: Channel
  content: string
  status: Stage
  version: number
  createdAt: string
  updatedAt: string
  receipts: { recipient: string, status: ReceiptStatus, failureReason?: string }[]
  events: { action: string, at: string, note: string, actor?: EventActor, eventConfirmed?: boolean }[]
}
// Never discard a known task or unlock its actions on a partial response.
export function validSnapshot(task: Task, previous?: Task) {
  return typeof task?.id === 'string' && !!task.id && Number.isSafeInteger(task.version) && task.version > 0 &&
    (!previous || (task.id === previous.id && task.version >= previous.version)) &&
    Object.hasOwn(stages, task.status) && Object.hasOwn(channels, task.channel) &&
    (task.status === 'SCHEDULED'
      ? typeof task.scheduledAt === 'string' && Number.isFinite(Date.parse(task.scheduledAt))
      : task.scheduledAt == null) &&
    typeof task.title === 'string' && typeof task.content === 'string' &&
    Array.isArray(task.events) && task.events.length > 0 && task.events.every(e => typeof e?.action === 'string') &&
    Array.isArray(task.receipts) && task.receipts.length > 0 &&
    task.receipts.every(r => {
      if (typeof r?.recipient !== 'string') return false
      if (r.status === 'BLOCKED') return true
      if (task.status === 'COMPLETED') return r.status === 'DELIVERED' || r.status === 'FAILED'
      if (task.status === 'EXPIRED' || task.status === 'CANCELLED' || task.status === 'REJECTED') return r.status === 'NOT_SENT'
      return r.status === 'WAITING'
    })
}
export function validRetryRecipients(task: Task) {
  const failed = task.receipts.filter(r => r.status === 'FAILED').map(r => r.recipient)
  const { unique, problem } = recipientStats(failed)
  return failed.length > 0 && !problem && unique.length === failed.length
}
export function needsDeadline(task: Task) {
  return task.status === 'DRAFT' && !!task.revisionOf && task.templateId === 'survey' && !task.variables?.deadline
}
export function canEditDraft(task: Task, actor: Actor) {
  return task.status === 'DRAFT' && !task.sourceTaskId && taskAccess(task, actor).canAct
}
export function hasVisibleText(text: string) {
  return /[\p{L}\p{N}\p{P}\p{S}]/u.test(text.replace(/[\u115f\u1160\u2800\u3164\uffa0]/gu, ''))
}
export function rejectionReason(task?: Task) {
  const rejection = task?.events.find(event => event.action === 'REJECT')
  const reason = rejection ? eventNote(rejection, task?.id).trim() : ''
  return hasVisibleText(reason) ? reason : t('暂无驳回意见')
}
const actions = {
  SUBMIT: '提交初审', APPROVE: '初审通过', CONFIRM: '复核通过',
  DISPATCH: '模拟发送', SCHEDULE: '定时发送', UNSCHEDULE: '撤销定时', RELEASE: '恢复待发送',
  REJECT: '驳回', CANCEL: '取消任务',
}
export const actionLabels = labels(actions)
export type Action = keyof typeof actionLabels
export const eventLabels: Record<string, string> = labels({
  CREATE: '创建草稿', EDIT: '编辑草稿', ...actions, REJECT: '已驳回', DISPATCH: '完成模拟发送', CANCEL: '已取消任务',
  SCHEDULE: '设置定时发送', UNSCHEDULE: '已撤销定时', EXPIRE: '已过期', HOLD: '待人工确认',
})

const two = (n: number) => String(n).padStart(2, '0')
export function localTime(iso: string, withSeconds = false) {
  const d = new Date(iso)
  return d.getFullYear() + '-' + two(d.getMonth() + 1) + '-' + two(d.getDate()) +
    ' ' + two(d.getHours()) + ':' + two(d.getMinutes()) + (withSeconds ? ':' + two(d.getSeconds()) : '')
}

export class ApiError extends Error {
  status: number
  code?: string
  constructor(message: string, status: number, code?: string) {
    super(message)
    this.status = status
    this.code = code
  }
  get starting() {
    return this.status === 503 && this.code === 'SERVICE_STARTING'
  }
  get uncertainWrite() {
    // The startup gate rejects this request before it reaches any write operation.
    if (this.starting) return false
    return this.status === 0 || this.status === 408 || this.status >= 500 || (this.status >= 200 && this.status < 300)
  }
}
type WriteRequest = { actor: Actor, method?: 'POST' | 'PUT' | 'DELETE', body?: unknown, key?: string, eventConfirmed?: boolean }
export async function request<T>(path: string, write?: WriteRequest): Promise<T> {
  return (await fetchJson<T>(path, write)).data
}

type JsonResponse<T> = { data: T, headers: Headers }
export async function fetchJson<T>(path: string, write?: WriteRequest, summary = false, signal?: AbortSignal): Promise<JsonResponse<T>> {
  const controller = new AbortController()
  const cancel = () => controller.abort()
  if (signal?.aborted) cancel()
  else signal?.addEventListener('abort', cancel, { once: true })
  const timer = setTimeout(() => controller.abort(), 15000)
  try {
    const response = await fetch('/api/' + path, {
      method: write ? write.method ?? 'POST' : 'GET',
      headers: {
        Accept: 'application/json',
        // Older local servers ignore the view header and still honor cursor pagination.
        ...(summary ? { 'X-Relay-View': 'summary', 'X-Relay-Page-Size': '100' } : {}),
        ...(write ? { 'X-Relay-Actor': write.actor } : {}),
        ...(write?.body !== undefined ? { 'Content-Type': 'application/json' } : {}),
        ...(write?.key ? { 'Idempotency-Key': write.key } : {}),
        ...(write?.eventConfirmed ? { 'X-Relay-Event-Confirmed': 'true' } : {}),
      },
      body: write?.body === undefined ? undefined : JSON.stringify(write.body),
      signal: controller.signal,
      cache: 'no-store',
    })
    const data = await response.json().catch(() => undefined)
    if (!response.ok) throw new ApiError(data?.message || '请求失败（' + response.status + '），请稍后重试。', response.status, data?.code)
    if (data === undefined) throw new ApiError('未收到有效数据，请检查本地服务。', response.status)
    return { data: data as T, headers: response.headers }
  } catch (err) {
    if (err instanceof ApiError) throw err
    throw new ApiError(controller.signal.aborted ? '请求超时，请刷新核对任务状态。' : '无法连接本地服务，请检查服务状态后重试。', 0)
  } finally {
    signal?.removeEventListener('abort', cancel)
    clearTimeout(timer)
  }
}

type TaskPage = { rows: Task[], next: string | null, skipped: number }
function taskPage(before: string | null, { data: rows, headers }: JsonResponse<Task[]>): TaskPage {
  const next = headers.get('X-Relay-Next-Before')
  const skipped = headers.get('X-Relay-Isolated-Count') ?? '0'
  if (!Array.isArray(rows) || !/^\d+$/.test(skipped) || !Number.isSafeInteger(Number(skipped))) {
    throw new Error('任务数据不完整，请重试。')
  }
  if (next !== null && (!/^[1-9]\d{0,18}$/.test(next) || (before !== null && BigInt(next) >= BigInt(before)))) {
    throw new Error('任务列表分页游标无效，请重试。')
  }
  return { rows, next, skipped: Number(skipped) }
}

// Keep the last complete view until every page has arrived, including isolated-only pages.
export async function readTasks(current: () => boolean, first: JsonResponse<Task[]>) {
  const tasks: Task[] = []
  const seen = new Set<string>()
  let isolated = 0
  let before: string | null = null
  do {
    const page: TaskPage = taskPage(before, before === null ? first : await fetchJson<Task[]>('tasks?limit=100&before=' + before))
    if (!current()) return
    for (const task of page.rows) {
      if (!validSnapshot(task) || seen.has(task.id)) throw new Error('任务数据不完整，请重试。')
      seen.add(task.id)
      tasks.push(task)
    }
    isolated += page.skipped
    before = page.next
  } while (before !== null)
  return { tasks, isolated }
}
