import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { advanceTask, createDraft } from './actors'

test.use({ timezoneId: 'Asia/Shanghai' })

async function openApproved(page: Page, title: string, key: string) {
  const draft = await createDraft(page.request, key, {
    title, templateId: 'arrival', recipients: ['demo-001', 'demo-013', 'demo-010'],
  })
  const task = await advanceTask(page.request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM')
  await page.goto('/')
  await page.getByRole('searchbox').fill(title)
  await page.getByRole('button', { name: '查看 ' + title, exact: true }).click()
  await page.getByRole('button', { name: '定时发送', exact: true }).click()
  return task.id
}

async function schedule(page: Page, delay: number) {
  // Compute an explicit Shanghai wall time even when the CI runner uses UTC.
  const due = Math.floor((Date.now() + delay) / 1000) * 1000
  const local = new Date(due + 8 * 3600000).toISOString().slice(0, 19)
  await page.locator('#schedule-at').fill(local)
  await page.getByRole('button', { name: '确认定时发送' }).click()
  await expect(page.locator('.detail-title')).toContainText('已排期')
  await expect(page.locator('.schedule-info time')).toHaveText(local.replace('T', ' '))
  await expect(page.getByRole('button', { name: '模拟发送', exact: true })).toHaveCount(0)
  return due
}

test('withdrawal restores approval, while cancelling a new schedule ends the task', async ({ page }) => {
  const id = await openApproved(page, '可撤销的排期', 'browser-schedule-withdraw')
  await page.locator('#schedule-at').fill('2020-01-02T03:04')
  await page.getByRole('button', { name: '确认定时发送' }).click()
  await expect(page.getByRole('alert')).toContainText('未来时间')
  await schedule(page, 3600000)
  await page.getByRole('button', { name: '撤销定时', exact: true }).click()
  await page.getByRole('button', { name: '确认撤销定时' }).click()
  await expect(page.locator('.detail-title')).toContainText('待发送')
  await expect(page.getByRole('button', { name: '模拟发送', exact: true })).toBeVisible()
  await page.getByRole('button', { name: '定时发送', exact: true }).click()
  await schedule(page, 7200000)
  await page.getByRole('button', { name: '取消任务', exact: true }).click()
  await page.getByRole('button', { name: '确认取消任务' }).click()
  await expect(page.locator('.detail-title')).toContainText('已取消')
  const saved: Task = await (await page.request.get('/api/tasks/' + id)).json()
  expect(saved.events.slice(-4).map(e => e.action)).toEqual(['SCHEDULE', 'UNSCHEDULE', 'SCHEDULE', 'CANCEL'])
  expect(saved.receipts.map(r => r.status)).toEqual(['NOT_SENT', 'BLOCKED', 'NOT_SENT'])
  await page.getByRole('button', { name: '收件人与回执（3）' }).click()
  await expect(page.locator('.receipt .badge')).toHaveText(['未投递', '已拦截', '未投递'])
})

test('the running service dispatches once at the deadline and refreshes the open detail', async ({ page }) => {
  test.setTimeout(50000)
  const id = await openApproved(page, '自动模拟投递', 'browser-schedule-deliver')
  const due = await schedule(page, 8000)
  await page.getByRole('button', { name: '收件人与回执（3）' }).click()
  await page.getByRole('button', { name: '待发送 2', exact: true }).click()
  await expect(page.locator('.receipt .badge')).toHaveText(['待发送', '待发送'])
  await expect(page.locator('.detail-title')).toContainText('已完成', { timeout: 25000 })
  await expect(page.locator('.receipt .badge')).toHaveText(['已送达', '已拦截', '发送失败'])
  await expect(page.locator('.receipt-export')).toContainText('全部回执 · 3 行')
  await expect(page.getByRole('button', { name: '导出 CSV' })).toBeEnabled()
  const saved: Task = await (await page.request.get('/api/tasks/' + id)).json()
  const scheduled = saved.events.find(event => event.action === 'SCHEDULE')
  expect(scheduled).toMatchObject({ actor: 'AUTHOR' })
  expect(Date.parse(scheduled!.note)).toBe(due)
  const dispatched = saved.events.filter(event => event.action === 'DISPATCH')
  expect(dispatched).toHaveLength(1)
  expect(dispatched[0]).toMatchObject({ actor: 'SYSTEM' })
  expect(Date.parse(dispatched[0].at)).toBeGreaterThanOrEqual(due)
  await page.getByRole('button', { name: '操作记录', exact: true }).click()
  await expect(page.locator('.timeline .event-actor').last()).toHaveText('系统调度')
})

for (const change of ['withdraw', 'cancel', 'replace'] as const) {
  test('polling forgets the old schedule after another tab changes it · ' + change, async ({ page, context }) => {
    const title = '跨标签排期核对 ' + change
    await page.clock.install()
    const id = await openApproved(page, title, 'browser-cross-tab-' + change)
    const original = await schedule(page, 15 * 60_000)
    await expect(page.locator('.notice.success')).toContainText('已排期')

    const other = await context.newPage()
    await other.goto('/')
    await other.getByRole('searchbox').fill(id)
    await other.getByRole('button', { name: '查看 ' + title, exact: true }).click()
    const action = change === 'cancel' ? '取消任务' : '撤销定时'
    await other.getByRole('button', { name: action, exact: true }).click()
    await other.getByRole('button', { name: '确认' + action, exact: true }).click()
    await expect(other.locator('.notice.success')).toContainText(change === 'cancel' ? '已取消' : '待发送')
    if (change === 'replace') {
      await other.getByRole('button', { name: '定时发送', exact: true }).click()
      await schedule(other, 30 * 60_000)
    }
    const saved: Task = await (await other.request.get('/api/tasks/' + id)).json()
    await other.close()
    await page.bringToFront()

    // Advance only the browser to the original due time. The server still has the second tab's update.
    await page.clock.fastForward(original - Date.now() + 5_000)
    if (change === 'replace') {
      const expected = new Date(Date.parse(saved.scheduledAt!) + 8 * 3_600_000).toISOString().slice(0, 19)
      await expect(page.locator('.schedule-info time')).toHaveText(expected.replace('T', ' '))
    } else {
      await expect(page.locator('.detail-title')).toContainText(change === 'cancel' ? '已取消' : '待发送')
      await expect(page.locator('.schedule-info')).toHaveCount(0)
    }
    await expect(page.locator('.notice.success')).toHaveCount(0)
    await expect(page.getByRole('alert')).toHaveCount(0)
  })
}
