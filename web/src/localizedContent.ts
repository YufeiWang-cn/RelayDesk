import samples from '../../server/src/main/resources/sample-titles.json' with { type: 'json' }
import { en, t } from './i18n'
import type { Task, Template } from './relay'

// Translate only known catalog text. Archived templates with different wording stay verbatim.
const catalog: Record<string, [string, string, string, string]> = {
  arrival: ['包裹到站提醒', 'Parcel pickup reminder', '你的包裹已送达自提点。请在开放时间内凭取件码领取。',
    'Your parcel has arrived at the pickup point. Bring your pickup code during opening hours.'],
  weekly: ['每周精选周报', 'Weekly highlights', '本周精选已更新。打开工作台，查看你关注的专题与下周活动日历。',
    'This week’s highlights are ready. Open your workspace to see the topics you follow and next week’s events.'],
  exhibition: ['展览预约邀请', 'Exhibition invitation', '周末影像展开放预约。点击预约卡片，选择适合你的观展时段。',
    'Reservations for the weekend photo exhibition are open. Select a time on the reservation card.'],
  event: ['活动报名确认', 'Event registration', '报名成功。活动开始前半小时开放签到，请提前准备好电子入场券。',
    'Registration confirmed. Check-in opens 30 minutes before the event. Have your digital ticket ready.'],
  welcome: ['新成员欢迎信', 'Welcome message', '欢迎加入社区！请从新手指南开始，了解如何创建第一个收藏夹。',
    'Welcome to the community! See the getting started guide to create your first collection.'],
  survey: ['体验反馈邀请', 'Feedback invitation', '感谢参与本次体验。请选择评价卡片中的选项，分享你的使用感受。',
    'Thank you for taking part. Choose an option on the feedback card to tell us about your experience.'],
}

export function templateName(item: Pick<Template, 'name' | 'id'>) {
  const match = catalog[item.id]
  return en.value && match?.[0] === item.name ? match[1] : item.name
}

export function variableLabel(item: Pick<Template, 'dateVariable'>) {
  return t(item.dateVariable?.label ?? '')
}

export function templateContent(item: Pick<Template, 'content' | 'id'>) {
  return taskContent({ templateId: item.id, content: item.content })
}

export function taskContent(task: Pick<Task, 'templateId' | 'content' | 'variables' | 'templateVersion'>) {
  const match = catalog[task.templateId]
  if (!en.value || !match || !task.content.startsWith(match[2])) return task.content
  const suffix = task.content.slice(match[2].length)
  if (!suffix) return match[3]
  const date = /^(活动日期|调研截止日期)：(\d{4}-\d{2}-\d{2})。$/.exec(suffix)
  return date ? match[3] + ' ' + t(date[1]) + ' ' + date[2] + '.' : task.content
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

export function failureReason(reason?: string | null) {
  return t(reason ?? '')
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
