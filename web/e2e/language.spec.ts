import { readFile } from 'node:fs/promises'
import { expect, test, type Page, type Locator } from '@playwright/test'
import type { Task } from '../src/relay'

const button = (page: Page | Locator, name: string) => page.getByRole('button', { name, exact: true })

// Language controls intentionally name the target language. Only use this on unmodified sample data.
async function translated(area: Locator) {
  const text = await area.evaluate(root => Array.from(root.querySelectorAll('*'))
    .filter(node => !node.closest('.language-switch') && (node.getClientRects().length || node.tagName === 'OPTION'))
    .flatMap(node => [node.getAttribute('aria-label'), node.getAttribute('title'), node.getAttribute('placeholder'),
      ...Array.from(node.childNodes).filter(child => child.nodeType === Node.TEXT_NODE).map(child => child.textContent)])
    .filter(value => value && /[\u3400-\u9fff]/.test(value)))
  expect(text).toEqual([])
}

async function fits(page: Page) {
  const clipped = await page.evaluate(() => Array.from(document.querySelectorAll(
    '.topbar, .board, .metric, dialog[open] .panel, dialog[open] .panel-content, button, .badge, .heading, th, .delivery-insights'
  )).filter(el => el.clientWidth && el.scrollWidth > el.clientWidth + 2)
    .map(el => [el.className, el.textContent?.trim().slice(0, 40), el.scrollWidth - el.clientWidth]))
  expect(clipped).toEqual([])
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
}

test('language is remembered, can change inside a draft and never rewrites entered text', async ({ page }) => {
  await page.goto('/')
  await expect(page.locator('html')).toHaveAttribute('lang', 'zh-CN')
  await button(page, 'Switch to English').click()
  await expect(page).toHaveTitle('Tasks · RelayDesk')
  await page.reload()
  await expect(page.locator('html')).toHaveAttribute('lang', 'en')
  await button(page, 'New task').click()
  const modal = page.getByRole('dialog')
  await page.locator('#title').fill('创建草稿')
  await page.locator('#recipients').fill('demo-999, demo-999')
  await button(modal, '切换到中文').click()
  await expect(page.locator('#title')).toHaveValue('创建草稿')
  await expect(page.locator('#recipients')).toHaveValue('demo-999, demo-999')
  await expect(button(modal, '创建草稿')).toBeVisible()
  await page.reload()
  await expect(page.locator('html')).toHaveAttribute('lang', 'zh-CN')
  await page.goto('/?lang=en')
  await expect(page.locator('html')).toHaveAttribute('lang', 'en')
  await button(page, '切换到中文').click()
  await page.reload()
  await expect(page.locator('html')).toHaveAttribute('lang', 'zh-CN')
})

test('English sample search, templates, help and small desktop layouts', async ({ page }) => {
  await page.goto('/?lang=en')
  await page.getByRole('searchbox').fill('first session')
  const sample = button(page, 'View Weekend photo exhibition · First session')
  await expect(sample).toBeVisible()
  await expect(page.locator('tbody tr')).toHaveCount(1)
  await translated(page.locator('.shell'))
  for (const width of [1440, 1050, 800, 390]) {
    await page.setViewportSize({ width, height: 900 })
    await fits(page)
  }
  await page.setViewportSize({ width: 1440, height: 900 })
  await sample.click()
  const modal = page.getByRole('dialog')
  await expect(modal).toContainText('Weekend photo exhibition')
  await translated(modal)
  await fits(page)
  await page.keyboard.press('Escape')
  await button(page, 'Message templates').click()
  await expect(page.locator('.templates article')).toHaveCount(6)
  await translated(page.locator('.shell'))
  await page.getByRole('searchbox').fill('registration')
  await expect(page.locator('.templates article')).toHaveCount(1)
  await button(page, 'Use template').click()
  await expect(modal).toContainText('Event date')
  await page.locator('#template-date').fill('2099-12-31')
  await expect(modal.locator('.preview')).toContainText('2099-12-31')
  await translated(modal)
  await fits(page)
  await page.keyboard.press('Escape')
  await button(page, 'Simulation rules').click()
  await expect(modal).toContainText('From draft to receipt')
  await translated(modal)
})

test('English workflow covers approvals, scheduling, simulation, receipts and the live report', async ({ page }) => {
  test.setTimeout(90_000)
  await page.goto('/?lang=en')
  const title = 'English delivery ' + Date.now()
  await button(page, 'New task').click()
  const modal = page.getByRole('dialog')
  await page.locator('#title').fill(title)
  await page.locator('#template').selectOption({ label: 'SMS · Parcel pickup reminder' })
  await button(page, 'Use sample').click()
  await expect(modal.locator('.preview')).toContainText('Your parcel')
  await translated(modal)
  await button(page, 'Create draft').click()
  const stage = page.locator('.detail-title')
  await expect(stage).toContainText('Draft')
  const actor = modal.locator('.actor-picker select')
  for (const [role, action, confirm, status] of [
    ['AUTHOR', 'Submit for review', 'Confirm submission', 'Pending review'],
    ['REVIEWER', 'Approve', 'Confirm approval', 'Final review'],
    ['VERIFIER', 'Give final approval', 'Confirm final approval', 'Ready to send'],
  ]) {
    await actor.selectOption(role)
    await button(modal, action).click()
    await translated(modal)
    const [decision] = await Promise.all([
      page.waitForResponse(response => response.url().endsWith('/actions') && response.request().method() === 'POST'),
      button(modal, confirm).click(),
    ])
    expect(decision.status()).toBe(200)
    await expect(stage).toContainText(status)
  }
  await actor.selectOption('AUTHOR')
  await button(modal, 'Schedule').click()
  const date = new Date(Date.now() + 3600000)
  await modal.locator('input[type="datetime-local"]').fill(new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16))
  await translated(modal)
  await button(modal, 'Confirm schedule').click()
  await expect(stage).toContainText('Scheduled')
  await button(modal, 'Unschedule').click()
  await button(modal, 'Confirm removal').click()
  await expect(stage).toContainText('Ready to send')
  await button(modal, 'Simulate delivery').click()
  await button(modal, 'Confirm delivery').click()
  await expect(stage).toContainText('Completed')
  await button(modal, 'Activity').click()
  await translated(modal)
  await button(modal, 'Recipients & receipts (5)').click()
  await expect(modal.locator('.receipt .badge')).toHaveText(['Delivered', 'Delivered', 'Failed', 'Blocked', 'Delivered'])
  await translated(modal)
  await fits(page)
  const id = await modal.locator('.task-id').innerText()
  const task: Task = await (await page.request.get('/api/tasks/' + id)).json()
  expect(task).toMatchObject({ title, templateId: 'arrival', status: 'COMPLETED', channel: 'SMS' })
  expect(task.content).toContain('你的包裹')
  await button(modal, 'Failed 1').click()
  const [csv] = await Promise.all([page.waitForEvent('download'), button(modal, 'Export CSV').click()])
  expect(csv.suggestedFilename()).toBe('relaydesk-' + id + '-FAILED.csv')
  expect((await readFile(await csv.path(), 'utf8')).split('\r\n')).toEqual([
    '\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,投递完成时间(UTC)',
    [id, task.version, 'SMS', 'demo-010', 'FAILED', task.updatedAt].join(','), '',
  ])
  await page.keyboard.press('Escape')
  await button(page, 'Delivery insights').click()
  await button(page, 'Filter by SMS').click()
  const report = page.locator('.delivery-insights[aria-busy="false"]')
  const entry = report.locator('.unresolved-row[data-task-id="' + id + '"]')
  await button(entry, 'View undelivered recipients for ' + title).click()
  await expect(entry).toContainText('Eligible for retry')
  await translated(entry)
  await fits(page)
  await button(entry, 'View original task ' + title).click()
  await button(modal, 'Retry failed deliveries').click()
  await button(modal, 'Create retry draft').click()
  await expect(stage).toContainText('Draft')
  await expect(modal).toContainText('Retry · ' + title)
  await translated(modal)
})

test('validation and service errors switch languages while draft fields stay unchanged', async ({ page }) => {
  await page.route('**/api/tasks', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    return route.fulfill({ status: 400, json: { message: '请选择有效的消息模板' } })
  })
  await page.goto('/?lang=en')
  await button(page, 'New task').click()
  const modal = page.getByRole('dialog')
  await page.locator('#title').fill('保留输入')
  await page.locator('#recipients').fill('demo-000')
  await expect(modal).toContainText('Invalid IDs (1)')
  await expect(button(modal, 'Create draft')).toBeDisabled()
  await page.locator('#recipients').fill('demo-013')
  await expect(modal).toContainText('All recipients will be blocked')
  await page.locator('#recipients').fill('demo-111')
  await button(modal, 'Create draft').click()
  await expect(modal).toContainText('Select a valid message template.')
  await button(modal, '切换到中文').click()
  await expect(modal).toContainText('请选择有效的消息模板')
  await expect(page.locator('#title')).toHaveValue('保留输入')
  await expect(page.locator('#recipients')).toHaveValue('demo-111')
})
