import { readFile } from 'node:fs/promises'
import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const recorded = '2025-03-02T00:00:02Z'
const header = '\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,过期记录时间(UTC),任务类型,重试来源编号'
type Receipt = Task['receipts'][number]

function receipt(id: string, status: Receipt['status']): Receipt {
  return { recipient: 'demo-' + id, status }
}

function snapshot(
  id: string, status: 'COMPLETED' | 'EXPIRED' | 'REJECTED' | 'CANCELLED' | 'ON_HOLD',
  receipts: Receipt[], links: Partial<Pick<Task, 'revisionOf' | 'sourceTaskId'>> = {},
  channel: Task['channel'] = 'SMS',
): Task {
  const createdAt = '2025-03-01T10:00:00Z'
  const events: Task['events'] = [
    { action: 'CREATE', actor: 'AUTHOR', at: createdAt, note: '' },
    { action: 'SUBMIT', actor: 'AUTHOR', at: createdAt, note: '' },
  ]
  if (status === 'REJECTED') {
    events.push({ action: 'REJECT', actor: 'REVIEWER', at: recorded, note: '请核对名单' })
  } else if (status === 'CANCELLED') {
    events.push({ action: 'CANCEL', actor: 'AUTHOR', at: recorded, note: '' })
  } else {
    events.push({ action: 'APPROVE', actor: 'REVIEWER', at: createdAt, note: '' },
      { action: 'CONFIRM', actor: 'VERIFIER', at: createdAt, note: '' })
    if (status === 'COMPLETED') {
      events.push({ action: 'DISPATCH', actor: 'AUTHOR', at: recorded, note: '' })
    } else {
      events.push({ action: 'SCHEDULE', actor: 'AUTHOR', at: createdAt, note: '2025-03-01T20:00:00Z' },
        { action: status === 'ON_HOLD' ? 'HOLD' : 'EXPIRE', actor: 'SYSTEM', at: recorded, note: '' })
    }
  }
  return {
    id, title: '模拟投递 ' + id, status, receipts, version: events.length, events, channel, createdAt, updatedAt: recorded,
    generation: links.revisionOf || links.sourceTaskId ? 1 : 0, ...links, scheduledAt: null,
    templateId: channel === 'SMS' ? 'arrival' : channel === 'EMAIL' ? 'weekly' : 'survey',
    templateVersion: channel === 'RCS' ? 2 : 1, variables: channel === 'RCS' ? { deadline: '2025-03-01' } : {},
    content: channel === 'RCS' ? '模拟调研。调研截止日期：2025-03-01。' : '模拟消息。',
    deliveryPolicy: channel === 'SMS' ? { maxDelayMinutes: 5, onLate: 'EXPIRE' }
      : { maxDelayMinutes: channel === 'EMAIL' ? 120 : 30, onLate: 'HOLD' },
  }
}

const rejected = snapshot('RD-8010', 'REJECTED', [receipt('001', 'NOT_SENT')])
const revision = snapshot('RD-8011', 'COMPLETED', [
  receipt('001', 'DELIVERED'), receipt('010', 'FAILED'), receipt('020', 'FAILED'), receipt('013', 'BLOCKED'),
], { revisionOf: rejected.id })
const second = snapshot('RD-8012', 'COMPLETED', [
  receipt('002', 'DELIVERED'), receipt('010', 'FAILED'), receipt('110', 'FAILED'), receipt('099', 'BLOCKED'),
])
const third = snapshot('RD-8013', 'COMPLETED', [receipt('010', 'FAILED')])
const firstRetry = snapshot('RD-8021', 'COMPLETED', [
  receipt('010', 'DELIVERED'), receipt('020', 'FAILED'),
], { sourceTaskId: revision.id })
const thirdRetry = snapshot('RD-8023', 'COMPLETED', [receipt('010', 'DELIVERED')], { sourceTaskId: third.id })
const expiredRetry = snapshot('RD-8022', 'EXPIRED', [
  receipt('010', 'NOT_SENT'), receipt('110', 'NOT_SENT'),
], { sourceTaskId: second.id })
const expiredInitial = snapshot('RD-8030', 'EXPIRED', [
  receipt('045', 'NOT_SENT'), receipt('013', 'BLOCKED'), receipt('014', 'NOT_SENT'), receipt('099', 'BLOCKED'),
])
const expiredSurvey = snapshot('RD-8031', 'EXPIRED', [
  receipt('003', 'NOT_SENT'), receipt('013', 'BLOCKED'),
], {}, 'RCS')
const held = snapshot('RD-8040', 'ON_HOLD', [receipt('004', 'WAITING'), receipt('099', 'BLOCKED')], {}, 'EMAIL')
const cancelled = snapshot('RD-8041', 'CANCELLED', [receipt('005', 'NOT_SENT'), receipt('013', 'BLOCKED')])

async function load(page: Page, tasks: Task[]) {
  await page.route('**/api/tasks', route => route.fulfill({ json: tasks }))
  await page.goto('/')
  await expect(page.getByRole('button', { name: '新建任务', exact: true })).toBeEnabled()
}

async function metrics(page: Page, values: Record<string, number | string>) {
  for (const [name, value] of Object.entries(values)) {
    await expect(page.locator('[data-metric="' + name + '"]'), name).toHaveText(String(value))
  }
}

test('delivery rates round a half tenth upward for 1997 deliveries out of 2000 attempts', async ({ page }) => {
  const tasks = Array.from({ length: 20 }, (_, i) => snapshot('RD-' + (9000 + i), 'COMPLETED',
    Array.from({ length: 100 }, (_, j) =>
      receipt(String(200 + j), i === 0 && j < 3 ? 'FAILED' : 'DELIVERED'))))
  await load(page, tasks)
  await button(page, '投递分析').click()
  await metrics(page, { attempted: 2000, delivered: 1997, firstRate: '99.9%', rate: '99.9%' })
})

test('revisions count as first sends and expired deliveries have their own channel totals and detail links', async ({ page }) => {
  await load(page, [expiredInitial, rejected, revision, second, third, firstRetry, expiredRetry, thirdRetry,
    expiredSurvey, held, cancelled])
  await button(page, '投递分析').click()
  // All three originals failed for demo-010. Two distinct originals recovered it.
  await metrics(page, {
    tasks: 3, attempted: 7, delivered: 2, failed: 5, blocked: 2, recovered: 2, remaining: 3,
    firstRate: '28.6%', rate: '57.1%', retryTasks: 2, retryAttempted: 3, retryDelivered: 2, retryFailed: 1,
    expiredInitialTasks: 2, expiredInitialNotSent: 3, expiredInitialBlocked: 3,
    expiredRetryTasks: 1, expiredRetryNotSent: 2, expiredRetryBlocked: 0,
  })
  const unresolved = page.locator('.unresolved-row')
  await expect(unresolved).toHaveCount(2)
  await expect(page.locator('.unresolved-row[data-task-id="' + revision.id + '"]')).toBeVisible()
  await expect(page.locator('.unresolved-row[data-task-id="' + second.id + '"]')).toBeVisible()
  const expired = page.getByRole('region', { name: '过期任务' })
  await expect(expired.locator('.expired-row')).toHaveCount(3)

  await button(page, '筛选短信').click()
  await metrics(page, {
    tasks: 3, recovered: 2, remaining: 3, retryTasks: 2, expiredInitialTasks: 1, expiredInitialNotSent: 2,
    expiredInitialBlocked: 2, expiredRetryTasks: 1, expiredRetryNotSent: 2,
  })
  await expect(expired.locator('.expired-row')).toHaveCount(2)
  await button(page, '查看过期任务 ' + expiredRetry.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(expiredRetry.id)
  await expect(page.locator('.detail-title')).toContainText('已过期')
  await button(page, '查看原任务').click()
  await expect(page.locator('dialog .task-id')).toHaveText(second.id)
  await page.keyboard.press('Escape')

  await button(page, '筛选富媒体消息').click()
  await metrics(page, {
    tasks: 0, attempted: 0, blocked: 0, rate: '—', expiredInitialTasks: 1, expiredInitialNotSent: 1,
    expiredInitialBlocked: 1, expiredRetryTasks: 0, expiredRetryNotSent: 0, expiredRetryBlocked: 0,
  })
  await expect(page.locator('.delivery-insights')).toContainText('暂无已完成的首发任务')
  await expect(expired.locator('.expired-row')).toHaveCount(1)
  await expect(expired.locator('.expired-row')).toHaveAttribute('data-task-id', expiredSurvey.id)
  await button(page, '查看过期任务 ' + expiredSurvey.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(expiredSurvey.id)
  await page.keyboard.press('Escape')
  await button(page, '筛选邮件').click()
  await expect(expired).toContainText('暂无过期任务')
  await metrics(page, { tasks: 0, attempted: 0, blocked: 0, expiredInitialTasks: 0, expiredRetryTasks: 0 })
})

// Deliberately inconsistent historical rows: partial IDs, unrelated channels and duplicate deliveries
// must not inflate recovery even when the import reports them as delivered.
test('recovery requires the full recipient, matching channel and original, and counts each pair once', async ({ page }) => {
  const imports = [
    snapshot('RD-8051', 'COMPLETED', [receipt('110', 'DELIVERED')], { sourceTaskId: third.id }),
    snapshot('RD-8052', 'COMPLETED', [receipt('010', 'DELIVERED')], { sourceTaskId: third.id }, 'EMAIL'),
    snapshot('RD-8053', 'COMPLETED', [receipt('010', 'DELIVERED')], { sourceTaskId: revision.id }),
  ]
  await load(page, [rejected, revision, third, firstRetry, ...imports])
  await button(page, '投递分析').click()
  await metrics(page, {
    tasks: 2, attempted: 4, delivered: 1, failed: 3, recovered: 1, remaining: 2,
    firstRate: '25.0%', rate: '50.0%', retryTasks: 4, retryAttempted: 5, retryDelivered: 4, retryFailed: 1,
  })
  await button(page, '筛选短信').click()
  await metrics(page, { recovered: 1, remaining: 2, retryTasks: 3, retryAttempted: 4, retryDelivered: 3 })
})

test('mobile shows expiry counts even when the entire report has no completed sends', async ({ page }) => {
  const retry = { ...expiredRetry, receipts: [...expiredRetry.receipts, receipt('099', 'BLOCKED')] }
  await load(page, [expiredInitial, retry])
  await button(page, '投递分析').click()
  await page.setViewportSize({ width: 360, height: 800 })
  await metrics(page, {
    tasks: 0, attempted: 0, rate: '—', blocked: 0, expiredInitialTasks: 1, expiredInitialNotSent: 2,
    expiredInitialBlocked: 2, expiredRetryTasks: 1, expiredRetryNotSent: 2, expiredRetryBlocked: 1,
  })
  await expect(page.locator('.expired-row')).toHaveCount(2)
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(360)
})

async function openReceipts(page: Page, task: Task) {
  await button(page, '查看 ' + task.title).click()
  await button(page, '收件人与回执（' + task.receipts.length + '）').click()
  await expect(page.locator('.receipt')).toHaveCount(task.receipts.length)
}

// Serve only the fixture requested by the browser. The downloaded file is checked against the visible list.
async function serveCsv(page: Page, task: Task) {
  const requests: string[] = []
  await page.route('**/api/tasks/*/receipts.csv*', async route => {
    const url = new URL(route.request().url())
    expect(route.request().method()).toBe('GET')
    expect(url.pathname).toBe('/api/tasks/' + task.id + '/receipts.csv')
    const filter = url.searchParams.get('status')!
    requests.push(filter)
    const rows = task.receipts.filter(r => filter === 'ALL' || filter === r.status)
      .map(r => [task.id, task.version, task.channel, r.recipient, r.status, task.updatedAt,
        task.sourceTaskId ? 'RETRY' : 'INITIAL', task.sourceTaskId ?? ''].join(','))
    await route.fulfill({ contentType: 'text/csv; charset=utf-8', body: [header, ...rows, ''].join('\r\n') })
  })
  return requests
}

async function download(page: Page, task: Task, filter: string, rows: string[]) {
  const [file] = await Promise.all([
    page.waitForEvent('download'),
    page.getByRole('button', { name: /导出 CSV/ }).click(),
  ])
  expect(file.suggestedFilename()).toBe('relaydesk-' + task.id + '-EXPIRED-' + filter + '.csv')
  const csv = await readFile(await file.path(), 'utf8')
  expect(csv.split('\r\n')).toEqual([header, ...rows, ''])
}

test('expired initial CSV follows all three visible filters and preserves the empty retry-source field', async ({ page }) => {
  const task = expiredInitial
  const requests = await serveCsv(page, task)
  await load(page, [task])
  await openReceipts(page, task)
  await expect(page.locator('.receipt-filters button')).toHaveText(['全部 4', '未投递 2', '已拦截 2'])
  await expect(page.locator('.expiry-time-note')).toContainText('过期记录时间为系统处理时间（UTC）')
  const rows = [
    'RD-8030,6,SMS,demo-045,NOT_SENT,' + recorded + ',INITIAL,',
    'RD-8030,6,SMS,demo-013,BLOCKED,' + recorded + ',INITIAL,',
    'RD-8030,6,SMS,demo-014,NOT_SENT,' + recorded + ',INITIAL,',
    'RD-8030,6,SMS,demo-099,BLOCKED,' + recorded + ',INITIAL,',
  ]
  await expect(page.locator('.receipt-export')).toContainText('全部回执 · 4 行')
  await download(page, task, 'ALL', rows)
  await button(page, '未投递 2').click()
  await expect(page.locator('.receipt code')).toHaveText(['demo-045', 'demo-014'])
  await expect(page.locator('.receipt-export')).toContainText('未投递 · 2 行')
  await download(page, task, 'NOT_SENT', [rows[0], rows[2]])
  await button(page, '已拦截 2').click()
  await expect(page.locator('.receipt code')).toHaveText(['demo-013', 'demo-099'])
  await expect(page.locator('.receipt-export')).toContainText('已拦截 · 2 行')
  await download(page, task, 'BLOCKED', [rows[1], rows[3]])
  expect(requests).toEqual(['ALL', 'NOT_SENT', 'BLOCKED'])
})

test('an expired retry exports its source id and disables empty-filter downloads', async ({ page }) => {
  const requests = await serveCsv(page, expiredRetry)
  await load(page, [second, expiredRetry])
  await openReceipts(page, expiredRetry)
  await button(page, '已拦截 0').click()
  await expect(page.getByRole('button', { name: /导出 CSV/ })).toBeDisabled()
  await expect(page.locator('.receipt')).toHaveCount(0)
  expect(requests).toEqual([])
  await button(page, '未投递 2').click()
  await download(page, expiredRetry, 'NOT_SENT', [
    'RD-8022,6,SMS,demo-010,NOT_SENT,' + recorded + ',RETRY,RD-8012',
    'RD-8022,6,SMS,demo-110,NOT_SENT,' + recorded + ',RETRY,RD-8012',
  ])
  expect(requests).toEqual(['NOT_SENT'])
})

test('cancelled, rejected and held receipts never offer CSV export', async ({ page }) => {
  const tasks = [cancelled, rejected, held]
  await load(page, tasks)
  for (const task of tasks) {
    await openReceipts(page, task)
    await expect(page.getByRole('button', { name: /导出 CSV/ })).toHaveCount(0)
    await page.keyboard.press('Escape')
    await expect(page.getByRole('dialog')).toHaveCount(0)
  }
})
