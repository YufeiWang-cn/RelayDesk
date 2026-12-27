import { expect, test, type Page } from '@playwright/test'

const card = (page: Page) => page.getByRole('region', { name: '调度状态', exact: true })
const metric = (page: Page, name: string) => card(page).locator('[data-scheduler="' + name + '"]')
const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })

async function openReport(page: Page) {
  await page.goto('/')
  await button(page, '投递分析').click()
  await expect(card(page)).toBeVisible()
}

test('scheduler health reflects the live service snapshot, independently of the selected channel', async ({ page }) => {
  const pending = page.waitForResponse(r => r.request().method() === 'GET' && new URL(r.url()).pathname === '/api/scheduler')
  await openReport(page)
  const response = await pending
  expect(response.status()).toBe(200)
  const { observedAt, dueChecks, oldestDelayMillis, worker } = await response.json()
  await expect(card(page)).toContainText('全局数据，不受通道筛选影响')
  await expect(card(page).locator('.observed time')).toHaveAttribute('datetime', observedAt)
  await expect(metric(page, 'dueChecks')).toHaveText(String(dueChecks))
  await expect(metric(page, 'oldestDelayMillis')).toHaveAttribute('title', oldestDelayMillis + ' 毫秒')
  await expect(metric(page, 'maxDispatchDelayMillis')).toHaveAttribute('title', worker.maxDispatchDelayMillis + ' 毫秒')
  const failures = worker.readFailures + worker.processingFailures + worker.scanFailures + worker.restoreFailures
  await expect(metric(page, 'failures')).toHaveText(String(failures))
  await button(page, '筛选短信').click()
  await expect(button(page, '筛选短信')).toHaveAttribute('aria-pressed', 'true')
  await expect(card(page).locator('.observed time')).toHaveAttribute('datetime', observedAt)
  await card(page).locator('summary').click()
  for (const key of ['dispatched', 'expired', 'held', 'changed', 'conflicts', 'readFailures',
    'processingFailures', 'scanFailures', 'restoreFailures']) {
    await expect(metric(page, key)).toHaveText(String(worker[key]))
  }
})

const snapshot = {
  observedAt: '2026-03-10T02:12:34Z', dueChecks: 7, oldestDelayMillis: 62_300,
  worker: {
    lastScanAt: null, lastSuccessfulScanAt: null, maxDispatchDelayMillis: 1_250,
    dispatched: 23, expired: 3, held: 5, changed: 17, conflicts: 11,
    readFailures: 1, processingFailures: 2, scanFailures: 3, restoreFailures: 4,
  },
}

test('mobile handles an unavailable first scan and keeps the last snapshot until a valid refresh', async ({ page }) => {
  let requestNumber = 0
  await page.route('**/api/scheduler', route => {
    requestNumber++
    if (requestNumber === 1 || requestNumber === 3) {
      return route.fulfill({ status: 503, json: { message: '调度服务暂不可用' } })
    }
    if (requestNumber === 2) return route.fulfill({ json: snapshot })
    if (requestNumber === 4) return route.fulfill({ json: { ...snapshot, dueChecks: -1 } })
    return route.fulfill({ json: { ...snapshot, dueChecks: 0, oldestDelayMillis: 0, observedAt: '2026-03-10T02:13:00Z' } })
  })
  await openReport(page)
  await page.setViewportSize({ width: 360, height: 800 })
  const alert = card(page).getByRole('alert')
  const retry = card(page).getByRole('button', { name: '重试', exact: true })
  await expect(alert).toContainText('调度服务暂不可用')
  await expect(metric(page, 'dueChecks')).toHaveCount(0)
  await retry.click()
  await expect(metric(page, 'dueChecks')).toHaveText('7')
  await expect(metric(page, 'oldestDelayMillis')).toHaveText('1 分 2 秒')
  await expect(metric(page, 'maxDispatchDelayMillis')).toHaveText('1.25 秒')
  await expect(metric(page, 'failures')).toHaveText('10')
  await card(page).locator('summary').click()
  await expect(card(page)).toContainText('尚未扫描')
  await expect(card(page)).toContainText('暂无成功记录')
  await button(page, '刷新调度状态').click()
  await expect(alert).toContainText('数据未更新')
  await expect(metric(page, 'dueChecks')).toHaveText('7')
  await retry.click()
  await expect(alert).toContainText('调度数据不完整')
  await expect(card(page).locator('.observed time')).toHaveAttribute('datetime', snapshot.observedAt)
  await expect(metric(page, 'dueChecks')).toHaveText('7')
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(360)
  await retry.click()
  await expect(alert).toHaveCount(0)
  await expect(metric(page, 'dueChecks')).toHaveText('0')
  await expect(card(page).locator('.observed time')).toHaveAttribute('datetime', '2026-03-10T02:13:00Z')
})

test('polling pauses in a hidden tab and stops when the analysis page closes', async ({ page }) => {
  await page.clock.install({ time: new Date('2026-03-10T02:00:00Z') })
  await page.clock.pauseAt(new Date('2026-03-10T02:01:00Z'))
  let reads = 0
  await page.route('**/api/scheduler', route => route.fulfill({ json: { ...snapshot, dueChecks: ++reads } }))
  const setHidden = (hidden: boolean) => page.evaluate(value => {
    Object.defineProperty(document, 'hidden', { configurable: true, value })
    document.dispatchEvent(new Event('visibilitychange'))
  }, hidden)
  await openReport(page)
  await expect(metric(page, 'dueChecks')).toHaveText('1')
  await page.clock.fastForward(29_000)
  expect(reads).toBe(1)
  await page.clock.fastForward(1_000)
  await expect(metric(page, 'dueChecks')).toHaveText('2')
  await setHidden(true)
  await page.clock.fastForward(90_000)
  expect(reads).toBe(2)
  await setHidden(false)
  await expect(metric(page, 'dueChecks')).toHaveText('3')
  await button(page, '群发任务').click()
  await expect(card(page)).toHaveCount(0)
  await page.clock.fastForward(90_000)
  await setHidden(true)
  await setHidden(false)
  expect(reads).toBe(3)
})
