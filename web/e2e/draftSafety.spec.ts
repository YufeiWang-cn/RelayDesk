import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import type { Task } from '../src/relay'
import { createDraft } from './actors'

test('invisible task and group names are rejected before any write request', async ({ page }) => {
  const writes: string[] = []
  await page.route('**/api/**', route => {
    const request = route.request()
    if (request.method() === 'GET') return route.continue()
    writes.push(request.method() + ' ' + new URL(request.url()).pathname)
    return route.abort('failed')
  })
  await page.goto('/')
  const form = page.getByRole('dialog', { name: '新建任务' })
  for (const name of ['\u200B\u2060', '\u3164']) {
    await page.getByRole('button', { name: '新建任务', exact: true }).click()
    await form.locator('#title').fill(name)
    await form.locator('#recipients').fill('demo-001')
    await form.getByRole('button', { name: '创建草稿', exact: true }).click()
    await expect(form.getByRole('alert')).toContainText('可见')
    expect(writes).toEqual([])

    await form.locator('#title').fill('分组名称校验')
    await form.getByRole('button', { name: '常用分组', exact: true }).click()
    await form.locator('#group-name').fill(name)
    await form.getByRole('button', { name: '保存分组', exact: true }).click()
    await expect(form.locator('#group-tools [role=alert]')).toContainText('可见')
    await form.getByRole('button', { name: '取消', exact: true }).click()
    await expect(form).toHaveCount(0)
    expect(writes).toEqual([])
  }
})

test('an unconfirmed edit keeps its input and blocks submission until the saved draft is verified', async ({ page }) => {
  const draft = await createDraft(page.request, randomUUID(), {
    title: '编辑响应丢失核对', templateId: 'arrival', recipients: ['demo-001'],
  })
  const path = '/api/tasks/' + draft.id
  await page.goto('/')
  await page.getByRole('searchbox').fill(draft.id)
  const open = page.getByRole('button', { name: '查看 ' + draft.title, exact: true })
  const detail = page.getByRole('dialog', { name: '任务详情' })
  const form = page.getByRole('dialog', { name: '编辑草稿' })
  await open.click()
  await detail.getByRole('button', { name: '编辑草稿', exact: true }).click()
  const recipients = form.locator('#recipients')
  await expect(recipients).toHaveValue('demo-001')
  await recipients.fill('demo-002')

  let edits = 0
  let failedReads = 0
  await page.route('**' + path + '/edit', async route => {
    edits++
    expect(route.request().postDataJSON().recipients).toEqual(['demo-002'])
    // Commit the change on the real server, then discard the response seen by the browser.
    const response = await route.fetch()
    expect(response.status()).toBe(200)
    await route.abort('failed')
  })
  const collection = /\/api\/tasks(?:\?.*)?$/
  await page.route(collection, route => {
    if (route.request().method() !== 'GET') return route.continue()
    failedReads++
    return route.abort('failed')
  })

  const save = form.getByRole('button', { name: '保存修改', exact: true })
  await save.click()
  await expect(form.getByRole('button', { name: '重试刷新', exact: true })).toBeEnabled()
  await expect(recipients).toHaveValue('demo-002')
  await expect(save).toBeDisabled()
  expect(failedReads).toBeGreaterThan(0)

  const submit = detail.getByRole('button', { name: '提交初审', exact: true })
  const refresh = detail.getByRole('button', { name: '重试刷新', exact: true })
  async function expectLocked() {
    await expect(detail.locator('.detail-title .badge')).toHaveText('待核对')
    await expect(submit.and(detail.locator('button:enabled'))).toHaveCount(0)
    await expect(refresh).toBeEnabled()
  }

  await page.keyboard.press('Escape')
  await expectLocked()
  await page.keyboard.press('Escape')
  await expect(detail).toHaveCount(0)
  await open.click()
  await expectLocked()
  await page.unroute(collection)

  const [response] = await Promise.all([
    page.waitForResponse(r => r.request().method() === 'GET' && new URL(r.url()).pathname === path),
    refresh.click(),
  ])
  expect(response.status()).toBe(200)
  const saved: Task = await response.json()
  expect(saved.version).toBe(draft.version + 1)
  expect(saved.events.map(event => event.action)).toEqual(['CREATE', 'EDIT'])
  expect(saved.receipts.map(receipt => receipt.recipient)).toEqual(['demo-002'])
  await expect(detail.locator('.detail-title .badge')).toHaveText('草稿')
  await expect(refresh).toHaveCount(0)
  await expect(submit).toBeEnabled()
  await detail.getByRole('button', { name: '收件人与回执（1）' }).click()
  await expect(detail.locator('.receipt code')).toHaveText(['demo-002'])
  expect(edits).toBe(1)
})
