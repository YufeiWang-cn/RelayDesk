import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { actorHeaders, advanceTask, createDraft, detailActor } from './actors'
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

function gate() {
  let release!: () => void
  const wait = new Promise<void>(resolve => { release = resolve })
  return { wait, release }
}

async function pausePolling(page: Page) {
  await page.clock.install({ time: new Date('2099-01-02T10:00:00Z') })
  await page.clock.pauseAt(new Date('2099-01-02T10:01:00Z'))
}

async function holdFirstFamily(page: Page, task: Task) {
  const fetched = gate(), resume = gate()
  let reads = 0
  await page.route('**/api/tasks/' + task.id + '/family', async route => {
    if (++reads !== 1) return route.continue()
    const response = await route.fetch()
    fetched.release()
    await resume.wait
    await route.fulfill({ response })
  })
  await row(page, task.id).click()
  await fetched.wait
  return { release: resume.release, reads: () => reads }
}

async function unrelatedUpdates(request: APIRequestContext, page: Page) {
  for (let i = 0; i < 2; i++) {
    const unrelated = await draft(request)
    await page.clock.runFor(2501)
    await expect(row(page, unrelated.id)).toHaveCount(1)
  }
}

test('a known submitter cannot review a task with a missing legacy creator', async ({ request, page }) => {
  const task = await advanceTask(request, await draft(request), 'SUBMIT')
  task.events[0].actor = 'LEGACY'
  task.events[1].actor = 'ADMIN'
  await page.route('**/api/tasks/' + task.id + '/family', route => route.fulfill({ json: [task] }))
  await open(page, task)
  await detailActor(page).selectOption('ADMIN')
  await expect(page.locator('dialog')).toContainText('不能审核自己创建的任务')
  await expect(button(page, '初审通过')).toHaveCount(0)
  await detailActor(page).selectOption('REVIEWER')
  await expect(button(page, '初审通过')).toBeEnabled()
})

test('unrelated list changes do not discard a valid slow family response', async ({ request, page }) => {
  const source = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM')
  await pausePolling(page)
  await page.goto('/')
  const held = await holdFirstFamily(page, source)
  await unrelatedUpdates(request, page)
  held.release()
  await expect(page.locator('dialog .detail-title')).toContainText('待发送')
  await expect(button(page, '模拟发送')).toBeEnabled()
  expect(held.reads()).toBe(1)
})

for (const derived of [false, true]) {
  test('a family read overtaken by a change outside the filter · ' + (derived ? 'new retry' : 'sent'), async ({ request, page }) => {
    let task = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM')
    if (derived) task = await advanceTask(request, task, 'DISPATCH')
    await pausePolling(page)
    await page.goto('/')
    const filter = '**/api/tasks?stage=' + task.status
    const selected = page.waitForResponse(filter)
    await page.getByLabel('任务状态').selectOption(task.status)
    await (await selected).finished()
    await expect(button(page, '刷新数据')).toBeEnabled()
    const held = await holdFirstFamily(page, task)
    if (derived) {
      const saved = await request.post('/api/tasks/' + task.id + '/retry-draft', {
        headers: actorHeaders('AUTHOR'), data: { version: task.version },
      })
      expect(saved.status()).toBe(201)
    } else await advanceTask(request, task, 'DISPATCH')
    const changed = page.waitForResponse(filter)
    await page.clock.runFor(2501)
    await (await changed).finished()
    await expect(button(page, '刷新数据')).toBeEnabled()
    await expect(row(page, task.id)).toHaveCount(derived ? 1 : 0)
    held.release()
    await expect(page.locator('dialog .detail-title')).toContainText('已完成')
    await expect(button(page, '模拟发送')).toHaveCount(0)
    if (derived) {
      await expect(button(page, '重试失败项')).toHaveCount(0)
      await expect(button(page, '查看重试任务')).toBeVisible()
    }
    expect(held.reads()).toBe(2)
  })
}

for (const effect of ['sent', 'new retry', 'unrelated'] as const) {
  test('a second list change during the version comparison · ' + effect, async ({ request, page }) => {
    let task = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM')
    if (effect === 'new retry') task = await advanceTask(request, task, 'DISPATCH')
    await pausePolling(page)
    await page.goto('/')
    const filter = '**/api/tasks?stage=' + task.status
    const selected = page.waitForResponse(filter)
    await page.getByLabel('任务状态').selectOption(task.status)
    await (await selected).finished()
    await expect(button(page, '刷新数据')).toBeEnabled()
    const held = await holdFirstFamily(page, task)
    const ready = gate(), release = gate()
    let checks = 0
    await page.route('**/api/tasks/' + task.id + '/family-versions', async route => {
      if (++checks > 1) return route.continue()
      const response = await route.fetch()
      ready.release()
      await release.wait
      await route.fulfill({ response })
    })
    async function poll() {
      const changed = page.waitForResponse(filter)
      await page.clock.runFor(2501)
      await (await changed).finished()
      await expect(button(page, '刷新数据')).toBeEnabled()
    }
    await draft(request)
    await poll()
    held.release()
    await ready.wait
    if (effect === 'new retry') {
      const result = await request.post('/api/tasks/' + task.id + '/retry-draft', {
        headers: actorHeaders('AUTHOR'), data: { version: task.version },
      })
      expect(result.status()).toBe(201)
    } else if (effect === 'sent') await advanceTask(request, task, 'DISPATCH')
    else await draft(request)
    await poll()
    await expect(row(page, task.id)).toHaveCount(effect === 'sent' ? 0 : 1)
    release.release()
    await expect(page.locator('dialog .detail-title')).toContainText(effect === 'unrelated' ? '待发送' : '已完成')
    if (effect === 'unrelated') await expect(button(page, '模拟发送')).toBeEnabled()
    else await expect(button(page, '模拟发送')).toHaveCount(0)
    if (effect === 'new retry') {
      await expect(button(page, '重试失败项')).toHaveCount(0)
      await expect(button(page, '查看重试任务')).toBeVisible()
    }
    expect(held.reads()).toBe(effect === 'unrelated' ? 1 : 2)
    expect(checks).toBe(2)
  })
}

test('a new application on the list invalidates its slow parent read without a broadcast', async ({ request, page }) => {
  const source = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  await pausePolling(page)
  await page.goto('/')
  const held = await holdFirstFamily(page, source)
  const result = await request.post('/api/tasks/' + source.id + '/retry-draft', {
    headers: actorHeaders('AUTHOR'), data: { version: source.version },
  })
  expect(result.status()).toBe(201)
  await page.clock.runFor(2501)
  await expect(row(page, (await result.json()).id)).toBeVisible()
  held.release()
  await expect(button(page, '查看重试任务')).toBeVisible()
  expect(held.reads()).toBe(2)
})

test('a broadcast outside the filter still invalidates a slow family read after manual refresh', async ({ request, page, context }) => {
  const source = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const peer = await context.newPage()
  await open(peer, source)
  await page.bringToFront()
  await page.goto('/')
  await page.getByRole('searchbox').fill(source.id)
  await expect(page.locator('tbody tr')).toHaveCount(1)
  const held = await holdFirstFamily(page, source)
  await peer.bringToFront()
  await button(peer, '重试失败项').click()
  await button(peer, '创建重试草稿').click()
  await expect(peer.locator('.attempt-generation')).toBeVisible()
  await page.bringToFront()
  await button(page, '刷新任务列表').click()
  await expect(button(page, '刷新任务列表')).toHaveCount(0)
  await expect(row(page, await peer.locator('dialog .task-id').innerText())).toHaveCount(0)
  held.release()
  await expect(button(page, '查看重试任务')).toBeVisible()
  expect(held.reads()).toBe(2)
})

for (const newer of [false, true]) {
  test('unrelated list changes share a pending verification · ' + (newer ? 'newer summary' : 'same version'), async ({ request, page }) => {
    const source = await advanceTask(request, await draft(request), 'SUBMIT', 'APPROVE', 'CONFIRM')
    await pausePolling(page)
    await open(page, source)
    const fetched = gate(), resume = gate(), followUp = gate()
    let reloading = false, checks = 0
    await page.route('**/api/tasks/' + source.id + '/schedule', async route => {
      const response = await route.fetch()
      expect(response.status()).toBe(200)
      await route.abort('failed')
    })
    await page.route('**/api/tasks/' + source.id, async route => {
      if (!reloading) return route.abort('failed')
      const index = ++checks
      const response = await route.fetch()
      if (index === 1) {
        fetched.release()
        await resume.wait
      } else await followUp.wait
      await route.fulfill({ response })
    })
    await button(page, '定时发送').click()
    await button(page, '确认定时发送').click()
    await expect(button(page, '重试刷新')).toBeEnabled()
    reloading = true
    await page.reload()
    await fetched.wait
    if (newer) {
      const cancelled = await request.post('/api/tasks/' + source.id + '/actions', {
        headers: actorHeaders('AUTHOR'), data: { action: 'CANCEL', version: source.version + 1 },
      })
      expect(cancelled.status()).toBe(200)
    }
    await unrelatedUpdates(request, page)
    expect(checks).toBe(1)
    resume.release()
    if (newer) {
      await expect.poll(() => checks).toBe(2)
      await expect(row(page, source.id)).toContainText('待核对')
    }
    followUp.release()
    await expect(row(page, source.id)).toContainText(newer ? '已取消' : '已排期')
    expect(checks).toBe(newer ? 2 : 1)
    expect(await page.evaluate(() => sessionStorage.getItem('relaydesk.pending-actions.v1'))).toBeNull()
  })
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
    const held = await holdFirstFamily(page, source)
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
    held.release()
    await expect(page.locator('dialog .detail-title')).toContainText('已完成')
    await expect(button(page, retry ? '重试失败项' : '模拟发送')).toHaveCount(0)
    if (retry) await expect(button(page, '查看重试任务')).toBeVisible()
    expect(held.reads()).toBe(2)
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
