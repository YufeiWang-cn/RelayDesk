import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { actorHeaders, advanceTask, createDraft, detailActor } from './actors'
import type { Task } from '../src/relay'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
async function open(page: Page, task: Task) {
  await page.goto('/')
  await page.getByRole('searchbox').fill(task.id)
  await button(page, '查看 ' + task.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(task.id)
}

async function change(request: APIRequestContext, task: Task, endpoint: string, extra: object = {}, reviewer = false) {
  const result = await request.post('/api/tasks/' + task.id + '/' + endpoint, {
    headers: actorHeaders(reviewer ? 'REVIEWER' : 'AUTHOR'), data: { version: task.version, ...extra },
  })
  expect(result.ok()).toBe(true)
  return await result.json() as Task
}

async function origin(request: APIRequestContext, revision = false) {
  const draft = await createDraft(request, randomUUID(), {
    title: '跨页申请' + randomUUID().slice(0, 7), templateId: 'arrival', recipients: ['demo-010'],
  })
  const pending = await advanceTask(request, draft, 'SUBMIT')
  if (revision) return change(request, pending, 'actions', { action: 'REJECT', note: '调整内容' }, true)
  return advanceTask(request, pending, 'APPROVE', 'CONFIRM', 'DISPATCH')
}

for (const revision of [false, true]) {
  const kind = revision ? '修订' : '重试'
  test('a replay opens the latest generation with history · ' + kind, async ({ request, page }) => {
    const source = await origin(request, revision)
    await open(page, source)
    await button(page, revision ? '修订草稿' : '重试失败项').click()
    const endpoint = revision ? 'revision' : 'retry-draft'
    const first = await change(request, source, endpoint)
    const cancelled = await change(request, first, 'actions', { action: 'CANCEL' })
    const next = await change(request, cancelled, 'reapply', { generation: cancelled.generation })
    const response = page.waitForResponse('**/api/tasks/' + source.id + '/' + endpoint)
    await button(page, '创建' + kind + '草稿').click()
    expect((await response).status()).toBe(200)
    await expect(page.locator('dialog .task-id')).toHaveText(next.id)
    await expect(page.locator('.attempt-generation')).toContainText('第 2 次申请')
    await button(page, '上一次申请').click()
    await expect(page.locator('dialog .task-id')).toHaveText(first.id)
    await expect(button(page, '重新申请')).toHaveCount(0)
    await button(page, '下一次申请').click()
    await expect(page.locator('dialog .task-id')).toHaveText(next.id)
  })
}

test('new attempts invalidate the original in another tab without overwriting a confirmation', async ({ request, page, context }) => {
  const source = await origin(request)
  const other = await context.newPage()
  await open(page, source)
  await button(page, '重试失败项').click()
  await open(other, source)
  await button(other, '重试失败项').click()
  await button(other, '创建重试草稿').click()
  await button(other, '取消任务').click()
  await button(other, '确认取消任务').click()
  await button(other, '重新申请').click()
  await button(other, '确认重新申请').click()
  await expect(other.locator('.attempt-generation')).toContainText('第 2 次申请')
  const id = await other.locator('dialog .task-id').innerText()
  await page.bringToFront()
  await expect(page.locator('dialog .external-update')).toBeVisible()
  await expect(button(page, '创建重试草稿')).toBeVisible()
  await button(page, '返回').click()
  await button(page, '查看重试任务').click()
  await expect(page.locator('dialog .task-id')).toHaveText(id)
})

for (const revision of [false, true]) {
  test('review protects the note and can retry a failed link in the dialog · ' + revision, async ({ request, page }) => {
    const source = await origin(request, revision)
    const application = await change(request, source, revision ? 'revision' : 'retry-draft')
    const pending = await advanceTask(request, application, 'SUBMIT')
    await open(page, pending)
    await detailActor(page).selectOption('REVIEWER')
    await button(page, '驳回').click()
    await page.locator('#reason').fill('请核对收件人')
    const link = button(page, revision ? '查看上一版' : '查看原任务')
    await expect(link).toBeDisabled()
    await expect(page.locator('#reason')).toHaveValue('请核对收件人')
    await button(page, '返回').click()
    await page.route('**/api/tasks/' + source.id + '/family', route => route.abort('failed'), { times: 1 })
    await link.click()
    await expect(page.locator('dialog [role=alert]')).toContainText('无法打开关联任务')
    await button(page, '重试打开关联任务').click()
    await expect(page.locator('dialog .task-id')).toHaveText(source.id)
    await expect(page.locator('dialog [role=alert]')).toHaveCount(0)
  })
}
