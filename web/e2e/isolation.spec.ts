import { expect, test } from '@playwright/test'

test('a quarantined task is visible as a warning until a successful recheck', async ({ page }) => {
  let damaged = true
  let diagnostics = 0
  await page.route('**/api/tasks', async route => {
    const response = await page.request.get('/api/tasks')
    const rows = await response.json()
    await route.fulfill({ response, headers: { ...response.headers(), 'x-relay-isolated-count': damaged ? '1' : '0' },
      json: damaged ? rows.filter((t: { id: string }) => t.id !== 'RD-1006') : rows })
  })
  await page.route('**/api/task-diagnostics', route => {
    diagnostics++
    return route.fulfill({ json: { isolatedCount: 1, items: [{ id: 'RD-1006', code: 'UNREADABLE_SNAPSHOT' }] } })
  })
  await page.goto('/')
  const warning = page.getByRole('region', { name: '任务数据检查' })
  await expect(warning).toContainText('已隔离 1 条异常记录')
  await page.getByRole('searchbox').fill('RD-1005')
  await expect(page.locator('tbody tr')).toHaveCount(1)
  await page.getByRole('button', { name: '投递分析', exact: true }).click()
  await expect(warning).toContainText('统计可能不完整')
  await warning.locator('summary').click()
  await expect(warning.locator('li')).toContainText('RD-1006')
  await expect(warning.locator('li')).toContainText('无法读取')
  damaged = false
  await warning.getByRole('button', { name: '重新检查' }).click()
  await expect(warning).toHaveCount(0)
  await page.getByRole('button', { name: '群发任务', exact: true }).click()
  await page.getByRole('searchbox').fill('RD-1006')
  await expect(page.locator('tbody tr')).toHaveCount(1)
  expect(diagnostics).toBe(1)
})

test('conflicting retry receipts name both originals for reconciliation', async ({ page }) => {
  await page.route('**/api/tasks', async route => {
    const response = await page.request.get('/api/tasks')
    await route.fulfill({ response, headers: { ...response.headers(), 'x-relay-isolated-count': '1' } })
  })
  await page.route('**/api/task-diagnostics', route => route.fulfill({ json: {
    isolatedCount: 1, items: [{ id: 'retry', code: 'RETRY_HISTORY_CONFLICT', relatedIds: ['RD-1004', 'RD-1005'] }],
  } }))
  await page.goto('/')
  const warning = page.getByRole('region', { name: '任务数据检查' })
  await warning.locator('summary').click()
  await expect(warning.locator('li')).toContainText('核对首发编号 RD-1004、RD-1005')
})
