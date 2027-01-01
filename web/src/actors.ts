import { labels, t } from './i18n'
import type { Task } from './relay'

const roles = {
  AUTHOR: '创建人', REVIEWER: '初审员', VERIFIER: '复核员', ADMIN: '管理员',
}
export const demoActors = labels(roles)
export type Actor = keyof typeof demoActors
export type EventActor = Actor | 'SYSTEM' | 'LEGACY'
export const actorNames: Record<EventActor, string> = labels({
  ...roles, SYSTEM: '系统调度', LEGACY: '历史未记录',
})

export function canCreate(actor: Actor) {
  return actor === 'AUTHOR' || actor === 'ADMIN'
}

function recordedActor(actor: EventActor | undefined, historical: Actor) {
  return !actor || actor === 'LEGACY' ? historical : actor
}

export function taskAccess(task: Task, actor: Actor) {
  const creator = recordedActor(task.events[0]?.actor, 'AUTHOR')
  const owner = actor === creator
  const canCancel = owner || actor === 'ADMIN'
  if (task.status !== 'PENDING' && task.status !== 'REVIEW') {
    return {
      canCancel, canAct: owner,
      hint: owner ? '' : t('请切换为「{role}」处理这项任务。', { role: actorNames[creator] }),
    }
  }

  const initial = task.status === 'PENDING'
  const reviewer = recordedActor(task.events.find(e => e.action === 'APPROVE')?.actor, 'REVIEWER')
  const role = initial ? 'REVIEWER' : 'VERIFIER'
  const repeat = !initial && actor === reviewer
  // A legacy creation may omit the actor while owner-only actions still identify a participant.
  const participated = owner || task.events.some(e => e.actor === actor &&
    ['EDIT', 'SUBMIT', 'SCHEDULE', 'UNSCHEDULE', 'RELEASE'].includes(e.action))
  const canAct = !participated && !repeat && (actor === role || actor === 'ADMIN')
  const reason = participated ? '不能审核自己创建的任务。' : repeat ? '不能同时担任初审和复核。' : ''
  return {
    canCancel, canAct,
    hint: canAct ? '' : t(reason) + t(initial ? '请切换为「{role}」进行初审。' : '请切换为「{role}」进行复核。', { role: demoActors[role] }),
  }
}
