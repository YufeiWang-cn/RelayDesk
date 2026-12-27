import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { actorHeaders, advanceTask, createDraft, detailActor, type Actor } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const taskId = (page: Page) => page.locator('dialog .task-id')
const intent = (task: Task) => ({ version: task.version, generation: task.generation })

async function post(request: APIRequestContext, task: Task, endpoint: string, data: object, actor: Actor = 'AUTHOR') {
  return request.post('/api/tasks/' + task.id + '/' + endpoint, { headers: actorHeaders(actor), data })
}

async function derive(request: APIRequestContext, source: Task, endpoint: 'retry-draft' | 'revision'): Promise<Task> {
  const response = await post(request, source, endpoint, { version: source.version })
  expect(response.status()).toBe(201)
  const task: Task = await response.json()
  expect(task.generation).toBe(1)
  expect(task.previousAttemptId ?? null).toBeNull()
  return task
}

async function cancel(request: APIRequestContext, task: Task): Promise<Task> {
  const response = await post(request, task, 'actions', { action: 'CANCEL', version: task.version })
  expect(response.status()).toBe(200)
  return response.json()
}

async function reject(request: APIRequestContext, task: Task, note: string): Promise<Task> {
  const pending = await advanceTask(request, task, 'SUBMIT')
  const response = await post(request, pending, 'actions', { action: 'REJECT', version: pending.version, note }, 'REVIEWER')
  expect(response.status()).toBe(200)
  return response.json()
}

async function failedDelivery(request: APIRequestContext, title: string) {
  const draft = await createDraft(request, randomUUID(), {
    title, templateId: 'event', recipients: ['demo-001', 'demo-010', 'demo-013', 'demo-020'],
    variables: { eventDate: '2099-12-31' },
  })
  expect(draft.generation).toBe(0)
  return advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
}

async function open(page: Page, task: Task) {
  await page.goto('/')
  await page.getByRole('searchbox').fill(task.id)
  await button(page, '查看 ' + task.title).click()
  await expect(taskId(page)).toHaveText(task.id)
}

async function reapply(page: Page, previous: Task): Promise<Task> {
  await button(page, '重新申请').click()
  await expect(detailActor(page)).toBeDisabled()
  const [response] = await Promise.all([
    page.waitForResponse('**/api/tasks/' + previous.id + '/reapply'),
    button(page, '确认重新申请').click(),
  ])
  expect(response.request().postDataJSON()).toEqual(intent(previous))
  expect(response.request().headers()['x-relay-actor']).toBe('AUTHOR')
  expect(response.status()).toBe(201)
  const draft: Task = await response.json()
  expect(draft).toMatchObject({
    previousAttemptId: previous.id, generation: previous.generation! + 1,
    version: 1, status: 'DRAFT', content: previous.content,
    templateVersion: previous.templateVersion, variables: previous.variables,
  })
  expect(draft.events.map(e => e.action)).toEqual(['CREATE'])
  await expect(taskId(page)).toHaveText(draft.id)
  await expect(button(page, '提交初审')).toBeEnabled()
  return draft
}

async function inspectAttempt(page: Page, link: string, task: Task) {
  await button(page, link).click()
  await expect(taskId(page)).toHaveText(task.id)
  const kind = task.sourceTaskId ? '重试' : '修订'
  await expect(page.locator('.attempt-generation')).toHaveText(kind + ' · 第 ' + task.generation + ' 次申请')
  await expect(button(page, '重新申请')).toHaveCount(0)
}

test('retries retain their full history but only the delivered attempt counts toward recovery', async ({ page, request }) => {
  const original = await failedDelivery(request, '三次申请的投递统计')
  const first = await reject(request, await derive(request, original, 'retry-draft'), '请确认重试范围')
  await open(page, first)
  await detailActor(page).selectOption('ADMIN')
  await expect(button(page, '重新申请')).toHaveCount(0)
  expect((await post(request, first, 'reapply', intent(first), 'ADMIN')).status()).toBe(403)
  await detailActor(page).selectOption('AUTHOR')
  const second = await reapply(page, first)
  await expect(button(page, '编辑草稿')).toHaveCount(0)
  await button(page, '取消任务').click()
  await button(page, '确认取消任务').click()
  await expect(page.locator('.detail-title')).toContainText('已取消')
  const cancelled: Task = await (await request.get('/api/tasks/' + second.id)).json()
  const third = await reapply(page, cancelled)
  for (const draft of [second, third]) {
    expect(draft.sourceTaskId).toBe(original.id)
    expect(draft.content).toBe(original.content)
    expect(draft.receipts).toEqual([
      { recipient: 'demo-010', status: 'WAITING' },
      { recipient: 'demo-020', status: 'WAITING' },
    ])
  }
  await expect(button(page, '编辑草稿')).toHaveCount(0)
  await inspectAttempt(page, '上一次申请', cancelled)
  await inspectAttempt(page, '上一次申请', first)
  await expect(button(page, '上一次申请')).toHaveCount(0)
  await inspectAttempt(page, '下一次申请', cancelled)
  await inspectAttempt(page, '下一次申请', third)
  await expect(button(page, '下一次申请')).toHaveCount(0)
  await button(page, '查看原任务').click()
  await expect(taskId(page)).toHaveText(original.id)
  await inspectAttempt(page, '查看重试任务', third)

  await button(page, '提交初审').click()
  await button(page, '确认提交初审').click()
  await expect(page.locator('.detail-title')).toContainText('待初审')
  const pending: Task = await (await request.get('/api/tasks/' + third.id)).json()
  const sent = await advanceTask(request, pending, 'APPROVE', 'CONFIRM', 'DISPATCH')
  expect(sent.events.map(e => e.action)).toEqual(['CREATE', 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH'])

  // Replaying the first request must return its immediate successor, not the latest attempt.
  const replay = await post(request, first, 'reapply', intent(first))
  expect(replay.status()).toBe(200)
  expect(await replay.json()).toEqual(cancelled)
  expect(await (await request.get('/api/tasks/' + first.id)).json()).toEqual(first)

  // Isolate this chain from other specs sharing the same in-memory server.
  await page.route('**/api/tasks', async route => {
    const response = await page.request.get('/api/tasks')
    const tasks: Task[] = await response.json()
    const chain = tasks.filter(task => task.id === original.id || task.sourceTaskId === original.id)
    expect(chain).toHaveLength(4)
    // The highest generation is authoritative even when the list is oldest first.
    await route.fulfill({ response, json: chain.reverse() })
  })
  await page.reload()
  await button(page, '投递分析').click()
  for (const [metric, value] of Object.entries({
    tasks: '1', attempted: '3', blocked: '1', recovered: '1', remaining: '1', rate: '66.7%',
  })) {
    await expect(page.locator('[data-metric="' + metric + '"]')).toHaveText(value)
  }
  await expect(page.locator('.unresolved-row')).toHaveCount(1)
  await button(page, '查看原任务 ' + original.title).click()
  await inspectAttempt(page, '查看重试任务', sent)
  await expect(page.locator('.detail-title')).toContainText('已完成')
  await page.locator('.attempts summary').click()
  await expect(page.locator('.attempts ol button span')).toHaveText([
    '第 1 次 · 已驳回', '第 2 次 · 已取消', '第 3 次 · 已完成',
  ])
  await page.locator('.attempts ol button').first().click()
  await expect(taskId(page)).toHaveText(first.id)
  await expect(button(page, '重新申请')).toHaveCount(0)
})

test('a cancelled revision retains its edits and the original reason, while a rejection starts a new revision', async ({ page, request }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  const note = '请调整截止日期和调研范围'
  const original = await reject(request, await createDraft(request, randomUUID(), {
    title: '修订取消后继续', templateId: 'survey', variables: { deadline: '2099-08-01' }, recipients: ['demo-041'],
  }), note)
  const first = await derive(request, original, 'revision')
  const edits = {
    title: '延长调研时间', templateId: 'survey', variables: { deadline: '2099-08-15' },
    recipients: ['demo-042', 'demo-043'],
  }
  const edited = await post(request, first, 'edit', { ...edits, version: first.version })
  expect(edited.status()).toBe(200)
  const cancelled = await cancel(request, await edited.json())
  await open(page, cancelled)
  const second = await reapply(page, cancelled)
  expect(second.revisionOf).toBe(original.id)
  expect(second.title).toBe(edits.title)
  expect(second.variables).toEqual(edits.variables)
  expect(second.receipts.map(r => r.recipient)).toEqual(edits.recipients)
  expect(second.receipts.map(r => r.status)).toEqual(['WAITING', 'WAITING'])
  await expect(page.locator('.detail .rejection-note')).toContainText(note)
  await button(page, '查看上一版').click()
  await expect(taskId(page)).toHaveText(original.id)
  await inspectAttempt(page, '查看修订任务', second)
  await button(page, '编辑草稿').click()
  await expect(page.locator('form .rejection-note')).toContainText(note)
  await expect(page.locator('#template-date')).toHaveValue(edits.variables.deadline)
  await expect(page.locator('#recipients')).toHaveValue(/demo-042.*demo-043/)
  await page.locator('#title').fill('再申请后继续编辑')
  await button(page, '保存修改').click()
  await expect(page.locator('.detail-title')).toContainText('再申请后继续编辑')
  await button(page, '提交初审').click()
  await button(page, '确认提交初审').click()
  await expect(page.locator('.detail-title')).toContainText('待初审')
  await detailActor(page).selectOption('REVIEWER')
  await button(page, '驳回').click()
  const nextNote = '请重新核对活动范围'
  await page.locator('#reason').fill(nextNote)
  await button(page, '确认驳回').click()
  await expect(page.locator('.detail-title')).toContainText('已驳回')
  await detailActor(page).selectOption('AUTHOR')
  await expect(button(page, '重新申请')).toHaveCount(0)
  const rejected: Task = await (await request.get('/api/tasks/' + second.id)).json()
  expect((await post(request, rejected, 'reapply', intent(rejected))).status()).toBe(409)
  await button(page, '修订草稿').click()
  await button(page, '创建修订草稿').click()
  await expect(page.locator('.detail .rejection-note')).toContainText(nextNote)
  const id = await taskId(page).innerText()
  const next: Task = await (await request.get('/api/tasks/' + id)).json()
  expect(next).toMatchObject({ generation: 1, revisionOf: rejected.id, status: 'DRAFT' })
  expect(next.previousAttemptId ?? null).toBeNull()
  expect(await (await request.get('/api/tasks/' + cancelled.id)).json()).toEqual(cancelled)
  expect(await (await request.get('/api/tasks/' + original.id)).json()).toEqual(original)
})

test('lost reapplication responses reconcile through a list refresh without a second write', async ({ page, request }) => {
  const original = await failedDelivery(request, '重新申请响应丢失')
  const first = await cancel(request, await derive(request, original, 'retry-draft'))
  await open(page, first)
  const target = '**/api/tasks/' + first.id + '/reapply'
  let writes = 0
  await page.route(target, async route => {
    writes++
    const response = await route.fetch()
    expect(response.status()).toBe(201)
    // A second tab submits the new draft before the first tab can reconcile the lost response.
    await advanceTask(request, await response.json(), 'SUBMIT')
    await route.abort('failed')
  })
  await page.route(/\/api\/tasks(?:\?.*)?$/, route => route.abort('failed'), { times: 1 })
  await button(page, '重新申请').click()
  await button(page, '确认重新申请').click()
  const retry = page.getByRole('dialog').getByRole('button', { name: '重试刷新', exact: true })
  await expect(retry).toBeEnabled()
  await expect(taskId(page)).toHaveText(first.id)
  await expect(button(page, '重新申请')).toHaveCount(0)
  const next = await successor(request, first)
  expect(next).toMatchObject({ generation: 2, sourceTaskId: original.id, status: 'PENDING' })
  await retry.click()
  await inspectAttempt(page, '下一次申请', next)
  await expect(page.locator('.detail-title')).toContainText('待初审')
  expect(writes).toBe(1)
  const replay = await post(request, first, 'reapply', intent(first))
  expect(replay.status()).toBe(200)
  expect(await replay.json()).toEqual(next)
  expect(await successor(request, first)).toEqual(next)
})

async function successor(request: APIRequestContext, previous: Task) {
  const tasks: Task[] = await (await request.get('/api/tasks')).json()
  const successors = tasks.filter(task => task.previousAttemptId === previous.id)
  expect(successors).toHaveLength(1)
  return successors[0]
}

test('an open reapplication confirmation expires at the UTC day boundary without a write', async ({ page, request }) => {
  const original = await failedDelivery(request, '跨日失效的确认')
  const previous = await cancel(request, await derive(request, original, 'retry-draft'))
  await page.clock.install({ time: new Date('2099-12-31T23:59:00Z') })
  await open(page, previous)
  await button(page, '重新申请').click()
  await expect(button(page, '确认重新申请')).toBeEnabled()
  await page.clock.fastForward(65_000)
  await expect(button(page, '确认重新申请')).toBeDisabled()
  await button(page, '返回').click()
  await expect(button(page, '重新申请')).toHaveCount(0)
  const all: Task[] = await (await request.get('/api/tasks')).json()
  expect(all.filter(t => t.sourceTaskId === original.id)).toEqual([previous])
})

test('ordinary cancellations and expired retry snapshots do not offer reapplication', async ({ page, request }) => {
  const draft = await createDraft(request, randomUUID(), {
    title: '普通取消任务', templateId: 'arrival', recipients: ['demo-050'],
  })
  const cancelled = await cancel(request, draft)
  await open(page, cancelled)
  await expect(page.locator('.detail-title')).toContainText('已取消')
  await expect(button(page, '重新申请')).toHaveCount(0)
  expect((await post(request, cancelled, 'reapply', { version: cancelled.version, generation: 1 })).status()).toBe(409)

  const original = await failedDelivery(request, '过期重试申请')
  const retry = await cancel(request, await derive(request, original, 'retry-draft'))
  expect(retry.variables).toEqual({ eventDate: '2099-12-31' })
  await page.clock.setFixedTime(new Date('2100-01-01T00:00:01Z'))
  await open(page, retry)
  await expect(page.locator('dialog .actor-hint')).toContainText('模板日期已过，无法重新申请重试')
  await expect(button(page, '重新申请')).toHaveCount(0)
})
