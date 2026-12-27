import { expect, test, type APIRequestContext } from '@playwright/test'
import type { Task } from '../src/relay'

const collection = /\/api\/tasks(?:\?.*)?$/

async function sample(request: APIRequestContext, id: string): Promise<Task> {
  const response = await request.get('/api/tasks/' + id)
  expect(response.status()).toBe(200)
  return response.json()
}

test('pagination follows the cursor through an isolated-only page and sums skipped rows', async ({ page, request }) => {
  const first = await sample(request, 'RD-1006')
  const last = await sample(request, 'RD-1005')
  const searches: string[] = []
  await page.route(collection, async route => {
    const req = route.request()
    expect(req.method()).toBe('GET')
    searches.push(new URL(req.url()).search)
    if (searches.length === 1) {
      expect(req.headers()['x-relay-page-size']).toBe('100')
      return route.fulfill({ json: [first], headers: { 'X-Relay-Next-Before': '301', 'X-Relay-Isolated-Count': '2' } })
    }
    if (searches.length === 2) {
      return route.fulfill({ json: [], headers: { 'X-Relay-Next-Before': '201', 'X-Relay-Isolated-Count': '1' } })
    }
    if (searches.length === 3) return route.fulfill({ json: [last], headers: { 'X-Relay-Isolated-Count': '0' } })
    return route.fulfill({ status: 500, json: { message: '尾页后仍在请求' } })
  })

  await page.goto('/')
  const ids = page.locator('tbody .task-title small')
  await expect(ids).toHaveText([first.id, last.id])
  expect(searches).toEqual(['', '?limit=100&before=301', '?limit=100&before=201'])
  await expect(page.getByRole('region', { name: '任务数据检查' })).toContainText('已隔离 3 条异常记录')
  await page.getByRole('searchbox').fill(last.id)
  await expect(ids).toHaveText([last.id])
  await expect(page.getByRole('alert')).toHaveCount(0)
})

for (const failure of ['503', 'repeated cursor', 'duplicate task'] as const) {
  test('refresh preserves the previous list and stops on a later page with ' + failure, async ({ page, request }) => {
    const previous = await sample(request, 'RD-1005')
    const replacement = await sample(request, 'RD-1006')
    const searches: string[] = []
    await page.route(collection, async route => {
      searches.push(new URL(route.request().url()).search)
      if (searches.length === 1) {
        return route.fulfill({ json: [previous], headers: { 'X-Relay-Isolated-Count': '1' } })
      }
      if (searches.length === 2) {
        return route.fulfill({ json: [replacement], headers: { 'X-Relay-Next-Before': '301' } })
      }
      if (searches.length === 3) {
        if (failure === '503') return route.fulfill({ status: 503, json: { message: '后页暂不可用' } })
        if (failure === 'duplicate task') return route.fulfill({ json: [replacement] })
        return route.fulfill({ json: [], headers: { 'X-Relay-Next-Before': '301' } })
      }
      // Bound the regression even if the client follows the same cursor again.
      return route.fulfill({ status: 500, json: { message: '重复请求后页' } })
    })

    await page.goto('/')
    const ids = page.locator('tbody .task-title small')
    const warning = page.getByRole('region', { name: '任务数据检查' })
    await expect(ids).toHaveText([previous.id])
    await expect(warning).toContainText('已隔离 1 条异常记录')
    const refresh = page.getByRole('button', { name: '刷新数据', exact: true })
    await refresh.click()
    const alert = page.getByRole('alert')
    await expect(alert).toBeVisible()
    if (failure === '503') await expect(alert).toContainText('后页暂不可用')
    if (failure === 'repeated cursor') await expect(alert).toContainText('游标无效')
    if (failure === 'duplicate task') await expect(alert).toContainText('任务数据不完整')
    await expect(alert.getByRole('button', { name: '重试', exact: true })).toBeEnabled()
    await expect(refresh).toBeEnabled()
    await expect(ids).toHaveText([previous.id])
    await expect(warning).toContainText('已隔离 1 条异常记录')
    expect(searches).toEqual(['', '', '?limit=100&before=301'])
  })
}
