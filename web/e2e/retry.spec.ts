import { expect, test } from '@playwright/test'

test('retry after a lost response reuses the saved draft and request key', async ({ page }) => {
  const keys: string[] = []
  await page.route('**/api/tasks', async route => {
    if (route.request().method() !== 'POST') return route.continue()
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
