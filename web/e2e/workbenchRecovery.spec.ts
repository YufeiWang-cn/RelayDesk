import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { actorHeaders, advanceTask, createDraft } from './actors'
import type { Task } from '../src/relay'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const row = (page: Page, id: string) => page.locator('tbody tr').filter({ hasText: id })

function draft(request: APIRequestContext) {
  return createDraft(request, randomUUID(), {
    title: '工作台核对' + randomUUID().slice(0, 8), templateId: 'arrival', recipients: ['demo-010'],
  })
}

async function open(page: Page, task: Task) {
  await page.goto('/')
  await row(page, task.id).click()
  await expect(page.locator('dialog .task-id')).toHaveText(task.id)
}

test('reloading two uncertain writes shows the list while one read stalls and fails', async ({ request, page }) => {
  const ordinary = await draft(request)
  const second = await draft(request)
  const first = await draft(request)
  let reloading = false
  let release!: () => void
  const gate = new Promise<void>(resolve => { release = resolve })
  await page.route('**/api/tasks/*/actions', async route => {
    const response = await route.fetch()
    expect(response.status()).toBe(200)
    expect((await response.json()).status).toBe('PENDING')
    await route.abort('failed')
  })
  for (const task of [first, second]) {
    await page.route('**/api/tasks/' + task.id, async route => {
      if (reloading) {
        if (task === second) return route.continue()
        await gate
      }
      await route.abort('failed')
    })
  }
  await page.goto('/')
  for (const task of [first, second]) {
    await row(page, task.id).click()
    await button(page, '提交初审').click()
    await button(page, '确认提交初审').click()
    await expect(button(page, '重试刷新')).toBeEnabled()
    await page.keyboard.press('Escape')
    await expect(row(page, task.id)).toContainText('待核对')
  }
  const firstRead = '**/api/tasks/' + first.id
  const started = page.waitForRequest(firstRead)
  reloading = true
  await page.reload()
  await started
  await expect(row(page, first.id)).toContainText('待核对')
  await expect(row(page, second.id)).toContainText('待初审')
  await expect(button(page, '新建任务')).toBeEnabled()
  const failed = page.waitForEvent('requestfailed', r => r.url().endsWith('/' + first.id))
  release()
  await failed
  await expect(page.locator('.workspace > .notice.error')).toHaveCount(0)
  await expect(row(page, first.id)).toContainText('待核对')
  await row(page, ordinary.id).click()
  await expect(button(page, '编辑草稿')).toBeEnabled()
  await page.keyboard.press('Escape')

  // A different task's complete response cannot release the first row.
  await page.unroute(firstRead)
  await page.route(firstRead, async route => {
    const response = await request.get('/api/tasks/' + second.id)
    await route.fulfill({ response })
  }, { times: 1 })
  const wrong = page.waitForResponse(firstRead)
  await button(page, '刷新数据').click()
  await (await wrong).finished()
  await expect(row(page, first.id)).toContainText('待核对')
  await button(page, '刷新数据').click()
  await expect(row(page, first.id)).toContainText('待初审')
})

test('a saved retry is announced before the family read, and recovery performs only GETs', async ({ request, page, context }) => {
  const source = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const peer = await context.newPage()
  await open(peer, source)
  await page.bringToFront()
  await open(page, source)
  let release!: () => void
  const gate = new Promise<void>(resolve => { release = resolve })
  let writes = 0
  page.on('request', req => { if (req.method() === 'POST') writes++ })
  await page.route('**/api/tasks/*/family', async route => {
    await gate
    await route.abort('failed')
  }, { times: 1 })
  await button(page, '重试失败项').click()
  const post = page.waitForResponse('**/api/tasks/' + source.id + '/retry-draft')
  await button(page, '创建重试草稿').click()
  const response = await post
  expect(response.status()).toBe(201)
  const saved: Task = await response.json()
  await expect(page.locator('dialog .panel-foot')).toContainText(saved.id + ' 已保存')
  await peer.bringToFront()
  await expect(button(peer, '查看重试任务')).toBeVisible()
  release()
  await page.bringToFront()
  await expect(page.locator('dialog .panel-foot')).toContainText('暂时无法打开最新申请')
  await expect(button(page, '创建重试草稿')).toHaveCount(0)

  // A later application may already exist when the connection recovers.
  const cancelled = await request.post('/api/tasks/' + saved.id + '/actions', {
    headers: actorHeaders('AUTHOR'), data: { action: 'CANCEL', version: saved.version },
  })
  expect(cancelled.status()).toBe(200)
  const next = await request.post('/api/tasks/' + saved.id + '/reapply', {
    headers: actorHeaders('AUTHOR'), data: { version: (await cancelled.json()).version, generation: saved.generation },
  })
  expect(next.status()).toBe(201)
  await button(page, '重新查询最新申请').click()
  await expect(page.locator('dialog .task-id')).toHaveText((await next.json()).id)
  await expect(page.locator('.attempt-generation')).toContainText('第 2 次申请')
  expect(writes).toBe(1)
})

for (const retry of [false, true]) {
  test('a family response older than the refreshed list cannot expose old actions · ' + (retry ? 'new attempt' : 'sent'), async ({ request, page, context }) => {
    const approved = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM')
    const source = retry ? await advanceTask(request, approved, 'DISPATCH') : approved
    const peer = await context.newPage()
    await open(peer, source)
    await page.bringToFront()
    await page.goto('/')
    let release!: () => void, fetched!: () => void
    const gate = new Promise<void>(resolve => { release = resolve })
    const held = new Promise<void>(resolve => { fetched = resolve })
    let reads = 0
    await page.route('**/api/tasks/' + source.id + '/family', async route => {
      if (++reads !== 1) return route.continue()
      const response = await route.fetch()
      fetched()
      await gate
      await route.fulfill({ response })
    })
    await row(page, source.id).click()
    await held
    await peer.bringToFront()
    if (retry) {
      await button(peer, '重试失败项').click()
      await button(peer, '创建重试草稿').click()
      await expect(peer.locator('.attempt-generation')).toBeVisible()
    } else {
      await button(peer, '模拟发送').click()
      await button(peer, '确认模拟发送').click()
      await expect(peer.locator('.detail-title')).toContainText('已完成')
    }
    const newest = await peer.locator('dialog .task-id').innerText()
    await page.bringToFront()
    await expect(row(page, newest)).toContainText(retry ? '草稿' : '已完成')
    release()
    await expect(page.locator('dialog .detail-title')).toContainText('已完成')
    await expect(button(page, retry ? '重试失败项' : '模拟发送')).toHaveCount(0)
    if (retry) await expect(button(page, '查看重试任务')).toBeVisible()
    expect(reads).toBe(2)
  })
}

test('failed historical recipients are checked before both retry and reapplication', async ({ page, request }) => {
  const source = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const historical = { ...source, receipts: [{ recipient: 'demo-013', status: 'FAILED' }] }
  await page.route('**/api/tasks/' + source.id + '/family', route => route.fulfill({ json: [historical] }))
  await open(page, source)
  await expect(button(page, '重试失败项')).toHaveCount(0)
  await expect(page.locator('dialog')).toContainText('无法申请重试')
  const result = await request.post('/api/tasks/' + source.id + '/retry-draft', {
    headers: actorHeaders('AUTHOR'), data: { version: source.version },
  })
  expect(result.status()).toBe(201)
  const retry: Task = await result.json()
  const cancelled = await request.post('/api/tasks/' + retry.id + '/actions', {
    headers: actorHeaders('AUTHOR'), data: { action: 'CANCEL', version: retry.version },
  })
  expect(cancelled.status()).toBe(200)
  const current: Task = await cancelled.json()
  await page.route('**/api/tasks/' + current.id + '/family', route => route.fulfill({ json: [current, historical] }))
  await open(page, current)
  await expect(button(page, '重新申请')).toHaveCount(0)
  await expect(page.locator('dialog')).toContainText('无法申请重试')
})
