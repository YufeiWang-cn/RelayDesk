import { randomUUID } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { advanceTask, createDraft, detailActor } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const stage = (page: Page) => page.locator('.detail-title .badge')

function draft(page: Page, title: string) {
  return createDraft(page.request, randomUUID(), { title, templateId: 'arrival', recipients: ['demo-001'] })
}

async function open(page: Page, task: Task) {
  await page.goto('/')
  await page.getByRole('searchbox').fill(task.id)
  await button(page, '查看 ' + task.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(task.id)
}

async function confirm(page: Page, action: string) {
  await button(page, action).click()
  await button(page, '确认' + action).click()
}

test('a withdrawal in another tab updates the open schedule well before its due time', async ({ page, context }) => {
  const task = await advanceTask(page.request, await draft(page, '跨页及时撤销'), 'SUBMIT', 'APPROVE', 'CONFIRM')
  await open(page, task)
  await button(page, '定时发送').click()
  await page.locator('#schedule-at').fill('2099-01-02T09:00')
  await button(page, '确认定时发送').click()
  await expect(stage(page)).toHaveText('已排期')
  await expect(page.locator('.notice.success')).toContainText('已排期')

  const requests: string[] = []
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/tasks')) requests.push(request.method())
  })
  const other = await context.newPage()
  await open(other, task)
  await confirm(other, '撤销定时')
  await expect(stage(other)).toHaveText('待发送')
  await page.bringToFront()

  // The due-time poll cannot discover this change for decades. No manual refresh or clock advance.
  await expect(stage(page)).toHaveText('待发送')
  await expect(page.locator('.schedule-info')).toHaveCount(0)
  await expect(page.locator('.notice.success')).toHaveCount(0)
  await expect(button(page, '模拟发送')).toBeEnabled()
  expect(requests).toContain('GET')
  expect(requests.filter(method => method !== 'GET')).toEqual([])
})

test('a remote draft edit warns the editor without replacing input or silently advancing its version', async ({ page, context }) => {
  const task = await draft(page, '跨页编辑保护')
  const path = '/api/tasks/' + task.id
  await open(page, task)
  await button(page, '编辑草稿').click()
  await page.locator('#title').fill('本页未保存标题')
  await page.locator('#recipients').fill('demo-002')

  const other = await context.newPage()
  await open(other, task)
  await button(other, '编辑草稿').click()
  await other.locator('#title').fill('另页已保存标题')
  await other.locator('#recipients').fill('demo-003')
  await button(other, '保存修改').click()
  await expect(other.locator('.detail-title h2')).toHaveText('另页已保存标题')
  await page.bringToFront()
  await expect(page.locator('dialog[open] .external-update')).toBeVisible()
  await expect(page.locator('#title')).toHaveValue('本页未保存标题')
  await expect(page.locator('#recipients')).toHaveValue('demo-002')

  const save = button(page, '保存修改')
  const [conflict] = await Promise.all([
    page.waitForResponse(response => new URL(response.url()).pathname === path + '/edit'),
    save.click(),
  ])
  expect(conflict.request().postDataJSON().version).toBe(task.version)
  expect(conflict.status()).toBe(409)
  await expect(page.getByRole('alert')).toContainText('本次输入已保留')
  await expect(save).toBeDisabled()
  await expect(page.locator('#title')).toHaveValue('本页未保存标题')
  await expect(page.locator('#recipients')).toHaveValue('demo-002')
  await button(page, '返回核对最新任务').click()
  await expect(page.locator('.detail-title h2')).toHaveText('另页已保存标题')
  const saved: Task = await (await page.request.get(path)).json()
  expect(saved).toMatchObject({ title: '另页已保存标题', version: task.version + 1 })
  expect(saved.receipts.map(row => row.recipient)).toEqual(['demo-003'])
})

test('a lost edit announces the verified version to a second tab without replaying the write', async ({ page, context }) => {
  const task = await draft(page, '跨页核对丢包修改')
  const other = await context.newPage()
  await open(other, task)
  await button(other, '收件人与回执（1）').click()
  await open(page, task)
  let writes = 0
  await page.route('**/api/tasks/' + task.id + '/edit', async route => {
    writes++
    const saved = await route.fetch()
    expect(saved.status()).toBe(200)
    await route.abort('failed')
  })
  await button(page, '编辑草稿').click()
  await page.locator('#recipients').fill('demo-004')
  await button(page, '保存修改').click()
  await button(page, '返回核对最新任务').click()
  await other.bringToFront()
  await expect(other.locator('.receipt code')).toHaveText('demo-004')
  await button(other, '提交初审').click()
  await expect(other.locator('.submit-list')).toHaveText('demo-004')
  expect(writes).toBe(1)
  const current: Task = await (await page.request.get('/api/tasks/' + task.id)).json()
  expect(current.events.map(e => e.action)).toEqual(['CREATE', 'EDIT'])
})

test('an approval in another tab preserves the open rejection and the local identity', async ({ page, context }) => {
  const task = await advanceTask(page.request, await draft(page, '跨页审核意见保护'), 'SUBMIT')
  await open(page, task)
  await detailActor(page).selectOption('REVIEWER')
  await button(page, '驳回').click()
  await page.locator('#reason').fill('请核对虚拟收件人')

  const other = await context.newPage()
  await open(other, task)
  await detailActor(other).selectOption('ADMIN')
  await confirm(other, '初审通过')
  await expect(stage(other)).toHaveText('待复核')
  await page.bringToFront()
  await expect(page.locator('dialog[open] .external-update')).toBeVisible()
  await expect(detailActor(page)).toHaveValue('REVIEWER')
  await expect(page.locator('#reason')).toHaveValue('请核对虚拟收件人')
  await expect(stage(page)).toHaveText('待初审')
  await button(page, '返回').click()
  await expect(stage(page)).toHaveText('待复核')
  await expect(page.locator('dialog[open] .external-update')).toHaveCount(0)
  await expect(page.locator('.timeline .event-actor').last()).toHaveText('管理员')
  await expect(detailActor(page)).toHaveValue('REVIEWER')
})
