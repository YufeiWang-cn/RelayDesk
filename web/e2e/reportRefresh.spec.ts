import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { expect, test, type Page } from '@playwright/test'
import { advanceTask, createDraft } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const tasks = (page: Page) => page.locator('[data-metric="tasks"]')

function gate() {
  let release!: () => void
  const wait = new Promise<void>(resolve => { release = resolve })
  return { wait, release }
}

test('a stream of updates cannot starve the first report or start overlapping reads', async ({ page, request }) => {
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  const first = gate(), second = gate()
  let reads = 0, initial = -1
  await page.route('**/api/delivery-report', async route => {
    const n = ++reads
    const response = await route.fetch()
    if (n === 1) {
      initial = (await response.json()).total.tasks
      await first.wait
    } else if (n === 2) await second.wait
    await route.fulfill({ response })
  })
  await page.goto('/')
  await button(page, '投递分析').click()
  await expect.poll(() => initial).toBeGreaterThan(0)
  async function poll() {
    const refreshed = page.waitForResponse('**/api/tasks')
    await page.clock.runFor(2501)
    await (await refreshed).finished()
    await expect(button(page, '刷新数据')).toBeEnabled()
  }
  const drafts = []
  for (let i = 0; i < 2; i++) {
    drafts.push(await createDraft(request, randomUUID(), {
      title: '更新报表 ' + i, templateId: 'arrival', recipients: ['demo-001'],
    }))
    await poll()
  }
  for (const draft of drafts) {
    await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    await poll()
  }
  expect(reads).toBe(1)
  first.release()
  await expect(tasks(page)).toHaveText(String(initial))
  await expect(page.getByText('正在更新，当前展示和导出的是', { exact: false })).toBeVisible()
  await expect.poll(() => reads).toBe(2)
  second.release()
  await expect(tasks(page)).toHaveText(String(initial + 2))
  await expect(page.locator('.delivery-insights')).toHaveAttribute('aria-busy', 'false')
  await createDraft(request, randomUUID(), {
    title: '不触发重新统计的草稿', templateId: 'arrival', recipients: ['demo-002'],
  })
  await poll()
  expect(reads).toBe(2)
})

test('switching channels discards a late refresh for the previous channel', async ({ page }) => {
  await page.goto('/')
  await button(page, '投递分析').click()
  await expect(tasks(page)).toBeVisible()
  const responseGate = gate()
  let started = false
  await page.route('**/api/delivery-report', async route => {
    const response = await route.fetch()
    started = true
    await responseGate.wait
    await route.fulfill({ response })
  }, { times: 1 })
  await button(page, '刷新数据').click()
  await expect.poll(() => started).toBe(true)
  const sms = page.waitForResponse('**/api/delivery-report?channel=SMS')
  await button(page, '筛选短信').click()
  const count = (await (await sms).json()).total.tasks
  await expect(tasks(page)).toHaveText(String(count))
  const finished = page.waitForResponse('**/api/delivery-report')
  responseGate.release()
  await (await finished).finished()
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  await expect(tasks(page)).toHaveText(String(count))
  await expect(button(page, '筛选短信')).toHaveAttribute('aria-pressed', 'true')
})

async function prepareRetry(page: Page) {
  const request = page.request
  const draft = await createDraft(request, randomUUID(), {
    title: '独立更新名单 ' + randomUUID(), templateId: 'arrival', recipients: ['demo-010', 'demo-020'],
  })
  const source = await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const response = await request.post('/api/tasks/' + source.id + '/retry-draft', {
    headers: { 'X-Relay-Actor': 'AUTHOR' }, data: { version: source.version },
  })
  expect(response.status()).toBe(201)
  const retry = await advanceTask(request, await response.json(), 'SUBMIT', 'APPROVE', 'CONFIRM')
  await page.goto('/')
  await button(page, '投递分析').click()
  await button(page, '查看原任务 ' + draft.title).click()
  await button(page, '查看重试任务').click()
  await button(page, '模拟发送').click()
  return { source, retry }
}

test('a committed retry invalidates the CSV even if the summary cannot reload', async ({ page }) => {
  const { source, retry } = await prepareRetry(page)

  const report = gate(), summary = gate()
  await page.route('**/api/tasks', async route => {
    await summary.wait
    await route.abort()
  })
  await page.route('**/api/delivery-report', async route => {
    await report.wait
    await route.continue()
  })
  const read = page.waitForRequest('**/api/delivery-report')
  await button(page, '确认模拟发送').click()
  await expect(page.locator('dialog .badge.COMPLETED')).toBeVisible()
  await read
  await page.keyboard.press('Escape')
  const download = button(page, '导出未送达名单')
  await expect(download).toBeDisabled()
  await expect(page.getByText('当前仅供查看', { exact: false })).toBeVisible()
  report.release()
  await expect(download).toBeEnabled()
  const checkFile = async () => {
    const saved = page.waitForEvent('download')
    await download.click()
    const file = await readFile(await (await saved).path(), 'utf8')
    const rows = file.split(/\r?\n/).filter(row => row.startsWith(source.id + ','))
    expect(rows.map(row => row.split(',').slice(0, 4))).toEqual([[source.id, retry.id, source.channel, 'demo-020']])
  }
  await checkFile()
  summary.release()
  await expect(page.locator('main [role=alert]').first()).toContainText('无法连接')
  await checkFile()
})

test('a lost dispatch response locks only affected exports until verification, including after reload', async ({ page }) => {
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  const { source, retry } = await prepareRetry(page)
  const path = '**/api/tasks/' + retry.id
  await page.route(path + '/actions', async route => {
    const written = await route.fetch()
    expect((await written.json()).status).toBe('COMPLETED')
    await route.abort()
  })
  await page.route(path, route => route.abort())
  await button(page, '确认模拟发送').click()
  await expect(button(page, '重试刷新')).toBeVisible()
  await page.keyboard.press('Escape')
  const download = button(page, '导出未送达名单')
  const verify = button(page, '核对投递任务')
  await expect(verify).toBeVisible()
  await expect(download).toBeDisabled()
  await button(page, '查看未送达名单 ' + source.title).click()
  await expect(page.locator('.remaining-members strong')).toHaveCount(0)
  await button(page, '筛选邮件').click()
  await expect(verify).toBeHidden()
  await expect(download).toBeEnabled()
  await button(page, '筛选短信').click()
  await expect(download).toBeDisabled()
  await page.reload()
  await button(page, '投递分析').click()
  await expect(verify).toBeVisible()
  await expect(download).toBeDisabled()
  await page.unroute(path)
  const updated = gate()
  await page.route('**/api/delivery-report', async route => {
    await updated.wait
    await route.continue()
  })
  await verify.click()
  await expect(page.locator('dialog .badge.COMPLETED')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(verify).toBeHidden()
  await expect(download).toBeDisabled()
  updated.release()
  await expect(download).toBeEnabled()
  const saved = page.waitForEvent('download')
  await download.click()
  const file = await readFile(await (await saved).path(), 'utf8')
  expect(file.split(/\r?\n/).filter(row => row.startsWith(source.id + ',')).map(row => row.split(',')[3]))
    .toEqual(['demo-020'])
})

for (const delayed of [false, true]) {
  test('the summary reuses a matching ' + (delayed ? 'in-flight' : 'completed') + ' report and still detects later deliveries', async ({ page }) => {
    await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
    await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
    let reads = 0
    const report = gate()
    await page.route('**/api/delivery-report', async route => {
      const response = await route.fetch()
      if (++reads === 2 && delayed) await report.wait
      await route.fulfill({ response })
    })
    await prepareRetry(page)
    const download = button(page, '导出未送达名单')
    await button(page, '确认模拟发送').click()
    await expect(page.locator('dialog .badge.COMPLETED')).toBeVisible()
    await expect.poll(() => reads).toBe(2)
    if (!delayed) await expect(download).toBeEnabled()
    const refreshed = page.waitForResponse('**/api/tasks')
    await page.keyboard.press('Escape')
    await (await refreshed).finished()
    await expect(button(page, '刷新数据')).toBeEnabled()
    report.release()
    await expect(download).toBeEnabled()
    await expect(page.locator('.delivery-insights')).toHaveAttribute('aria-busy', 'false')
    expect(reads).toBe(2)
    const before = Number(await tasks(page).innerText())
    const draft = await createDraft(page.request, randomUUID(), {
      title: '独立投递', templateId: 'arrival', recipients: ['demo-001'],
    })
    await advanceTask(page.request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    await page.clock.runFor(2501)
    await expect(tasks(page)).toHaveText(String(before + 1))
    expect(reads).toBe(3)
    await button(page, '刷新数据').click()
    await expect.poll(() => reads).toBe(4)
  })
}

test('a failed channel keeps the controls available for another channel and all channels', async ({ page }) => {
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  await page.goto('/')
  await button(page, '投递分析').click()
  await expect(tasks(page)).toBeVisible()
  let reads = 0
  await page.route('**/api/delivery-report?channel=SMS', route => {
    reads++
    return route.abort()
  })
  await button(page, '筛选短信').click()
  const notice = page.getByText('未能更新分析', { exact: false })
  await expect(notice).toBeVisible()
  for (const delay of [2000, 5000, 15000]) {
    const failed = page.waitForEvent('requestfailed', r => r.url().endsWith('channel=SMS'))
    await page.clock.runFor(delay + 1)
    await failed
    await expect(page.locator('.delivery-insights')).toHaveAttribute('aria-busy', 'false')
  }
  expect(reads).toBe(4)
  await expect(tasks(page)).toHaveCount(0)
  await expect(button(page, '导出未送达名单')).toHaveCount(0)
  await expect(page.locator('.channel-list button')).toHaveCount(3)
  await button(page, '筛选邮件').click()
  await expect(tasks(page)).toBeVisible()
  await expect(notice).toBeHidden()
  await expect(button(page, '导出未送达名单')).toBeEnabled()
  await button(page, '全部通道').click()
  await expect(tasks(page)).toBeVisible()
  await expect(button(page, '全部通道')).toHaveAttribute('aria-pressed', 'true')
})

for (const failing of ['templates', 'tasks']) {
  test('manual SMS refresh survives a failed ' + failing + ' request', async ({ page }) => {
    await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
    await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
    await page.goto('/')
    await expect(button(page, '新建任务')).toBeEnabled()
    await button(page, '投递分析').click()
    await expect(tasks(page)).toBeVisible()
    let reports = 0
    const path = '**/api/delivery-report?channel=SMS'
    await page.route(path, route => ++reports <= 4 ? route.abort() : route.continue())
    await button(page, '筛选短信').click()
    const error = page.getByText('未能更新分析', { exact: false })
    await expect(error).toBeVisible()
    for (const delay of [2000, 5000, 15000]) {
      const failed = page.waitForEvent('requestfailed', r => r.url().endsWith('channel=SMS'))
      await page.clock.runFor(delay + 1)
      await failed
      await expect(page.locator('.delivery-insights')).toHaveAttribute('aria-busy', 'false')
    }
    expect(reports).toBe(4)
    await page.route('**/api/' + failing, route => route.abort(), { times: 1 })
    const refreshed = page.waitForResponse(path)
    await button(page, '刷新数据').click()
    const latest = await (await refreshed).json()
    await expect(tasks(page)).toHaveText(String(latest.total.tasks))
    await expect(error).toHaveCount(0)
    await expect(page.locator('main [role=alert]')).toContainText('无法连接')
    await expect(button(page, '筛选短信')).toHaveAttribute('aria-pressed', 'true')
    expect(reports).toBe(5)
  })
}

test('reading a completed off-page retry invalidates old exports before polling', async ({ page, request }) => {
  const draft = await createDraft(request, randomUUID(), {
    title: '读取最新回执 ' + randomUUID(), templateId: 'arrival', recipients: ['demo-010', 'demo-020'],
  })
  const source = await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const response = await request.post('/api/tasks/' + source.id + '/retry-draft', {
    headers: { 'X-Relay-Actor': 'AUTHOR' }, data: { version: source.version },
  })
  expect(response.status()).toBe(201)
  const retry = await advanceTask(request, await response.json(), 'SUBMIT', 'APPROVE', 'CONFIRM')
  for (let i = 0; i < 8; i++) await createDraft(request, randomUUID(), {
    title: '列表占位 ' + i, templateId: 'arrival', recipients: ['demo-001'],
  })
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  await page.goto('/')
  await button(page, '投递分析').click()
  await button(page, '查看原任务 ' + draft.title).click()
  await advanceTask(request, retry, 'DISPATCH')
  const report = gate()
  await page.route('**/api/delivery-report', async route => {
    await report.wait
    await route.continue()
  })
  await button(page, '查看重试任务').click()
  await expect(page.locator('dialog .badge.COMPLETED')).toBeVisible()
  await page.keyboard.press('Escape')
  const download = button(page, '导出未送达名单')
  await expect(download).toBeDisabled()
  await expect(page.getByText('当前仅供查看', { exact: false })).toBeVisible()
  report.release()
  await expect(download).toBeEnabled()
  const saved = page.waitForEvent('download')
  await download.click()
  const file = await readFile(await (await saved).path(), 'utf8')
  expect(file.split(/\r?\n/).filter(row => row.startsWith(source.id + ',')).map(row => row.split(',')[3]))
    .toEqual(['demo-020'])
})

test('a lost application response pauses advice and CSV until its generation is verified', async ({ page, request }) => {
  const draft = await createDraft(request, randomUUID(), {
    title: '待核对重试申请 ' + randomUUID(), templateId: 'arrival', recipients: ['demo-010'],
  })
  const source = await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
  await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
  await page.goto('/')
  await button(page, '投递分析').click()
  await button(page, '查看原任务 ' + draft.title).click()
  let writes = 0
  await page.route('**/api/tasks/' + source.id + '/retry-draft', async route => {
    writes++
    expect((await route.fetch()).status()).toBe(201)
    await route.abort()
  })
  await page.route('**/api/tasks', route => route.abort(), { times: 1 })
  await button(page, '重试失败项').click()
  await button(page, '创建重试草稿').click()
  await expect(button(page, '重试刷新')).toBeEnabled()
  await page.keyboard.press('Escape')
  const download = button(page, '导出未送达名单')
  await expect(download).toBeDisabled()
  await button(page, '查看未送达名单 ' + draft.title).click()
  await expect(page.locator('.remaining-members strong')).toHaveCount(0)
  await button(page, '筛选邮件').click()
  await expect(download).toBeEnabled()
  // If the automatic verification on reload also fails, manual recovery is still available.
  const retryRead = page.waitForEvent('requestfailed', r => r.url().endsWith('/' + source.id + '/family'))
  await page.route('**/api/tasks/' + source.id + '/family', route => route.abort(), { times: 1 })
  await page.reload()
  await retryRead
  await button(page, '投递分析').click()
  await expect(download).toBeDisabled()
  await button(page, '核对投递任务').click()
  await expect(button(page, '查看重试任务')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(download).toBeEnabled()
  const saved = page.waitForEvent('download')
  await download.click()
  const file = await readFile(await (await saved).path(), 'utf8')
  expect(file.split(/\r?\n/).filter(row => row.startsWith(source.id + ',')).map(row => row.split(',')[4]))
    .toEqual(['已有重试申请'])
  expect(writes).toBe(1)
})

for (const mode of ['reload', 'refresh', 'poll'] as const) {
  test('verify a lost retry by origin without a second write · ' + mode, async ({ request, page }) => {
    const draft = await createDraft(request, randomUUID(), {
      title: '自动核对重试 ' + randomUUID(), templateId: 'arrival', recipients: ['demo-010'],
    })
    const source = await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    await page.clock.install({ time: new Date('2099-01-03T08:30:45Z') })
    await page.clock.pauseAt(new Date('2099-01-03T08:31:45Z'))
    await page.goto('/')
    await button(page, '投递分析').click()
    await button(page, '查看原任务 ' + draft.title).click()
    let writes = 0, checks = 0
    const hold = gate()
    await page.route('**/api/tasks/' + source.id + '/retry-draft', async route => {
      writes++
      expect((await route.fetch()).status()).toBe(201)
      await route.abort()
    })
    await page.route('**/api/tasks', route => route.abort(), { times: 1 })
    await button(page, '重试失败项').click()
    await button(page, '创建重试草稿').click()
    await expect(button(page, '重试刷新')).toBeEnabled()
    await page.keyboard.press('Escape')
    const download = button(page, '导出未送达名单')
    await expect(download).toBeDisabled()
    await page.route('**/api/tasks/' + source.id + '/family', async route => {
      checks++
      expect(route.request().method()).toBe('GET')
      const response = await route.fetch()
      await hold.wait
      await route.fulfill({ response })
    })
    if (mode === 'reload') {
      await page.reload()
      await button(page, '投递分析').click()
    } else if (mode === 'refresh') await button(page, '刷新数据').click()
    else await page.clock.runFor(2501)
    await expect.poll(() => checks).toBe(1)
    await expect(button(page, '刷新数据')).toBeEnabled()
    await button(page, '刷新数据').click()
    await expect(button(page, '刷新数据')).toBeEnabled()
    await expect(download).toBeDisabled()
    hold.release()
    await expect(button(page, '核对投递任务')).toHaveCount(0)
    await expect(download).toBeEnabled()
    const saved = page.waitForEvent('download')
    await download.click()
    const file = await readFile(await (await saved).path(), 'utf8')
    expect(file.split(/\r?\n/).filter(row => row.startsWith(source.id + ',')).map(row => row.split(',')[4]))
      .toEqual(['已有重试申请'])
    expect([writes, checks]).toEqual([1, 1])
  })
}

test('midnight failures keep read-only totals and recover without a task write', async ({ page }) => {
  await page.clock.install({ time: new Date('2099-12-30T23:58:00Z') })
  await page.clock.pauseAt(new Date('2099-12-30T23:59:59Z'))
  await page.goto('/')
  await button(page, '投递分析').click()
  await button(page, '查看未送达名单 自提点到站通知').click()
  const advice = page.locator('.remaining-members strong')
  const download = button(page, '导出未送达名单')
  await expect(advice).toBeVisible()
  const count = await tasks(page).innerText()
  await page.route('**/api/delivery-report', route => route.abort(), { times: 1 })
  await page.clock.runFor(1001)
  await expect(page.getByText('未能更新分析', { exact: false })).toBeVisible()
  await expect(page.locator('.channel-list button')).toHaveCount(3)
  await expect(tasks(page)).toHaveText(count)
  await expect(advice).toBeHidden()
  await expect(download).toBeDisabled()
  await page.clock.runFor(2001)
  await expect(download).toBeEnabled()
  await expect(advice).toBeVisible()
  await expect(page.getByText('未能更新分析', { exact: false })).toBeHidden()
})

test('pending startup verification is separate from diagnosed failures and isolated due checks', async ({ page }) => {
  let checking = true
  await page.route('**/api/tasks', async route => {
    const response = await route.fetch()
    const result = await response.json()
    await route.fulfill({ response, json: { ...result, pending: checking ? 15 : 0, isolated: 0 } })
  })
  await page.route('**/api/scheduler', async route => {
    const response = await route.fetch()
    await route.fulfill({ response, json: { ...await response.json(), isolatedDueChecks: 500, dueChecks: 1 } })
  })
  await page.goto('/')
  await expect(page.getByText('正在核验历史任务', { exact: false })).toContainText('15 条')
  await expect(page.locator('.isolated')).toHaveCount(0)
  await button(page, '投递分析').click()
  await expect(button(page, '导出未送达名单')).toBeDisabled()
  await expect(page.locator('[data-scheduler="dueChecks"]')).toHaveText('1')
  await expect(page.locator('[data-scheduler="isolatedDueChecks"]')).toContainText('500')
  checking = false
  await button(page, '刷新数据').click()
  await expect(page.getByText('正在核验历史任务', { exact: false })).toHaveCount(0)
  await expect(button(page, '导出未送达名单')).toBeEnabled()
})
