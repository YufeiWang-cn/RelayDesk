import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { expect, test, type Page } from '@playwright/test'
import { actorHeaders, advanceTask, createDraft } from './actors'
import type { Task } from '../src/relay'
import type { Overview } from '../src/workbench'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const collection = /\/api\/tasks(?:\?.*)?$/

test('switching filters hides stale matches and ignores an earlier slow response', async ({ page }) => {
  let release!: () => void
  const delayed = new Promise<void>(resolve => { release = resolve })
  await page.route(collection, async route => {
    if (new URL(route.request().url()).searchParams.get('q') !== 'RD-1006') return route.continue()
    const response = await route.fetch()
    await delayed
    await route.fulfill({ response })
  })
  await page.goto('/')
  const search = page.getByRole('searchbox')
  const rows = page.locator('tbody .task-title small')
  await expect(rows).toHaveCount(8)
  const request = page.waitForRequest('**/api/tasks?q=RD-1006')
  await search.fill('RD-1006')
  await request
  await expect(rows).toHaveCount(0)
  const cancelled = page.waitForEvent('requestfailed', req => req.url().endsWith('/api/tasks?q=RD-1006'))
  await search.fill('RD-1005')
  await expect(rows).toHaveText(['RD-1005'])
  release()
  expect((await cancelled).failure()?.errorText).toContain('ABORTED')
  await expect(rows).toHaveText(['RD-1005'])
})

test('rapid typing requests only the final query, while filters and clearing are immediate', async ({ page }) => {
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  await page.goto('/')
  await expect(page.locator('tbody tr')).toHaveCount(8)
  const reads: string[] = []
  page.on('request', req => {
    if (collection.test(req.url())) reads.push(new URL(req.url()).search)
  })
  const search = page.getByRole('searchbox')
  for (const char of 'QuarterlyReport') {
    await search.pressSequentially(char)
    await page.clock.runFor(35)
  }
  expect(reads).toEqual([])
  await expect(page.getByText('正在加载', { exact: true })).toBeVisible()
  await expect(page.getByText('数据暂不可用', { exact: true })).toHaveCount(0)
  await page.clock.runFor(200)
  await expect(page.getByText('没有符合条件的结果', { exact: true })).toBeVisible()
  expect(reads).toEqual(['?q=QuarterlyReport'])
  const filter = page.waitForResponse(collection)
  await page.getByLabel('投递通道').selectOption('SMS')
  await (await filter).finished()
  const clear = page.waitForResponse(collection)
  await search.clear()
  await (await clear).finished()
  await expect(page.locator('tbody tr').first()).toBeVisible()
  expect(reads.slice(1)).toEqual(['?channel=SMS&q=QuarterlyReport', '?channel=SMS'])
})

test('switching views preserves an explicit refresh in progress', async ({ request, page }) => {
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  await page.goto('/')
  await expect(page.locator('tbody tr')).toHaveCount(8)
  const saved = await createDraft(request, randomUUID(), {
    title: '切换页面保留刷新', templateId: 'arrival', recipients: ['demo-001'],
  })
  let release!: () => void, fetched!: () => void, reads = 0
  const delayed = new Promise<void>(resolve => { release = resolve })
  const started = new Promise<void>(resolve => { fetched = resolve })
  await page.route('**/api/tasks', async route => {
    reads++
    const response = await route.fetch()
    fetched()
    await delayed
    await route.fulfill({ response })
  })
  await button(page, '刷新数据').click()
  await started
  await button(page, '投递分析').click()
  await expect(page.locator('[data-metric="tasks"]')).toBeVisible()
  release()
  await expect(button(page, '刷新数据')).toBeEnabled()
  await button(page, '群发任务').click()
  await expect(page.locator('tbody .task-title small').first()).toHaveText(saved.id)
  expect(reads).toBe(1)
})

test('clearing before the delay ends revalidates the last shown path immediately', async ({ request, page }) => {
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  await page.goto('/')
  await expect(page.locator('tbody tr')).toHaveCount(8)
  const saved = await createDraft(request, randomUUID(), {
    title: '清空搜索期间新增', templateId: 'arrival', recipients: ['demo-001'],
  })
  const reads: string[] = []
  page.on('request', req => {
    if (collection.test(req.url())) reads.push(new URL(req.url()).search)
  })
  const search = page.getByRole('searchbox')
  await search.pressSequentially('a')
  await page.clock.runFor(35)
  await search.clear()
  await expect(page.locator('tbody .task-title small').first()).toHaveText(saved.id)
  await page.clock.runFor(300)
  expect(reads).toEqual([''])
})

test('IME commits and supplementary characters share a trailing search, paste is immediate', async ({ page }) => {
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  await page.goto('/')
  await expect(page.locator('tbody tr')).toHaveCount(8)
  const reads: string[] = []
  page.on('request', req => {
    if (collection.test(req.url())) reads.push(new URL(req.url()).searchParams.get('q')!)
  })
  const search = page.getByRole('searchbox')
  await search.focus()
  for (const committed of ['周末', '到站', '提醒']) {
    await search.evaluate((el: HTMLInputElement, text) => {
      const value = el.value
      el.dispatchEvent(new CompositionEvent('compositionstart'))
      el.value += 'zh'
      el.dispatchEvent(new InputEvent('input', { bubbles: true, isComposing: true }))
      el.value = value + text
      el.dispatchEvent(new CompositionEvent('compositionend', { data: text }))
    }, committed)
    await page.clock.runFor(35)
  }
  for (const emoji of ['😀', '😄']) {
    await search.pressSequentially(emoji)
    await page.clock.runFor(35)
  }
  expect(reads).toEqual([])
  await page.clock.runFor(200)
  await expect.poll(() => reads).toEqual(['周末到站提醒😀😄'])
  await search.evaluate((el: HTMLInputElement) => {
    el.value = 'RD-1006'
    el.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertFromPaste' }))
  })
  await expect(page.locator('tbody .task-title small')).toHaveText(['RD-1006'])
  expect(reads).toEqual(['周末到站提醒😀😄', 'RD-1006'])
})

test('summary pagination searches across pages and fetches details only when opened', async ({ page, request }) => {
  const title = '工作台独立分页' + randomUUID().slice(0, 6)
  const items: Task[] = []
  for (let i = 0; i < 10; i++) items.push(await createDraft(request, randomUUID(), {
    title: title + i, templateId: 'arrival', recipients: ['demo-001', 'demo-020'],
  }))
  const reads: string[] = []
  page.on('request', req => {
    if (new URL(req.url()).pathname.startsWith('/api/tasks')) reads.push(req.url())
  })
  const first = page.waitForResponse(collection)
  await page.goto('/')
  const response = await first
  expect(response.request().headers()['x-relay-view']).toBe('summary')
  const result = await response.json() as Overview
  expect(result.rows).toHaveLength(8)
  for (const summary of result.rows) {
    expect(summary).not.toHaveProperty('events')
    expect(summary).not.toHaveProperty('content')
    expect(summary).not.toHaveProperty('receipts')
  }
  await expect(page.locator('tbody tr')).toHaveCount(8)
  expect(reads).toHaveLength(1)
  await page.getByRole('searchbox').fill(title)
  await expect(page.locator('.paging')).toContainText('共 10 条')
  await button(page, '下一页').click()
  await expect(page.locator('tbody .task-title small')).toHaveText([items[1].id, items[0].id])
  const open = page.waitForResponse('**/api/tasks/' + items[0].id + '/family')
  await button(page, '查看 ' + items[0].title).click()
  expect(await (await open).json()).toEqual([items[0]])
  await expect(page.locator('dialog .task-id')).toHaveText(items[0].id)
  await page.keyboard.press('Escape')
  await page.getByRole('searchbox').fill(items[9].id.toUpperCase())
  await expect(page.locator('tbody .task-title small')).toHaveText([items[9].id])
  await expect(page.locator('.paging')).toContainText('1 / 1')
})

test('one change notification refreshes the current page for an entire group of decisions', async ({ page, request }) => {
  const title = '批量变更' + randomUUID().slice(0, 6)
  const items: Task[] = []
  for (let i = 0; i < 8; i++) items.push(await createDraft(request, randomUUID(), {
    title: title + i, templateId: 'arrival', recipients: ['demo-001'],
  }))
  await page.clock.install({ time: new Date('2099-12-01T10:00:00Z') })
  await page.clock.pauseAt(new Date('2099-12-01T10:01:00Z'))
  await page.goto('/')
  await page.getByRole('searchbox').fill(title)
  await page.clock.runFor(200)
  await expect(page.locator('.paging')).toContainText('共 8 条')
  const reads: string[] = []
  page.on('request', req => {
    const path = new URL(req.url()).pathname
    if (path.startsWith('/api/task')) reads.push(path)
  })
  await Promise.all(items.map(item => advanceTask(request, item, 'SUBMIT')))
  await page.clock.runFor(2501)
  await expect(page.locator('tbody .task-stage')).toHaveText(items.map(() => '待初审'))
  expect(reads).toEqual(['/api/task-changes', '/api/tasks'])
})

test('the outstanding export contains only remaining recipients and preserves both original CSVs', async ({ page, request }) => {
  const title = '未送达名单' + randomUUID().slice(0, 6)
  const draft = await createDraft(request, randomUUID(), {
    title, templateId: 'weekly', recipients: ['demo-001', 'demo-010', 'demo-013', 'demo-020', 'demo-040'],
  })
  const source = await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const created = await request.post('/api/tasks/' + source.id + '/retry-draft', {
    headers: actorHeaders('AUTHOR'), data: { version: source.version },
  })
  expect(created.status()).toBe(201)
  const retry = await advanceTask(request, await created.json(), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  await page.setViewportSize({ width: 360, height: 800 })
  await page.goto('/')
  await button(page, '显示导航').click()
  await button(page, '投递分析').click()
  await button(page, '筛选邮件').click()
  await button(page, '查看未送达名单 ' + title).click()
  const members = page.locator('.remaining-members')
  await expect(members.locator('code')).toHaveText(['demo-020', 'demo-040'])
  await expect(members).toContainText('已重试，不能再次投递')
  await expect(members).toContainText(retry.id)
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(360)
  const download = page.waitForEvent('download')
  await button(page, '导出未送达名单').click()
  const file = await download
  expect(file.suggestedFilename()).toBe('relaydesk-remaining-EMAIL.csv')
  const csv = await readFile(await file.path(), 'utf8')
  expect(csv.startsWith('\uFEFF首发任务编号,最近实际投递编号,投递通道,虚拟收件人,重试状态,统计时间(UTC)\r\n')).toBe(true)
  const rows = csv.split('\r\n').slice(1, -1).map(row => row.split(','))
  expect(rows.every(row => row[2] === 'EMAIL')).toBe(true)
  expect(rows.filter(row => row[0] === source.id).map(row => row.slice(0, 4))).toEqual(
    ['demo-020', 'demo-040'].map(id => [source.id, retry.id, 'EMAIL', id]))
  for (const [task, count] of [[source, 3], [retry, 2]] as const) {
    const original = await request.get('/api/tasks/' + task.id + '/receipts.csv?status=FAILED')
    expect(original.status()).toBe(200)
    expect((await original.text()).split('\r\n').slice(1, -1)).toHaveLength(count)
  }
})
