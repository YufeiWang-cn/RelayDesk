import { randomUUID } from 'node:crypto'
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
