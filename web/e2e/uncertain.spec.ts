import { randomUUID } from 'node:crypto'
import { expect, test, type Locator, type Page } from '@playwright/test'
import type { Task } from '../src/relay'

test.use({ timezoneId: 'UTC' })

async function prepareSchedule(page: Page, title: string) {
  const created = await page.request.post('/api/tasks', {
    headers: { 'Idempotency-Key': randomUUID() },
    data: { title, templateId: 'arrival', recipients: ['demo-001'] },
  })
  expect(created.status()).toBe(201)
  let task: Task = await created.json()
  const path = '/api/tasks/' + task.id
  for (const action of ['SUBMIT', 'APPROVE', 'CONFIRM']) {
    const response = await page.request.post(path + '/actions', {
      data: { action, version: task.version },
    })
    expect(response.status()).toBe(200)
    task = await response.json()
  }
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
