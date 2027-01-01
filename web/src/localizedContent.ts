import samples from '../../server/src/main/resources/sample-titles.json' with { type: 'json' }
import templates from '../../server/src/main/resources/template-catalog.json' with { type: 'json' }
import { en, t } from './i18n'
import type { Task, Template } from './relay'

const catalog = new Map(templates.map(row => [row.id, row]))

function currentTemplate(item: Template) {
  const match = catalog.get(item.id)
  return en.value && match?.version === item.version && match.channel === item.channel ? match : undefined
}

export function templateName(item: Template) {
  const match = currentTemplate(item)
  return match && match.name === item.name ? match.nameEn : item.name
}

export function variableLabel(item: Pick<Template, 'dateVariable'>) {
  return t(item.dateVariable?.label ?? '')
}

export function templateContent(item: Template) {
  const match = currentTemplate(item)
  return match && match.content === item.content ? match.contentEn : item.content
}

// Identify the built-in version first. The exact snapshot guard protects custom and archived wording.
export function taskContent(task: Pick<Task, 'templateId' | 'templateVersion' | 'variables' | 'channel' | 'content'>) {
  const match = catalog.get(task.templateId)
  if (!en.value || !match || match.channel !== task.channel) return task.content
  const version = task.templateVersion ?? 1
  const variables = task.variables ?? {}
  if (version === 1) {
    return !Object.keys(variables).length && task.content === match.content ? match.contentEn : task.content
  }
  const field = match.dateVariable
  if (version !== match.version || !field || Object.keys(variables).length !== 1) return task.content
  const date = variables[field.key]
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date) || task.content !== match.content + field.label + '：' + date + '。') {
    return task.content
  }
  return match.contentEn + ' ' + t(field.label) + ' ' + date + '.'
}

type Title = Pick<Task, 'id' | 'title' | 'sourceTaskId' | 'revisionOf'>

export function englishTitle(task: Title) {
  // A typed title that happens to match a sample or start with "重试" must stay untouched.
  const retry = !!task.sourceTaskId && task.title.startsWith('重试 · ')
  const original = retry ? task.title.slice('重试 · '.length) : task.title
  const id = task.sourceTaskId || task.revisionOf || task.id
  const sample = samples.find(item => item.id === id && item.title === original)
  return (retry ? 'Retry · ' : '') + (sample?.en ?? original)
}

export function taskTitle(task: Title) {
  return en.value ? englishTitle(task) : task.title
}

export function eventNote(event: Task['events'][number], taskId?: string) {
  const note = event.note ?? ''
  if (!en.value || !note) return note
  // Review comments and free-form notes belong to the author, even when they match a UI label.
  if (event.action === 'REJECT' && taskId === 'RD-1002' && note === '请在邀请中补充调研截止日期。') {
    return 'Please add the survey deadline to the invitation.'
  }
  if (event.action === 'EDIT' && note.startsWith('已修改')) {
    return 'Updated ' + note.slice(3).split('、').map(field => field === '模板变量' ? 'template variables' :
      field === '消息模板' ? 'message template' : t(field).toLowerCase()).join(', ')
  }
  if (event.action === 'CREATE') {
    if (note === '根据驳回意见创建修订草稿') return 'Revision created from review feedback'
    if (note === '仅重试原任务的失败项') return 'Retrying failed recipients only'
    const attempt = /^第 (\d+) 次申请(修订|重试)，/.exec(note)
    if (attempt) return attempt[2] === '修订' ? 'Revision ' + attempt[1] + ' keeps the cancelled draft’s changes'
      : 'Retry request ' + attempt[1] + ' includes only failed recipients'
  }
  if (event.actor === 'SYSTEM') {
    if (note === '定时投递') return 'Scheduled delivery'
    if (note === '模板日期已过（UTC），终止投递') return 'Template date passed (UTC). Delivery stopped.'
    const delayed = /^超过允许延迟的 (\d+) 分钟，(终止投递|请创建人确认)$/.exec(note)
    if (delayed) return 'Delay exceeded ' + delayed[1] + ' min. ' +
      (delayed[2] === '终止投递' ? 'Delivery stopped.' : 'Awaiting author confirmation.')
  }
  return note
}
