import { expect, test, type Page } from '@playwright/test'
import { topActor } from './actors'

test('retry after a lost response reuses the saved draft and request key', async ({ page }) => {
  const keys: string[] = []
  await page.route('**/api/tasks', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    expect(route.request().headers()['x-relay-actor']).toBe('AUTHOR')
    keys.push(route.request().headers()['idempotency-key'])
    const response = await route.fetch()
    if (keys.length === 1) {
      expect(response.status()).toBe(201)
      // The service committed the row, but the client never received its response.
      return route.abort('failed')
    }
    expect(response.status()).toBe(200)
    return route.fulfill({ response })
  })

  await page.goto('/')
  await page.getByRole('button', { name: '新建任务' }).click()
  await page.locator('#title').fill('模拟响应丢失')
  await page.getByText('填入示例').click()
  const create = page.getByRole('button', { name: '创建草稿' })
  await create.click()
  await expect(page.getByRole('alert')).toContainText('重试')
  await create.click()
  await expect(page.getByRole('dialog', { name: '任务详情' })).toBeVisible()
  expect(keys).toHaveLength(2)
  expect(keys[0]).toBeTruthy()
  expect(keys[0]).toEqual(keys[1])
  await page.reload()
  await page.getByRole('searchbox').fill('模拟响应丢失')
  await expect(page.locator('tbody tr')).toHaveCount(1)
})

async function submitDraft(page: Page, title: string) {
  await page.getByRole('button', { name: '新建任务', exact: true }).click()
  await page.locator('#title').fill(title)
  await page.locator('#recipients').fill('demo-317, demo-318')
  await page.getByRole('button', { name: '创建草稿', exact: true }).click()
}

async function loseFirstCreate(page: Page) {
  const attempts: { actor: string, key: string, id: string, status: number }[] = []
  await page.route('**/api/tasks', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    const headers = route.request().headers()
    const response = await route.fetch()
    attempts.push({
      actor: headers['x-relay-actor'], key: headers['idempotency-key'],
      id: (await response.json()).id, status: response.status(),
    })
    if (attempts.length === 1) return route.abort('failed')
    return route.fulfill({ response })
  })
  return attempts
}

test('a pending create belongs to the identity that lost the response', async ({ page }) => {
  const attempts = await loseFirstCreate(page)
  const title = '同内容不同创建人'
  const detail = page.getByRole('dialog', { name: '任务详情' })
  await page.goto('/')
  await submitDraft(page, title)
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  await page.getByRole('button', { name: '取消', exact: true }).click()

  await topActor(page).selectOption('ADMIN')
  await submitDraft(page, title)
  await expect(detail).toBeVisible()
  await expect(detail.locator('.event-actor')).toHaveText('管理员')
  expect(attempts[1].key).not.toBe(attempts[0].key)
  expect(attempts[1].id).not.toBe(attempts[0].id)
  await page.keyboard.press('Escape')
  await expect(detail).toBeHidden()

  await topActor(page).selectOption('AUTHOR')
  await submitDraft(page, title)
  await expect(detail.locator('.task-id')).toHaveText(attempts[0].id)
  await expect(detail.locator('.event-actor')).toHaveText('创建人')
  expect(attempts.map(a => a.actor)).toEqual(['AUTHOR', 'ADMIN', 'AUTHOR'])
  expect(attempts.map(a => a.status)).toEqual([201, 201, 200])
  expect(attempts[2].key).toBe(attempts[0].key)
})

test('a lost create survives closing and reloading, without deduplicating new requests', async ({ page }) => {
  const attempts = await loseFirstCreate(page)
  const title = '跨刷新丢包验证'
  const detail = page.getByRole('dialog', { name: '任务详情' })
  const storage = () => page.evaluate(() => JSON.stringify(sessionStorage))
  await page.goto('/')
  await submitDraft(page, title)
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  const pending = await storage()
  expect(pending).toContain(attempts[0].key)
  expect(pending).not.toContain(title)
  expect(pending).not.toContain('demo-317')
  await page.getByRole('button', { name: '取消', exact: true }).click()

  // An unrelated successful create must not consume the pending request.
  await submitDraft(page, '独立的草稿')
  await expect(detail).toBeVisible()
  expect(attempts[1].key).not.toBe(attempts[0].key)
  await page.reload()
  await submitDraft(page, title)
  await expect(detail.locator('.task-id')).toHaveText(attempts[0].id)
  expect(attempts[2].key).toBe(attempts[0].key)
  expect(await storage()).not.toContain(attempts[0].key)
  await page.keyboard.press('Escape')
  await expect(detail).toBeHidden()

  // After acknowledgment the same payload starts a genuinely new draft.
  await submitDraft(page, title)
  await expect(detail).toBeVisible()
  expect(attempts.map(a => a.status)).toEqual([201, 201, 200, 201])
  expect(attempts[3].key).not.toBe(attempts[0].key)
  expect(attempts[3].id).not.toBe(attempts[0].id)
  await page.reload()
  await page.getByRole('searchbox').fill(title)
  await expect(page.locator('tbody tr')).toHaveCount(2)
})

test('the tab can retry after closing the form when session storage is denied', async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(window, 'sessionStorage', {
      get() { throw new DOMException('Storage disabled', 'SecurityError') },
    })
  })
  const keys: string[] = []
  await page.route('**/api/tasks', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    keys.push(route.request().headers()['idempotency-key'])
    const response = await route.fetch()
    if (keys.length === 1) return route.abort('failed')
    expect(response.status()).toBe(200)
    return route.fulfill({ response })
  })
  await page.goto('/')
  await submitDraft(page, '禁用会话存储')
  await expect(page.getByRole('alert')).toContainText('请勿刷新')
  await page.getByRole('button', { name: '取消', exact: true }).click()
  await submitDraft(page, '禁用会话存储')
  await expect(page.getByRole('dialog', { name: '任务详情' })).toBeVisible()
  expect(keys).toHaveLength(2)
  expect(keys[1]).toBe(keys[0])
})
