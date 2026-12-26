import type { Task } from './relay'

export function generation(task: Task) {
  return task.generation ?? (task.sourceTaskId || task.revisionOf ? 1 : 0)
}

export function applications(tasks: readonly Task[], field: 'sourceTaskId' | 'revisionOf', parent: string) {
  return tasks.filter(task => task[field] === parent).sort((a, b) => generation(a) - generation(b))
}

export function isSuccessor(current: Task, next: Task) {
  return next.previousAttemptId === current.id && generation(next) === generation(current) + 1 &&
    (current.sourceTaskId ? next.sourceTaskId === current.sourceTaskId : next.revisionOf === current.revisionOf)
}

// A rejected revision is a new revision source, not a second application for the older version.
export function canRequestAgain(task: Task, latest?: Task) {
  if (latest?.id !== task.id || task.events.some(event => event.action === 'DISPATCH') ||
    task.receipts.some(r => r.status === 'DELIVERED' || r.status === 'FAILED')) return false
  if (task.sourceTaskId) return task.status === 'CANCELLED' || task.status === 'REJECTED'
  return !!task.revisionOf && task.status === 'CANCELLED'
}
