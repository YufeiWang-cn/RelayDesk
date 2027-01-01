import { randomUUID } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import { actorHeaders, advanceTask, createDraft } from './actors'
import type { Task } from '../src/relay'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })

for (const intent of ['edit', 'close'] as const) {
  test('a late family response cannot replace a newer user decision · ' + intent, async ({ page, request }) => {
    const draft = await createDraft(request, randomUUID(), {
      title: '旧版本加载中' + intent, templateId: 'arrival', recipients: ['demo-005'],
    })
    const task = await advanceTask(request, draft, 'SUBMIT')
    const rejected = await request.post('/api/tasks/' + task.id + '/actions', {
      headers: actorHeaders('REVIEWER'), data: { action: 'REJECT', version: task.version, note: '请核对' },
    })
    expect(rejected.ok()).toBe(true)
    const result = await request.post('/api/tasks/' + task.id + '/revision', {
      headers: actorHeaders('AUTHOR'), data: { version: (await rejected.json()).version },
    })
    expect(result.status()).toBe(201)
    const revision: Task = await result.json()
    await page.goto('/')
    await page.getByRole('searchbox').fill(revision.id)
    await button(page, '查看 ' + revision.title).click()
    let release!: () => void
    const gate = new Promise<void>(resolve => { release = resolve })
    const path = '**/api/tasks/' + task.id + '/family'
    await page.route(path, async route => {
      const response = await route.fetch()
      await gate
      await route.fulfill({ response })
    })
    const started = page.waitForRequest(path)
    await button(page, '查看上一版').click()
    await started
    if (intent === 'edit') {
      await button(page, '编辑草稿').click()
      await page.locator('#title').fill('保留输入')
    } else await page.keyboard.press('Escape')
    const finished = page.waitForResponse(path)
    release()
    await (await finished).finished()
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    if (intent === 'edit') await expect(page.locator('#title')).toHaveValue('保留输入')
    else await expect(page.locator('dialog[open]')).toHaveCount(0)
  })
}

test('failed search keeps the active filter and hides results from another query', async ({ page }) => {
  await page.goto('/')
  const search = page.getByRole('searchbox')
  await search.fill('RD-1006')
  await expect(page.locator('tbody .task-title small')).toHaveText(['RD-1006'])
  await page.route('**/api/tasks?q=RD-1005', route => route.abort('failed'), { times: 1 })
  await search.fill('RD-1005')
  await expect(page.getByRole('alert')).toContainText('无法连接')
  await expect(page.locator('tbody tr')).toHaveCount(0)
  await expect(search).toHaveValue('RD-1005')
  await button(page, '重试').click()
  await expect(page.locator('tbody .task-title small')).toHaveText(['RD-1005'])
})

test('crossing midnight refreshes retry eligibility without a task write', async ({ page }) => {
  await page.clock.install({ time: new Date('2099-12-30T23:58:00Z') })
  await page.clock.pauseAt(new Date('2099-12-30T23:59:59Z'))
  let reads = 0
  await page.route('**/api/delivery-report', async route => {
    const response = await route.fetch()
    const result = await response.json()
    const row = result.unresolved.find((entry: { task: Task }) => entry.task.id === 'RD-1006')
    row.followUp = ++reads === 1 ? '可申请重试' : '正文已过期'
    row.followUpCode = reads === 1 ? 'CAN_RETRY' : 'CONTENT_EXPIRED'
    await route.fulfill({ response, json: result })
  })
  await page.goto('/')
  await button(page, '投递分析').click()
  await button(page, '查看未送达名单 自提点到站通知').click()
  await expect(page.locator('.remaining-members')).toContainText('可申请重试')
  await page.clock.runFor(1001)
  await expect(page.locator('.remaining-members')).toContainText('正文已过期')
  expect(reads).toBe(2)
})
