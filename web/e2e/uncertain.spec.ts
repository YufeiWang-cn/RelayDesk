import { randomUUID } from 'node:crypto'
import { expect, test, type Locator, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { actorHeaders, advanceTask, createDraft } from './actors'

test.use({ timezoneId: 'UTC' })

async function prepareSchedule(page: Page, title: string) {
  const draft = await createDraft(page.request, randomUUID(), {
    title, templateId: 'arrival', recipients: ['demo-001'],
  })
  const task = await advanceTask(page.request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM')
  const path = '/api/tasks/' + task.id
  expect(task.status).toBe('APPROVED')

  await page.goto('/')
  await page.getByRole('searchbox').fill(task.id)
  const open = page.getByRole('button', { name: '查看 ' + title, exact: true })
  await open.click()
  const dialog = page.getByRole('dialog', { name: '任务详情' })
  await dialog.getByRole('button', { name: '定时发送', exact: true }).click()
  const due = new Date(Date.now() + 15 * 60_000).toISOString().slice(0, 19)
  await dialog.locator('#schedule-at').fill(due)
  const submit = dialog.getByRole('button', { name: '确认定时发送', exact: true })
  const refresh = dialog.getByRole('button', { name: '重试刷新', exact: true })

  let scheduleRequests = 0
  await page.route('**' + path + '/schedule', async route => {
    expect(route.request().headers()['x-relay-actor']).toBe('AUTHOR')
    scheduleRequests++
    // Let the real service commit before dropping only the response to the browser.
    const response = await route.fetch()
    expect(response.status()).toBe(200)
    await route.abort('failed')
  })

  async function verifyAfterClick(button: Locator) {
    const [read] = await Promise.all([
      page.waitForResponse(r => r.request().method() === 'GET' && new URL(r.url()).pathname === path),
      button.click(),
    ])
    expect(read.status()).toBe(200)
    const saved: Task = await read.json()
    expect(saved.status).toBe('SCHEDULED')
    expect(saved.events.filter(event => event.action === 'SCHEDULE')).toHaveLength(1)
    await expect(dialog.locator('.detail-title')).toContainText('已排期')
    await expect(dialog.locator('.schedule-info time')).toHaveText(due.replace('T', ' '))
    await expect(dialog.getByRole('button', { name: '模拟发送', exact: true })).toHaveCount(0)
    await expect(refresh).toHaveCount(0)
    expect(scheduleRequests).toBe(1)
  }

  return { path, open, dialog, submit, refresh, verifyAfterClick }
}

test('a startup refusal leaves the input ready for an explicit retry', async ({ page }) => {
  const { path, dialog, submit, refresh, verifyAfterClick } = await prepareSchedule(page, '恢复期间明确拒绝排期')
  const input = dialog.locator('#schedule-at')
  const planned = await input.inputValue()
  await page.route('**' + path + '/schedule', route => route.fulfill({
    status: 503, json: { code: 'SERVICE_STARTING', message: '正在核对启动数据' },
  }), { times: 1 })
  await submit.click()
  await expect(dialog.getByRole('alert')).toContainText('正在核对启动数据')
  await expect(input).toHaveValue(planned)
  await expect(submit).toBeEnabled()
  await expect(refresh).toHaveCount(0)
  expect((await (await page.request.get(path)).json()).status).toBe('APPROVED')
  await verifyAfterClick(submit)
})

test('a lost scheduling response triggers a read without repeating the write', async ({ page }) => {
  const { submit, verifyAfterClick } = await prepareSchedule(page, '排期响应丢失自动核对')
  await verifyAfterClick(submit)
})

test('failed verification blocks changes across reopening until a fresh read succeeds', async ({ page }) => {
  const { path, open, dialog, submit, refresh, verifyAfterClick } = await prepareSchedule(page, '排期核对中断')
  let failedReads = 0
  await page.route('**' + path, async route => {
    if (route.request().method() !== 'GET') return route.continue()
    failedReads++
    await route.abort('failed')
  })

  async function expectLocked() {
    await expect(dialog.locator('.detail-title')).toContainText('待核对')
    await expect(dialog.getByRole('alert')).toContainText('核对')
    await expect(refresh).toBeVisible()
    await expect(refresh).toBeEnabled()
    const changes = dialog.getByRole('button', { name: /^(模拟发送|定时发送|确认定时发送|取消任务)$/ })
    await expect(changes.and(dialog.locator('button:enabled'))).toHaveCount(0)
  }

  await submit.click()
  await expectLocked()
  expect(failedReads).toBeGreaterThan(0)
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await expect(page.locator('tbody .task-stage')).toHaveText('待核对')
  await open.click()
  await expectLocked()

  await page.unroute('**' + path)
  await verifyAfterClick(refresh)
})

for (const outcome of ['delayed', 'competing', 'never sent'] as const) {
  test('an unchanged read keeps a lost schedule locked until a decision · ' + outcome, async ({ page, request }) => {
    const draft = await createDraft(request, randomUUID(), {
      title: '排期中断 ' + outcome, templateId: 'arrival', recipients: ['demo-001'],
    })
    const task = await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM')
    const path = '/api/tasks/' + task.id
    const button = (name: string) => page.getByRole('button', { name, exact: true })
    const badge = page.locator('.detail-title .badge')
    const resume = button('接受当前版本并恢复操作')
    const refresh = button('重试刷新')
    const open = button('查看 ' + task.title)
    const writes: { version: number, scheduledAt: string }[] = []
    await page.route('**' + path + '/schedule', route => {
      writes.push(route.request().postDataJSON())
      return route.abort('failed')
    })
    await page.clock.install({ time: new Date('2099-01-01T10:00:00Z') })
    await page.clock.pauseAt(new Date('2099-01-01T10:01:00Z'))
    await page.goto('/')
    await page.getByRole('searchbox').fill(task.id)
    await page.clock.runFor(200)
    await open.click()
    await button('定时发送').click()
    await button('确认定时发送').click()
    await expect(page.getByRole('alert')).toContainText('尚未观察到变更')
    await refresh.click()
    await expect(refresh).toBeEnabled()
    await expect(badge).toHaveText('待核对')
    await expect(button('模拟发送')).toBeDisabled()
    await expect(resume).toHaveCount(0)
    await page.keyboard.press('Escape')
    await button('刷新数据').click()
    await expect(button('刷新数据')).toBeEnabled()
    await expect(page.locator('tbody .task-stage')).toHaveText('待核对')
    await open.click()
    await expect(badge).toHaveText('待核对')
    await refresh.click()
    await expect(page.getByRole('alert')).toContainText('尚未观察到变更')
    await page.clock.runFor(5000)
    await expect(resume).toBeEnabled()
    expect(writes).toHaveLength(1)
    if (outcome === 'delayed') {
      const late = await request.post(path + '/schedule', { headers: actorHeaders('AUTHOR'), data: writes[0] })
      expect(late.status()).toBe(200)
      await refresh.click()
      await expect(badge).toHaveText('已排期')
    } else if (outcome === 'competing') {
      const other = await request.post(path + '/actions', {
        headers: actorHeaders('ADMIN'), data: { action: 'CANCEL', version: task.version },
      })
      expect(other.status()).toBe(200)
      await resume.click()
      await expect(badge).toHaveText('已取消')
      await expect(button('模拟发送')).toHaveCount(0)
    } else {
      await resume.click()
      await expect(badge).toHaveText('待发送')
      await expect(page.locator('.notice.success')).toContainText('之前的请求仍可能生效')
      await expect(button('模拟发送')).toBeEnabled()
      expect(await (await request.get(path)).json()).toEqual(task)
    }
    await expect(refresh).toHaveCount(0)
    expect(writes).toHaveLength(1)
  })
}

test('a reload preserves a pending action and its original verification interval', async ({ page, request }) => {
  const task = await advanceTask(request, await createDraft(request, randomUUID(), {
    title: '重载后核对排期', templateId: 'arrival', recipients: ['demo-001'],
  }), 'SUBMIT', 'APPROVE', 'CONFIRM')
  const button = (name: string) => page.getByRole('button', { name, exact: true })
  const storage = () => page.evaluate(() => sessionStorage.getItem('relaydesk.pending-actions.v1'))
  await page.clock.install({ time: new Date('2099-01-01T10:00:00Z') })
  await page.clock.pauseAt(new Date('2099-01-01T10:01:00Z'))
  await page.goto('/')
  await page.route('**/api/tasks/' + task.id + '/schedule', route => route.abort('failed'))
  await button('查看 ' + task.title).click()
  await button('定时发送').click()
  await button('确认定时发送').click()
  await expect(page.getByRole('alert')).toContainText('尚未观察到变更')
  expect(JSON.parse((await storage())!)).toEqual([[task.id, task.version, Date.parse('2099-01-01T10:01:00Z')]])
  await page.clock.runFor(3000)
  await page.reload()
  await button('查看 ' + task.title).click()
  await expect(page.locator('.detail-title')).toContainText('待核对')
  await expect(button('模拟发送')).toBeDisabled()
  await button('重试刷新').click()
  await expect(page.getByRole('alert')).toContainText('尚未观察到变更')
  const resume = button('接受当前版本并恢复操作')
  await page.clock.runFor(1999)
  await expect(resume).toHaveCount(0)
  await page.clock.runFor(1)
  await resume.click()
  await expect(button('模拟发送')).toBeEnabled()
  expect(await storage()).toBeNull()
})

test('blocked storage keeps the in-memory lock and warns before leaving', async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(window, 'sessionStorage', { get() { throw new Error('disabled') } })
  })
  const { path, submit, dialog } = await prepareSchedule(page, '会话存储不可用')
  await page.route('**' + path + '/schedule', route => route.abort('failed'))
  await submit.click()
  await expect(dialog.locator('.detail-title')).toContainText('待核对')
  await expect(dialog).toContainText('浏览器无法暂存待核对状态，请勿刷新页面')
  await expect(dialog.getByRole('button', { name: '模拟发送', exact: true })).toBeDisabled()
})

test('only a valid newer poll clears an uncertain unschedule and shows the delivered receipt', async ({ page }) => {
  const createdAt = '2099-12-30T09:00:00Z'
  const scheduledAt = '2099-12-30T09:02:00Z'
  const scheduled: Task = {
    id: 'RD-9501', title: '撤销中断后核对定时投递', channel: 'SMS', templateId: 'arrival',
    templateVersion: 1, variables: {}, content: '模拟包裹到站提醒。', status: 'SCHEDULED',
    sourceTaskId: null, revisionOf: null, generation: 0, previousAttemptId: null,
    createdAt, updatedAt: createdAt, scheduledAt, version: 5,
    deliveryPolicy: { maxDelayMinutes: 5, onLate: 'EXPIRE' },
    receipts: [{ recipient: 'demo-001', status: 'WAITING' }],
    events: [
      { action: 'CREATE', actor: 'AUTHOR', at: createdAt, note: '' },
      { action: 'SUBMIT', actor: 'AUTHOR', at: createdAt, note: '' },
      { action: 'APPROVE', actor: 'REVIEWER', at: createdAt, note: '' },
      { action: 'CONFIRM', actor: 'VERIFIER', at: createdAt, note: '' },
      { action: 'SCHEDULE', actor: 'AUTHOR', at: createdAt, note: scheduledAt },
    ],
  }
  const completed: Task = {
    ...scheduled, status: 'COMPLETED', version: scheduled.version + 1, scheduledAt: null, updatedAt: scheduledAt,
    receipts: [{ recipient: 'demo-001', status: 'DELIVERED' }],
    events: [...scheduled.events, { action: 'DISPATCH', actor: 'SYSTEM', at: scheduledAt, note: '' }],
  }
  const path = '/api/tasks/' + scheduled.id
  let writes = 0
  let reads = 0
  const pageErrors: string[] = []
  page.on('pageerror', err => pageErrors.push(err.message))
  await page.clock.install({ time: new Date(createdAt) })
  await page.clock.pauseAt(new Date('2099-12-30T09:01:00Z'))
  await page.route('**/api/templates', route => route.fulfill({ json: [
    { id: 'arrival', name: '包裹到站提醒', channel: 'SMS', version: 1, dateVariable: null, content: scheduled.content },
  ] }))
  await page.route('**/api/tasks', route => route.fulfill({ json: [scheduled] }))
  await page.route('**' + path + '/actions', async route => {
    writes++
    expect(route.request().postDataJSON()).toEqual({ version: scheduled.version, action: 'UNSCHEDULE' })
    await route.abort('failed')
  })
  await page.route('**' + path, async route => {
    expect(route.request().method()).toBe('GET')
    reads++
    const snapshot = [
      scheduled,
      { ...completed, receipts: undefined },
      { ...completed, receipts: scheduled.receipts },
    ][reads - 1] ?? completed
    await route.fulfill({ json: snapshot })
  })

  await page.goto('/')
  await page.getByRole('button', { name: '查看 ' + scheduled.title, exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '任务详情' })
  const badge = dialog.locator('.detail-title .badge')
  const refresh = dialog.getByRole('button', { name: '重试刷新' })
  await dialog.getByRole('button', { name: '撤销定时', exact: true }).click()
  await dialog.getByRole('button', { name: '确认撤销定时' }).click()
  await expect(refresh).toBeEnabled()
  await expect(badge).toHaveText('待核对')
  expect(reads).toBe(1)

  // The first due poll has a higher version but no receipts. It must not replace the scheduled task.
  const damaged = page.waitForResponse(r => new URL(r.url()).pathname === path)
  await page.clock.runFor(60_000)
  await (await damaged).finished()
  await expect(badge).toHaveText('待核对')
  await expect(refresh).toBeEnabled()
  await expect(dialog.locator('.notice.success')).toHaveCount(0)
  expect(reads).toBe(2)

  // A COMPLETED task with the old WAITING receipt is not a confirmed outcome either.
  const inconsistent = page.waitForResponse(r => new URL(r.url()).pathname === path)
  await page.clock.fastForward(20_000)
  await (await inconsistent).finished()
  await expect(badge).toHaveText('待核对')
  await expect(refresh).toBeEnabled()
  expect(reads).toBe(3)

  // Pass the polling backoff without clicking refresh or retrying the write.
  await page.clock.fastForward(20_000)
  await expect(badge).toHaveText('已完成')
  await expect(dialog.getByRole('alert')).toHaveCount(0)
  await expect(refresh).toHaveCount(0)
  await expect(dialog.locator('.receipt code')).toHaveText('demo-001')
  await expect(dialog.locator('.receipt .badge')).toHaveText('已送达')
  await page.keyboard.press('Escape')
  await expect(page.locator('tbody .task-stage')).toHaveText('已完成')
  expect(writes).toBe(1)
  expect(pageErrors).toEqual([])
})
