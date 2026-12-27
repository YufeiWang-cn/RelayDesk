import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'

test.use({ timezoneId: 'America/New_York', viewport: { width: 390, height: 844 } })

// Keep both the clock and the approved task independent of the server's real calendar.
async function openSchedule(page: Page, now: string) {
  const task: Task = {
    id: 'RD-9502', title: '跨时区排期演练', templateId: 'arrival', templateVersion: 1,
    channel: 'SMS', content: '模拟包裹到站提醒。', status: 'APPROVED', version: 4, variables: {},
    deliveryPolicy: { maxDelayMinutes: 5, onLate: 'EXPIRE' }, createdAt: now, updatedAt: now,
    receipts: [{ recipient: 'demo-001', status: 'WAITING' }],
    events: [
      { action: 'CREATE', actor: 'AUTHOR', at: now, note: '' },
      { action: 'SUBMIT', actor: 'AUTHOR', at: now, note: '' },
      { action: 'APPROVE', actor: 'REVIEWER', at: now, note: '' },
      { action: 'CONFIRM', actor: 'VERIFIER', at: now, note: '' },
    ],
  }
  const writes: unknown[] = []
  await page.clock.setFixedTime(new Date(now))
  await page.route('**/api/tasks', route => route.fulfill({ json: [task] }))
  await page.route('**/api/tasks/' + task.id + '/schedule', route => {
    const body = route.request().postDataJSON()
    writes.push(body)
    return route.fulfill({ json: {
      ...task, status: 'SCHEDULED', version: 5, scheduledAt: body.scheduledAt,
      events: [...task.events, { action: 'SCHEDULE', actor: 'AUTHOR', at: now, note: body.scheduledAt }],
    } })
  })
  await page.goto('/')
  await page.getByRole('button', { name: '查看 ' + task.title, exact: true }).click()
  await page.getByRole('button', { name: '定时发送', exact: true }).click()
  const input = page.locator('#schedule-at')
  const offset = page.locator('#schedule-offset')
  const submit = page.getByRole('button', { name: '确认定时发送', exact: true })
  return { input, offset, submit, writes }
}

test('the five-minute suggestion keeps its actual instant across the fall-back transition', async ({ page }) => {
  const { input, offset, submit, writes } = await openSchedule(page, '2026-11-01T05:57:07Z')
  await expect(input).toHaveValue('2026-11-01T01:02:07')
  await expect(offset).toHaveValue('UTC-05:00')
  await expect(offset.locator('option').first()).toBeDisabled()
  await submit.click()
  await expect(page.locator('.schedule-info')).toContainText('UTC-05:00')
  expect(writes).toEqual([{ version: 4, scheduledAt: '2026-11-01T06:02:07.000Z' }])
})

for (const [choice, scheduledAt] of [
  ['UTC-04:00', '2026-11-01T05:30:45.000Z'],
  ['UTC-05:00', '2026-11-01T06:30:45.000Z'],
] as const) {
  test('the repeated hour can be scheduled explicitly at ' + choice, async ({ page }) => {
    const { input, offset, submit, writes } = await openSchedule(page, '2026-11-01T04:30:00Z')
    await input.fill('2026-11-01T01:30:45')
    await expect(offset.locator('option')).toHaveText(['第一次 · UTC-04:00', '第二次 · UTC-05:00'])
    await offset.selectOption(choice)
    await expect(page.locator('.schedule-window')).toContainText(choice)
    await submit.click()
    await expect(page.locator('.schedule-info time')).toHaveAttribute('datetime', scheduledAt)
    await expect(page.locator('.timeline li').last()).toContainText(choice)
    expect(writes).toEqual([{ version: 4, scheduledAt }])
  })
}

test('a missing spring hour cannot be submitted, and the next valid hour works', async ({ page }) => {
  const { input, offset, submit, writes } = await openSchedule(page, '2026-03-08T06:00:00Z')
  await input.fill('2026-03-08T02:30:00')
  await expect(page.locator('.schedule-error')).toContainText('本机时间不存在')
  await expect(submit).toBeDisabled()
  expect(writes).toEqual([])
  await input.fill('2026-03-08T03:30:00')
  await expect(offset).toHaveCount(0)
  await submit.click()
  await expect(page.locator('.detail-title')).toContainText('已排期')
  expect(writes).toEqual([{ version: 4, scheduledAt: '2026-03-08T07:30:00.000Z' }])
})
