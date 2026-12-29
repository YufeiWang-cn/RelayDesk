import { readFile } from 'node:fs/promises'
import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { actorHeaders, advanceTask, createDraft } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const metric = (page: Page, name: string) => page.locator('[data-metric="' + name + '"]')

// Keep each scenario independent of the other specs sharing this in-memory server.
async function showReport(page: Page, include: (task: Task) => boolean) {
  await page.route('**/api/tasks', async route => {
    // Request the complete legacy fixture explicitly. Do not retain a cursor from a different page.
    const response = await page.request.get('/api/tasks')
    const tasks: Task[] = await response.json()
    await route.fulfill({ response, json: tasks.filter(include) })
  })
  await page.goto('/')
  await button(page, '投递分析').click()
  await expect(page.locator('.delivery-insights')).toBeVisible()
}

test('the initial report excludes blocked recipients and drills down to the original task', async ({ page }) => {
  await showReport(page, task => task.id.startsWith('RD-'))
  await expect(metric(page, 'tasks')).toHaveText('3')
  await expect(metric(page, 'attempted')).toHaveText('175')
  await expect(metric(page, 'blocked')).toHaveText('3')
  await expect(metric(page, 'delivered')).toHaveText('159')
  await expect(metric(page, 'failed')).toHaveText('16')
  await expect(metric(page, 'rate')).toHaveText('90.9%')
  await expect(page.locator('.unresolved-row')).toHaveCount(3)
  await expect(page.locator('.unresolved-row').first()).toHaveAttribute('data-task-id', 'RD-1006')
  if (process.env.CAPTURE_DOCS) {
    await page.screenshot({ path: '../docs/images/insights.png', fullPage: true, animations: 'disabled' })
  }
  await button(page, '筛选短信').click()
  await expect(metric(page, 'attempted')).toHaveText('148')
  await expect(metric(page, 'remaining')).toHaveText('14')
  await button(page, '查看原任务 自提点到站通知').click()
  await expect(button(page, '发送失败 8')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(button(page, '筛选短信')).toHaveAttribute('aria-pressed', 'true')
  await button(page, '筛选富媒体消息').click()
  await expect(page.locator('.delivery-insights')).toContainText('暂无已完成的首发任务')
  await expect(page.locator('.unresolved-row')).toHaveCount(0)
  await button(page, '全部通道').click()
  await expect(metric(page, 'remaining')).toHaveText('16')
})

async function send(page: Page, key: string, recipients: string[]) {
  const draft = await createDraft(page.request, key, {
    title: '独立分析样例', templateId: 'exhibition', recipients,
  })
  return advanceTask(page.request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
}

test('only delivered retries recover a failure on the matching original task', async ({ page }) => {
  const first = await send(page, 'report-first', ['demo-001', 'demo-010', 'demo-013', 'demo-020'])
  const second = await send(page, 'report-second', ['demo-010'])
  const response = await page.request.post('/api/tasks/' + first.id + '/retry-draft', {
    headers: actorHeaders('AUTHOR'), data: { version: first.version },
  })
  expect(response.status()).toBe(201)
  const retry: Task = await response.json()
  await showReport(page, task => [first.id, second.id, retry.id].includes(task.id))
  await button(page, '筛选富媒体消息').click()
  await expect(metric(page, 'remaining')).toHaveText('3')
  await expect(metric(page, 'recovered')).toHaveText('0')
  await advanceTask(page.request, retry, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  await button(page, '刷新数据').click()
  await expect(metric(page, 'recovered')).toHaveText('1')
  await expect(metric(page, 'remaining')).toHaveText('2')
  await expect(metric(page, 'tasks')).toHaveText('2')
  await expect(metric(page, 'attempted')).toHaveText('4')
  await expect(metric(page, 'firstRate')).toHaveText('25.0%')
  await expect(metric(page, 'rate')).toHaveText('50.0%')
  await expect(page.locator('.unresolved-row')).toHaveCount(2)
  await expect(button(page, '筛选富媒体消息')).toHaveAttribute('aria-pressed', 'true')
})

test('mixed retry details and CSV distinguish blocked recipients from failed attempts', async ({ page }) => {
  const first = await send(page, 'report-mixed', ['demo-010', 'demo-020', 'demo-013'])
  const response = await page.request.post('/api/tasks/' + first.id + '/retry-draft', {
    headers: actorHeaders('AUTHOR'), data: { version: first.version },
  })
  const retry = await advanceTask(page.request, await response.json(), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  // A historical failure became blocked before the retry.
  first.receipts.find(row => row.recipient === 'demo-013')!.status = 'FAILED'
  retry.receipts.push({ recipient: 'demo-013', status: 'BLOCKED' })
  await page.route('**/api/tasks', route => route.fulfill({ json: [retry, first] }))
  await page.goto('/')
  await button(page, '投递分析').click()
  await button(page, '查看未送达名单 ' + first.title).click()
  const rows = page.locator('.remaining-members p')
  await expect(rows.filter({ hasText: 'demo-013' })).toContainText(first.id + ' · 重试被拦截，未实际投递')
  await expect(rows.filter({ hasText: 'demo-020' })).toContainText(retry.id + ' · 已重试，不能再次投递')
  const saved = page.waitForEvent('download')
  await button(page, '导出未送达名单').click()
  const file = await readFile(await (await saved).path(), 'utf8')
  expect(file.trim().split(/\r?\n/).slice(1).map(row => row.split(',').slice(0, 5))).toEqual([
    [first.id, retry.id, first.channel, 'demo-020', '已重试，不能再次投递'],
    [first.id, first.id, first.channel, 'demo-013', '重试被拦截，未实际投递'],
  ])
})

test('mobile distinguishes an empty report from a fully delivered one', async ({ page }) => {
  const task = await send(page, 'report-delivered', ['demo-007', 'demo-013'])
  await showReport(page, item => item.id === task.id)
  await page.setViewportSize({ width: 360, height: 800 })
  await expect(metric(page, 'rate')).toHaveText('100.0%')
  await expect(page.locator('.delivery-insights')).toContainText('已全部送达')
  await expect(metric(page, 'blocked')).toHaveText('1')
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(360)
  await button(page, '筛选邮件').click()
  await expect(page.locator('.delivery-insights')).toContainText('暂无已完成的首发任务')
  await expect(metric(page, 'rate')).toHaveText('—')
  await expect(metric(page, 'attempted')).toHaveText('0')
})
