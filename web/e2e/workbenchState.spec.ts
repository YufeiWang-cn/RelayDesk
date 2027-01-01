import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { actorHeaders, advanceTask, createDraft } from './actors'
import type { Task } from '../src/relay'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const collection = /\/api\/tasks(?:\?.*)?$/
const ids = (page: Page) => page.locator('tbody .task-title small')

function create(request: APIRequestContext) {
  return createDraft(request, randomUUID(), {
    title: '目录核对' + randomUUID().slice(0, 8), templateId: 'arrival', recipients: ['demo-010'],
  })
}

test('reconciling an application on a cursor server preserves unrelated catalogue entries', async ({ request, page }) => {
  const unrelated = await create(request)
  const source = await advanceTask(request, await create(request), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  let reads = 0, writes = 0, familyReads = 0
  let child: Task | undefined
  await page.route('**/api/tasks/*/family', route => {
    familyReads++
    return route.fulfill({ status: 404 })
  })
  await page.route('**/api/tasks/' + source.id + '/retry-draft', async route => {
    writes++
    const saved = await route.fetch()
    expect(saved.status()).toBe(201)
    child = await saved.json()
    await route.abort()
  })
  await page.route(collection, route => {
    reads++
    if (reads === 1) return route.fulfill({ json: [source, unrelated] })
    if (reads === 2) return route.abort()
    if (new URL(route.request().url()).searchParams.has('before')) {
      return route.fulfill({ json: [source, unrelated] })
    }
    return route.fulfill({ json: [child], headers: { 'X-Relay-Next-Before': '23' } })
  })

  await page.goto('/')
  await expect(ids(page)).toHaveText([source.id, unrelated.id])
  await button(page, '查看 ' + source.title).click()
  await button(page, '重试失败项').click()
  await button(page, '创建重试草稿').click()
  await button(page, '重试刷新').click()
  await button(page, '查看重试任务').click()
  await expect(page.locator('dialog .task-id')).toHaveText(child!.id)
  await page.keyboard.press('Escape')
  await expect(ids(page)).toHaveText([child!.id, source.id, unrelated.id])
  await expect(page.locator('.metric.ALL strong')).toHaveText('3')
  await expect(page.locator('.metric.COMPLETED strong')).toHaveText('1')
  await button(page, '查看 ' + unrelated.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(unrelated.id)
  expect({ reads, writes, familyReads }).toEqual({ reads: 4, writes: 1, familyReads: 0 })
})

test('switching list protocols keeps local counts and remote detail snapshots separate', async ({ request, page }) => {
  const a = await create(request)
  const b = await create(request)
  const snapshots = [b, a]
  let summaries = false, familyReads = 0
  await page.route(collection, route => summaries ? route.continue() : route.fulfill({ json: snapshots }))
  await page.route('**/api/tasks/*/family', route => {
    familyReads++
    return route.continue()
  })
  await page.goto('/')
  await expect(ids(page)).toHaveText([b.id, a.id])
  await button(page, '查看 ' + b.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(b.id)
  await page.keyboard.press('Escape')
  expect(familyReads).toBe(0)

  summaries = true
  const response = page.waitForResponse(collection)
  await button(page, '刷新数据').click()
  const { all, rows } = await (await response).json()
  await expect(page.locator('.metric.ALL strong')).toHaveText(String(all))
  await button(page, '查看 ' + b.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(b.id)
  await page.keyboard.press('Escape')
  await expect(ids(page)).toHaveText(rows.map((row: Task) => row.id))
  expect(familyReads).toBe(1)

  summaries = false
  await button(page, '刷新数据').click()
  await expect(ids(page)).toHaveText([b.id, a.id])
  await expect(page.locator('.metric.ALL strong')).toHaveText('2')
  await page.getByRole('searchbox').fill(a.id)
  await button(page, '查看 ' + a.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(a.id)
  expect(familyReads).toBe(1)
})

for (const outcome of ['new retry', 'isolated original'] as const) {
  test('a cursor replay refreshes the entire catalogue and its export status · ' + outcome, async ({ request, page }) => {
    const changed = await advanceTask(request, await create(request), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    const other = await advanceTask(request, await create(request), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    const title = '待核对创建 ' + randomUUID()
    let saved: Task | undefined, retry: Task | undefined
    let writes = 0, checks = 0
    await page.route(collection, async route => {
      if (route.request().method() === 'POST') {
        const response = await route.fetch()
        if (++writes === 1) {
          expect(response.status()).toBe(201)
          saved = await response.json()
          return route.abort()
        }
        expect(response.status()).toBe(200)
        return route.fulfill({ response })
      }
      if (!saved) return route.fulfill({ json: [changed, other] })
      if (writes === 1) return route.fulfill({ json: [saved, changed, other] })
      checks++
      if (!new URL(route.request().url()).searchParams.has('before')) {
        return route.fulfill({ json: [saved], headers: { 'X-Relay-Next-Before': '23' } })
      }
      return retry ? route.fulfill({ json: [retry, changed, other] })
        : route.fulfill({ json: [other], headers: { 'X-Relay-Isolated-Count': '1' } })
    })
    async function openCreate() {
      await button(page, '新建任务').click()
      await page.locator('#title').fill(title)
      await page.locator('#recipients').fill('demo-056')
    }
    await page.goto('/')
    await openCreate()
    await button(page, '创建草稿').click()
    await expect(button(page, '核对旧请求')).toBeEnabled()
    await page.reload()
    await expect(ids(page)).toHaveText([saved!.id, changed.id, other.id])
    if (outcome === 'new retry') {
      const response = await request.post('/api/tasks/' + changed.id + '/retry-draft', {
        headers: actorHeaders('AUTHOR'), data: { version: changed.version },
      })
      expect(response.status()).toBe(201)
      retry = await advanceTask(request, await response.json(), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    }
    await openCreate()
    await button(page, '核对旧请求').click()
    await expect(page.locator('dialog .task-id')).toHaveText(saved!.id)
    await page.keyboard.press('Escape')
    await expect(ids(page)).toHaveText(retry ? [saved!.id, retry.id, changed.id, other.id] : [saved!.id, other.id])
    await button(page, '投递分析').click()
    await expect(button(page, '查看未送达名单 ' + changed.title)).toHaveCount(0)
    await expect(button(page, '查看未送达名单 ' + other.title)).toBeVisible()
    if (retry) await expect(button(page, '导出未送达名单')).toBeEnabled()
    else {
      await expect(page.getByRole('region', { name: '任务数据检查' })).toContainText('已隔离 1 条异常记录')
      await expect(button(page, '导出未送达名单')).toBeDisabled()
    }
    expect({ writes, checks }).toEqual({ writes: 2, checks: 2 })
  })
}
