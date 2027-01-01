import { t } from './i18n'
import { localTime, type Task } from './relay'

export function contentDate(task: Task) {
  return task.variables?.deadline || task.variables?.eventDate
}

// The content date ends at the next UTC midnight (exclusive).
export function expiresAt(task: Task) {
  const date = contentDate(task)
  return date ? Date.parse(date + 'T00:00:00Z') + 86_400_000 : Infinity
}

// The server accepts automatic delivery exactly at the delay limit (inclusive).
export function delayLimit(task: Task, schedule = task.scheduledAt) {
  return schedule && task.deliveryPolicy
    ? Date.parse(schedule) + task.deliveryPolicy.maxDelayMinutes * 60_000
    : Infinity
}

export function policySummary(task: Task) {
  const policy = task.deliveryPolicy
  if (!policy) return t('此任务未记录最大延迟，超时处理以系统判定为准。')
  const minutes = policy.maxDelayMinutes
  return policy.onLate === 'EXPIRE'
    ? t('最多延迟 {minutes} 分钟，超时自动过期。', { minutes })
    : t('最多延迟 {minutes} 分钟，超时转为待人工确认。', { minutes })
}

export function scheduleWindow(task: Task, schedule: string) {
  if (!schedule || !task.deliveryPolicy) return ''
  const end = Math.min(delayLimit(task, schedule), expiresAt(task) - 1)
  if (!Number.isFinite(end) || end < Date.parse(schedule)) return ''
  return t('自动投递最晚时间（本机）{end}', { end: localTime(new Date(end).toISOString(), true) })
}

export function dueForCheck(task: Task, now: number) {
  if (task.status === 'SCHEDULED' && task.scheduledAt && Date.parse(task.scheduledAt) <= now) return true
  return ['PENDING', 'REVIEW', 'APPROVED', 'SCHEDULED', 'ON_HOLD'].includes(task.status) && now >= expiresAt(task)
}
