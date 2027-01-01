import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { actorHeaders, advanceTask, createDraft, detailActor } from './actors'

test.use({ timezoneId: 'Asia/Shanghai' })

const date = '2099-12-30'
const midnight = '2099-12-31T00:00:00Z'
const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const stage = (page: Page) => page.locator('.detail-title')
const policies = {
  arrival: [5, 'EXPIRE'], event: [15, 'EXPIRE'], survey: [30, 'HOLD'],
  exhibition: [30, 'HOLD'], weekly: [120, 'HOLD'], welcome: [60, 'HOLD'],
} as const

async function draft(request: APIRequestContext, templateId: keyof typeof policies) {
  return createDraft(request, randomUUID(), {
    title: '投递策略 ' + templateId, templateId, recipients: ['demo-001', 'demo-013'],
    ...(templateId === 'survey' ? { variables: { deadline: date } } : {}),
    ...(templateId === 'event' ? { variables: { eventDate: date } } : {}),
  })
}

async function open(page: Page, task: Task, paused = false) {
  await page.goto('/')
  await page.getByRole('searchbox').fill(task.id)
  if (paused) await page.clock.runFor(200)
  await button(page, '查看 ' + task.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(task.id)
}

async function schedule(request: APIRequestContext, approved: Task, scheduledAt: string): Promise<Task> {
  const response = await request.post('/api/tasks/' + approved.id + '/schedule', {
    headers: actorHeaders('AUTHOR'), data: { version: approved.version, scheduledAt },
  })
  expect(response.status()).toBe(200)
  return response.json()
}

test('all six template policies are saved in the task snapshot', async ({ request }) => {
  for (const id of Object.keys(policies) as (keyof typeof policies)[]) {
    const task = await draft(request, id)
    const [maxDelayMinutes, onLate] = policies[id]
    expect(task.deliveryPolicy, id).toEqual({ maxDelayMinutes, onLate })
    const saved: Task = await (await request.get('/api/tasks/' + task.id)).json()
    expect(saved.deliveryPolicy, id).toEqual(task.deliveryPolicy)
  }
})

test('Shanghai scheduling accepts the last UTC second but rejects the next midnight', async ({ page, request }) => {
  const task = await advanceTask(request, await draft(request, 'event'), 'SUBMIT', 'APPROVE', 'CONFIRM')
  const path = '/api/tasks/' + task.id
  const invalid = await request.post(path + '/schedule', {
    headers: actorHeaders('AUTHOR'),
    data: { version: task.version, scheduledAt: '2099-12-31T08:00:00+08:00' },
  })
  expect(invalid.status()).toBe(400)
  expect(await (await request.get(path)).json()).toEqual(task)

  await open(page, task)
  await expect(page.locator('.delivery-policy')).toContainText('最多延迟 15 分钟，超时自动过期')
  await expect(page.locator('.valid-until')).toContainText('2099-12-30 23:59:59 UTC')
  await button(page, '定时发送').click()
  const input = page.locator('#schedule-at')
  const confirm = button(page, '确认定时发送')
  await input.fill('2099-12-31T08:00:00')
  await expect(page.locator('.schedule-error[role=alert]')).toContainText('超出正文有效期')
  await expect(confirm).toBeDisabled()
  await input.fill('2099-12-31T07:59:59')
  await expect(page.locator('.schedule-policy')).toBeVisible()
  await expect(confirm).toBeEnabled()
  await confirm.click()
  await expect(stage(page)).toContainText('已排期')
  await expect(page.locator('.schedule-info time')).toHaveText('2099-12-31 07:59:59')
  await expect(page.locator('.schedule-window')).toContainText('2099-12-31 07:59:59')
  const scheduled: Task = await (await request.get(path)).json()
  expect(scheduled.status).toBe('SCHEDULED')
  expect(Date.parse(scheduled.scheduledAt!)).toBe(Date.parse(midnight) - 1000)
  expect(scheduled.deliveryPolicy).toEqual(task.deliveryPolicy)
})

test('a late scheduling suggestion leaves time to scan and offers a separate manual confirmation', async ({ page, request }) => {
  const task = await advanceTask(request, await draft(request, 'event'), 'SUBMIT', 'APPROVE', 'CONFIRM')
  await page.clock.install({ time: new Date('2099-12-30T23:55:00Z') })
  await page.clock.pauseAt(new Date('2099-12-30T23:56:00Z'))
  await open(page, task, true)
  await button(page, '定时发送').click()
  const input = page.locator('#schedule-at')
  const confirm = button(page, '确认定时发送')
  await expect(input).toHaveValue('2099-12-31T07:59:30')
  await expect(confirm).toBeEnabled()
  await expect(page.locator('.schedule-warning')).toHaveCount(0)
  await input.fill('2099-12-31T07:59:59')
  await expect(page.locator('.schedule-warning')).toContainText('调度可能来不及执行')
  await expect(confirm).toBeEnabled()

  await button(page, '返回').click()
  await page.clock.fastForward(234_800)
  await button(page, '定时发送').click()
  await expect(input).toHaveValue('')
  await expect(confirm).toBeDisabled()
  await expect(page.locator('.schedule-warning')).toBeVisible()
  await input.fill('2099-12-31T07:59:59')
  await expect(confirm).toBeEnabled()
  await button(page, '改为立即模拟发送').click()
  await expect(button(page, '确认模拟发送')).toBeEnabled()
  await expect(stage(page)).toContainText('待发送')
  await page.clock.runFor(5000)
  await expect(button(page, '确认模拟发送')).toBeDisabled()
  await expect(page.locator('.policy-notice')).toContainText('正文有效期已过')
  expect(await (await request.get('/api/tasks/' + task.id)).json()).toEqual(task)
})

// The scheduler runs on the server clock. Feed the browser its results without waiting for real deadlines.
function transition(task: Task, status: Task['status'], action: string, at: string): Task {
  const system = action === 'EXPIRE' || action === 'HOLD'
  return {
    ...task, status, version: task.version + 1, updatedAt: at, scheduledAt: null,
    events: [...task.events, { action, at, actor: system ? 'SYSTEM' : 'AUTHOR', note: '' }],
    receipts: task.receipts.map<Task['receipts'][number]>(receipt => {
      if (receipt.status !== 'WAITING') return receipt
      if (status === 'EXPIRED' || status === 'CANCELLED') return { ...receipt, status: 'NOT_SENT' }
      if (status === 'COMPLETED') return { ...receipt, status: 'DELIVERED' }
      return receipt
    }),
  }
}

async function serveTask(page: Page, initial: Task) {
  const state = { task: initial }
  await page.route('**/api/tasks', route => route.fulfill({ json: [state.task] }))
  await page.route('**/api/tasks/' + initial.id, route => route.fulfill({ json: state.task }))
  return state
}

test('withdrawal closes one millisecond after the inclusive delay limit and expired receipts remain unsent', async ({ page, request }) => {
  const task = await advanceTask(request, await draft(request, 'arrival'), 'SUBMIT', 'APPROVE', 'CONFIRM')
  const scheduled = await schedule(request, task, '2099-12-30T12:00:00Z')
  const server = await serveTask(page, scheduled)
  await page.clock.install({ time: new Date('2099-12-30T11:59:00Z') })
  await open(page, scheduled)
  await expect(page.locator('.delivery-policy')).toContainText('最多延迟 5 分钟，超时自动过期')
  await button(page, '撤销定时').click()
  const confirm = button(page, '确认撤销定时')
  await expect(confirm).toBeEnabled()
  await page.clock.pauseAt(new Date('2099-12-30T12:05:00Z'))
  await expect(confirm).toBeEnabled()
  await page.clock.runFor(1)
  await expect(confirm).toBeDisabled()
  await button(page, '返回').click()
  await expect(page.locator('.policy-notice')).toContainText('已超过最大延迟')
  await expect(button(page, '撤销定时')).toHaveCount(0)
  await expect(button(page, '取消任务')).toHaveCount(0)

  server.task = transition(scheduled, 'EXPIRED', 'EXPIRE', '2099-12-30T12:05:00.001Z')
  await page.clock.runFor(3000)
  await expect(stage(page)).toContainText('已过期')
  await expect(page.locator('.policy-notice')).toContainText('未投递')
  await expect(page.locator('.schedule-info')).toHaveCount(0)
  await expect(page.locator('.timeline li strong').last()).toHaveText('已过期')
  await expect(page.locator('.timeline .event-actor').last()).toHaveText('系统调度')
  await expect(button(page, '取消任务')).toHaveCount(0)
  await button(page, '收件人与回执（2）').click()
  await expect(page.locator('.receipt .badge')).toHaveText(['未投递', '已拦截'])
})

test('only the creator can release a held task and delivery still needs a separate confirmation', async ({ page, request }) => {
  const task = await advanceTask(request, await draft(request, 'exhibition'), 'SUBMIT', 'APPROVE', 'CONFIRM')
  const scheduled = await schedule(request, task, '2099-12-30T12:00:00Z')
  const held = transition(scheduled, 'ON_HOLD', 'HOLD', '2099-12-30T12:30:01Z')
  const server = await serveTask(page, held)
  const writes: string[] = []
  await page.route('**/api/tasks/' + task.id + '/actions', async route => {
    const { action } = route.request().postDataJSON()
    expect(route.request().headers()['x-relay-actor']).toBe('AUTHOR')
    expect(route.request().postDataJSON()).toEqual({ action, version: server.task.version })
    expect(action).toBe(writes.length ? 'DISPATCH' : 'RELEASE')
    writes.push(action)
    server.task = transition(server.task, action === 'RELEASE' ? 'APPROVED' : 'COMPLETED', action,
      '2099-12-30T12:31:00Z')
    await route.fulfill({ json: server.task })
  })
  await page.clock.setFixedTime(new Date('2099-12-30T12:31:00Z'))
  await open(page, held)
  await expect(stage(page)).toContainText('待人工确认')
  await expect(page.locator('.delivery-policy')).toContainText('最多延迟 30 分钟，超时转为待人工确认')
  await expect(page.locator('.policy-notice')).toContainText('不会自动投递')
  await expect(page.locator('.schedule-info')).toHaveCount(0)
  await expect(page.locator('.timeline li strong').last()).toHaveText('待人工确认')
  await expect(page.locator('.timeline .event-actor').last()).toHaveText('系统调度')
  await button(page, '收件人与回执（2）').click()
  await expect(page.locator('.receipt .badge')).toHaveText(['待发送', '已拦截'])
  await expect(button(page, '模拟发送')).toHaveCount(0)
  await expect(button(page, '定时发送')).toHaveCount(0)
  await detailActor(page).selectOption('ADMIN')
  await expect(button(page, '恢复待发送')).toHaveCount(0)
  await expect(button(page, '取消任务')).toBeEnabled()
  await detailActor(page).selectOption('REVIEWER')
  await expect(button(page, '恢复待发送')).toHaveCount(0)
  await expect(button(page, '取消任务')).toHaveCount(0)

  await detailActor(page).selectOption('AUTHOR')
  await button(page, '恢复待发送').click()
  await expect(detailActor(page)).toBeDisabled()
  await button(page, '返回').click()
  expect(writes).toEqual([])
  await button(page, '恢复待发送').click()
  await button(page, '确认恢复待发送').click()
  await expect(stage(page)).toContainText('待发送')
  await expect(page.locator('.timeline li strong').last()).toHaveText('恢复待发送')
  await expect(page.locator('.timeline .event-actor').last()).toHaveText('创建人')
  await expect(button(page, '定时发送')).toBeEnabled()
  await button(page, '模拟发送').click()
  await expect(button(page, '确认模拟发送')).toBeEnabled()
  expect(writes).toEqual(['RELEASE'])
  await button(page, '确认模拟发送').click()
  await expect(stage(page)).toContainText('已完成')
  expect(writes).toEqual(['RELEASE', 'DISPATCH'])
})

for (const [status, actor, action] of [
  ['PENDING', 'REVIEWER', '初审通过'],
  ['REVIEW', 'VERIFIER', '复核通过'],
  ['APPROVED', 'AUTHOR', '模拟发送'],
  ['SCHEDULED', 'AUTHOR', '撤销定时'],
  ['ON_HOLD', 'AUTHOR', '恢复待发送'],
] as const) {
  test('UTC midnight invalidates an open ' + status + ' confirmation before the scheduler refresh', async ({ page, request }) => {
    let current = await advanceTask(request, await draft(request, 'survey'), 'SUBMIT')
    if (status !== 'PENDING') current = await advanceTask(request, current, 'APPROVE')
    if (status !== 'PENDING' && status !== 'REVIEW') current = await advanceTask(request, current, 'CONFIRM')
    if (status === 'SCHEDULED') {
      // Only one second late at midnight, well inside the normal thirty-minute HOLD window.
      current = await schedule(request, current, '2099-12-30T23:59:59Z')
    }
    if (status === 'ON_HOLD') {
      const scheduled = await schedule(request, current, '2099-12-30T22:00:00Z')
      current = transition(scheduled, 'ON_HOLD', 'HOLD', '2099-12-30T22:30:01Z')
    }
    expect(current.status).toBe(status)
    const server = await serveTask(page, current)
    await page.clock.install({ time: new Date('2099-12-30T23:59:00Z') })
    await open(page, current)
    await detailActor(page).selectOption(actor)
    await button(page, action).click()
    const confirm = button(page, '确认' + action)
    await expect(confirm).toBeEnabled()
    await page.clock.pauseAt(new Date('2099-12-30T23:59:59.999Z'))
    await expect(confirm).toBeEnabled()
    await page.clock.runFor(1)
    await expect(confirm).toBeDisabled()
    await button(page, '返回').click()
    await expect(button(page, action)).toHaveCount(0)
    await expect(page.locator('.policy-notice')).toContainText('正文有效期已过')

    server.task = transition(current, 'EXPIRED', 'EXPIRE', midnight)
    await page.clock.runFor(5500)
    await expect(stage(page)).toContainText('已过期')
    await expect(page.locator('.timeline li strong').last()).toHaveText('已过期')
    await expect(page.locator('.timeline .event-actor').last()).toHaveText('系统调度')
  })
}
