import { expect, test } from '@playwright/test'
import { readFile } from 'node:fs/promises'

test('export follows the visible receipt filter and keeps the original task unchanged', async ({ page, request }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  const before = await (await request.get('/api/tasks/RD-1006')).json()
  await page.goto('/')
  await page.getByRole('searchbox').fill('RD-1006')
  await page.getByRole('button', { name: '查看 自提点到站通知' }).click()
  const download = page.getByRole('button', { name: /导出 CSV/ })
  await page.getByRole('button', { name: '待发送 0' }).click()
  await expect(download).toBeDisabled()
  await page.getByRole('button', { name: '发送失败 8' }).click()
  const [file] = await Promise.all([page.waitForEvent('download'), download.click()])
  expect(file.suggestedFilename()).toBe('relaydesk-RD-1006-FAILED.csv')
  const rows = (await readFile(await file.path(), 'utf8')).split('\r\n')
  expect(rows.shift()).toBe('\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,投递完成时间(UTC)')
  expect(rows.pop()).toBe('')
  const visible = await page.locator('.receipt code').allTextContents()
  expect(visible).toHaveLength(8)
  expect(rows).toEqual(visible.map(id => 'RD-1006,5,SMS,' + id + ',FAILED,' + before.updatedAt))
  expect(await (await request.get('/api/tasks/RD-1006')).json()).toEqual(before)
})

test('failed export never saves an error page and can be retried', async ({ page }) => {
  const downloaded: string[] = []
  page.on('download', file => downloaded.push(file.suggestedFilename()))
  await page.goto('/')
  await page.getByRole('searchbox').fill('RD-1002')
  await page.getByRole('button', { name: '查看 体验日满意度调研' }).click()
  await page.getByRole('button', { name: '收件人与回执（36）' }).click()
  const download = page.getByRole('button', { name: /导出 CSV/ })
  await expect(download).toHaveCount(0)
  await page.keyboard.press('Escape')
  await page.getByRole('searchbox').fill('RD-1006')
  await page.getByRole('button', { name: '查看 自提点到站通知' }).click()
  await page.route('**/receipts.csv*', route => route.fulfill({
    status: 200, contentType: 'text/html', body: '<p>Unavailable</p>',
  }), { times: 1 })
  await download.click()
  await expect(page.getByRole('alert')).toBeVisible()
  expect(downloaded).toEqual([])
  const [file] = await Promise.all([page.waitForEvent('download'), download.click()])
  expect(file.suggestedFilename()).toBe('relaydesk-RD-1006-ALL.csv')
  expect(downloaded).toEqual(['relaydesk-RD-1006-ALL.csv'])
  await expect(page.getByRole('alert')).toHaveCount(0)
})

test('changing filters during a download keeps the initially selected rows', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('searchbox').fill('RD-1006')
  await page.getByRole('button', { name: '查看 自提点到站通知' }).click()
  await page.getByRole('button', { name: '已拦截 1' }).click()
  const download = page.getByRole('button', { name: /导出 CSV/ })
  let release!: () => void
  const hold = new Promise<void>(resolve => { release = resolve })
  await page.route('**/receipts.csv*', async route => {
    await hold
    await route.continue()
  })
  const received = page.waitForRequest('**/receipts.csv?status=BLOCKED')
  await download.click()
  await received
  const downloading = page.waitForEvent('download')
  try {
    await page.getByRole('button', { name: '发送失败 8' }).click()
    await expect(download).toBeDisabled()
  } finally {
    release()
  }
  const file = await downloading
  expect(file.suggestedFilename()).toBe('relaydesk-RD-1006-BLOCKED.csv')
  const csv = await readFile(await file.path(), 'utf8')
  expect(csv).toContain('demo-013,BLOCKED,')
  expect(csv).not.toContain('FAILED')
  await expect(page.locator('.receipt')).toHaveCount(8)
  await expect(download).toBeEnabled()
})
