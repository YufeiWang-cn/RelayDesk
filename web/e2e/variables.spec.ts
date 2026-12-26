import { expect, test, type Page } from '@playwright/test'
import type { Task, Template } from '../src/relay'
import { actorHeaders, advanceTask, createDraft, detailActor } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })

async function openForm(page: Page, title: string) {
  await page.goto('/')
  await button(page, '新建任务').click()
  await page.locator('#title').fill(title)
  await page.locator('#recipients').fill('demo-205')
  return {
    template: page.locator('#template'),
    date: page.locator('#template-date'),
    preview: page.locator('form .preview p'),
    create: button(page, '创建草稿'),
  }
}

test('date preview follows the selected template and a date-only edit survives reload', async ({ page }) => {
  const catalog: Template[] = await (await page.request.get('/api/templates')).json()
  const event = catalog.find(t => t.id === 'event')!
  const survey = catalog.find(t => t.id === 'survey')!
  expect(event).toMatchObject({ version: 2, dateVariable: { key: 'eventDate', label: '活动日期' } })
  const title = '活动日期变更验证'
  const { template, date, preview, create } = await openForm(page, title)
  await template.selectOption('survey')
  await expect(date).toHaveAccessibleName(/调研截止日期/)
  await expect(create).toBeDisabled()
  await date.fill('2000-02-29')
  await expect(create).toBeDisabled()
  await date.fill('2099-12-31')
  await expect(preview).toHaveText(survey.content + '调研截止日期：2099-12-31。')
  await expect(create).toBeEnabled()

  await template.selectOption('event')
  await expect(date).toHaveAccessibleName(/活动日期/)
  await expect(date).toHaveValue('')
  await expect(preview).not.toContainText('2099-12-31')
  await expect(create).toBeDisabled()
  const eventDate = '2096-02-29'
  await date.fill(eventDate)
  const content = event.content + '活动日期：' + eventDate + '。'
  await expect(preview).toHaveText(content)
  const [created] = await Promise.all([
    page.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/api/tasks')),
    create.click(),
  ])
  expect(created.status()).toBe(201)
  const data = { title, templateId: 'event', recipients: ['demo-205'], variables: { eventDate } }
  expect(created.request().postDataJSON()).toEqual(data)
  const draft: Task = await created.json()
  expect(draft).toMatchObject({ templateVersion: 2, content, variables: { eventDate } })
  await expect(page.locator('.detail .preview p')).toHaveText(content)

  await button(page, '编辑草稿').click()
  await expect(date).toHaveValue(eventDate)
  await template.selectOption('survey')
  await expect(date).toHaveValue('')
  await template.selectOption('event')
  await expect(date).toHaveValue(eventDate)
  const newDate = '2099-01-15'
  const newContent = event.content + '活动日期：' + newDate + '。'
  await date.fill(newDate)
  await expect(preview).toHaveText(newContent)
  const [edited] = await Promise.all([
    page.waitForResponse('**/api/tasks/' + draft.id + '/edit'),
    button(page, '保存修改').click(),
  ])
  expect(edited.status()).toBe(200)
  expect(edited.request().postDataJSON()).toEqual({ ...data, version: draft.version, variables: { eventDate: newDate } })
  await expect(page.locator('.detail .preview p')).toHaveText(newContent)
  await page.reload()
  await page.getByRole('searchbox').fill(draft.id)
  await button(page, '查看 ' + title).click()
  await expect(page.locator('.detail .preview p')).toHaveText(newContent)
  await expect(page.locator('.timeline li')).toHaveCount(2)
  await button(page, '编辑草稿').click()
  await expect(date).toHaveValue(newDate)
})

test('switching to a static template discards the date and sends no variables', async ({ page }) => {
  const { template, date, preview, create } = await openForm(page, '静态模板验证')
  await template.selectOption('survey')
  await date.fill('2099-12-31')
  await template.selectOption('arrival')
  await expect(date).toHaveCount(0)
  await expect(preview).not.toContainText('2099-12-31')
  const [created] = await Promise.all([
    page.waitForResponse(r => r.request().method() === 'POST' && r.url().endsWith('/api/tasks')),
    create.click(),
  ])
  expect(created.status()).toBe(201)
  expect(created.request().postDataJSON()).not.toHaveProperty('variables')
  const draft: Task = await created.json()
  expect(draft).toMatchObject({ templateId: 'arrival', templateVersion: 1 })
  expect(draft.variables).toEqual({})
  await expect(page.locator('.detail .preview p')).toHaveText(draft.content)
  expect(draft.content).not.toContain('2099-12-31')
})

test('both review stages can inspect added, removed and reordered recipients', async ({ page, request }) => {
  const draft = await createDraft(request, 'revision-recipient-diff', {
    title: '修订名单对比', templateId: 'arrival', recipients: ['demo-111', 'demo-013', 'demo-222', 'demo-333'],
  })
  const pending = await advanceTask(request, draft, 'SUBMIT')
  const rejected = await request.post('/api/tasks/' + pending.id + '/actions', {
    headers: actorHeaders('REVIEWER'),
    data: { action: 'REJECT', version: pending.version, note: '请更新名单并核对收件人顺序' },
  })
  expect(rejected.status()).toBe(200)
  await page.goto('/')
  await page.getByRole('searchbox').fill(draft.id)
  await button(page, '查看 ' + draft.title).click()
  await button(page, '修订草稿').click()
  await button(page, '创建修订草稿').click()
  await button(page, '编辑草稿').click()
  await page.locator('#recipients').fill('demo-222, demo-044, demo-111, demo-555, demo-044')
  await button(page, '保存修改').click()
  await button(page, '提交初审').click()
  await button(page, '确认提交初审').click()
  await expect(page.locator('.detail-title')).toContainText('待初审')

  for (const [actor, action, stage] of [
    ['REVIEWER', '初审通过', '待复核'],
    ['VERIFIER', '复核通过', '待发送'],
  ] as const) {
    await detailActor(page).selectOption(actor)
    await button(page, '修订对比').click()
    const comparison = page.locator('.revision-comparison')
    const added = comparison.locator('.added-recipients')
    const removed = comparison.locator('.removed-recipients')
    await expect(added).toContainText('demo-044')
    await expect(added).toContainText('demo-555')
    await expect(added).not.toContainText(/demo-(013|333|111|222)/)
    await expect(removed).toContainText('demo-013')
    await expect(removed).toContainText('demo-333')
    await expect(removed).not.toContainText(/demo-(044|555|111|222)/)
    await expect(comparison.locator('.recipient-order')).toContainText('顺序已调整')
    await button(page, action).click()
    await button(page, '确认' + action).click()
    await expect(page.locator('.detail-title')).toContainText(stage)
  }
  const id = await page.locator('dialog .task-id').innerText()
  const approved: Task = await (await request.get('/api/tasks/' + id)).json()
  expect(approved.receipts.map(r => r.recipient)).toEqual(['demo-222', 'demo-044', 'demo-111', 'demo-555'])
  expect(await (await request.get('/api/tasks/' + draft.id)).json()).toEqual(await rejected.json())
})
