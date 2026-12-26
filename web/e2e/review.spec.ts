import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })

async function openPending(page: Page, key: string) {
  const title = '审批操作验证 ' + key
  const created = await page.request.post('/api/tasks', {
    headers: { 'Idempotency-Key': key },
    data: { title, templateId: 'arrival', recipients: ['demo-001', 'demo-013'] },
  })
  expect(created.status()).toBe(201)
  const draft: Task = await created.json()
  const path = '/api/tasks/' + draft.id
  const submitted = await page.request.post(path + '/actions', { data: { action: 'SUBMIT', version: draft.version } })
  expect(submitted.status()).toBe(200)
  await page.goto('/')
  await page.getByRole('searchbox').fill(title)
  await button(page, '查看 ' + title).click()
  const sent: string[] = []
  page.on('request', request => {
    if (request.url().endsWith(path + '/actions')) sent.push(request.postDataJSON().action)
  })
  return { sent, read: async (): Promise<Task> => (await page.request.get(path)).json() }
}

test('a second click after saving a draft cannot submit it for review', async ({ page }) => {
  const title = '保存后继续编辑'
  const created = await page.request.post('/api/tasks', {
    headers: { 'Idempotency-Key': 'edit-double-click' },
    data: { title, templateId: 'arrival', recipients: ['demo-005'] },
  })
  expect(created.status()).toBe(201)
  const draft: Task = await created.json()
  await page.goto('/')
  await page.getByRole('searchbox').fill(title)
  await button(page, '查看 ' + title).click()
  await button(page, '编辑草稿').click()
  await page.locator('#title').fill(title + '（新版）')
  await button(page, '保存修改').dblclick({ delay: 125 })
  await expect(page.locator('.detail-title')).toContainText('草稿')
  if (await button(page, '确认提交初审').isVisible()) await button(page, '返回').click()
  await expect(button(page, '编辑草稿')).toBeEnabled()
  await button(page, '提交初审').dblclick({ delay: 100 })
  await expect(button(page, '确认提交初审')).toBeVisible()
  const saved: Task = await (await page.request.get('/api/tasks/' + draft.id)).json()
  expect(saved.status).toBe('DRAFT')
  expect(saved.events.map(event => event.action)).toEqual(['CREATE', 'EDIT'])
  await button(page, '确认提交初审').click()
  await expect(page.locator('.detail-title')).toContainText('待初审')
})

test('repeated clicks cannot approve both stages or confirm a send in one gesture', async ({ page }) => {
  const { sent, read } = await openPending(page, 'review-repeat')
  for (const [label, action, status] of [
    ['初审通过', 'APPROVE', '待复核'],
    ['复核通过', 'CONFIRM', '待发送'],
    ['模拟发送', 'DISPATCH', '已完成'],
  ]) {
    const trigger = button(page, label)
    await trigger.dblclick({ delay: 100 })
    const accept = button(page, '确认' + label)
    await expect(accept).toBeVisible()
    await expect(trigger).toBeDisabled()
    expect(sent).not.toContain(action)
    const start = (await trigger.boundingBox())!
    const end = (await accept.boundingBox())!
    expect(end.y + end.height).toBeLessThanOrEqual(start.y)
    await accept.dblclick({ delay: 100 })
    await expect(page.locator('.detail-title')).toContainText(status)
    expect(sent.filter(item => item === action)).toHaveLength(1)
    expect((await read()).events.at(-1)?.action).toBe(action)
  }
  expect(sent).toEqual(['APPROVE', 'CONFIRM', 'DISPATCH'])
})

test('keyboard repeat and backing out keep approval pending until explicit confirmation', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  const { sent, read } = await openPending(page, 'review-keyboard')
  const trigger = button(page, '初审通过')
  await trigger.focus()
  await page.keyboard.down('Enter')
  await expect(button(page, '返回')).toBeFocused()
  await page.keyboard.down('Enter')
  await page.keyboard.up('Enter')
  await expect(button(page, '返回')).toBeFocused()
  await page.keyboard.press('Enter')
  await expect(trigger).toBeFocused()
  expect((await read()).status).toBe('PENDING')
  expect(sent).toEqual([])
  await page.keyboard.press('Space')
  await expect(button(page, '返回')).toBeFocused()
  await page.keyboard.press('Tab')
  await expect(button(page, '确认初审通过')).toBeFocused()
  await page.keyboard.press('Enter')
  await expect(page.locator('.detail-title')).toContainText('待复核')
  await expect(page.getByRole('dialog').getByRole('status')).toBeFocused()
  await page.keyboard.press('Enter')
  expect((await read()).status).toBe('REVIEW')
  expect(sent).toEqual(['APPROVE'])
})

test.describe('touch input', () => {
  test.use({ hasTouch: true, viewport: { width: 360, height: 800 } })

  test('tapping the same point again cannot accept a newly opened decision', async ({ page }) => {
    const { sent, read } = await openPending(page, 'review-touch')
    const trigger = button(page, '初审通过')
    await trigger.tap()
    const accept = button(page, '确认初审通过')
    await expect(accept).toBeVisible()
    const box = (await trigger.boundingBox())!
    await page.touchscreen.tap(box.x + box.width / 2, box.y + box.height / 2)
    await expect(accept).toBeVisible()
    expect(sent).toEqual([])
    expect((await read()).status).toBe('PENDING')
    await accept.tap()
    await expect(page.locator('.detail-title')).toContainText('待复核')
    expect(sent).toEqual(['APPROVE'])
  })
})
