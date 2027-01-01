import { createHash, randomUUID } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { actorHeaders, advanceTask, topActor } from './actors'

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

test('a temporarily isolated draft keeps its request key until the same task is readable again', async ({ page, request }) => {
  const title = '重放时隔离 ' + randomUUID()
  const keys: string[] = []
  const ids: string[] = []
  const check = page.getByRole('button', { name: '核对旧请求', exact: true })
  await page.route('**/api/tasks', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    keys.push(route.request().headers()['idempotency-key'])
    if (keys.length === 2) {
      return route.fulfill({ status: 409, json: { code: 'TASK_ISOLATED', message: '任务快照异常，已隔离。' } })
    }
    const response = await route.fetch()
    ids.push((await response.json()).id)
    if (keys.length === 1) {
      expect(response.status()).toBe(201)
      return route.abort('failed')
    }
    expect(response.status()).toBe(200)
    return route.fulfill({ response })
  })
  await page.goto('/')
  await submitDraft(page, title)
  await expect(check).toBeEnabled()
  await check.click()
  await expect(page.getByRole('alert')).toContainText('已保留原请求标识')
  await expect(check).toBeEnabled()
  expect(await page.evaluate(() => JSON.stringify(sessionStorage))).toContain(keys[0])
  await page.reload()
  await submitDraft(page, title)
  await expect(page.locator('.detail .task-id')).toHaveText(ids[0])
  expect(ids).toEqual([ids[0], ids[0]])
  expect(keys).toEqual([keys[0], keys[0], keys[0]])
  expect(await page.evaluate(() => JSON.stringify(sessionStorage))).not.toContain(keys[0])
  const all: Task[] = await (await request.get('/api/tasks')).json()
  expect(all.filter(t => t.title === title).map(t => t.id)).toEqual([ids[0]])
})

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

test('a replay compares changed recipients and retains the original key until acknowledged', async ({ page, request }) => {
  await page.setViewportSize({ width: 360, height: 740 })
  const attempts = await loseFirstCreate(page)
  const title = '丢包后核对名单'
  const review = page.getByRole('dialog', { name: '核对已存任务' })
  const check = page.getByRole('button', { name: '核对旧请求', exact: true })
  const storage = () => page.evaluate(() => JSON.stringify(sessionStorage))
  await page.goto('/')
  await submitDraft(page, title)
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  await expect(check).toBeEnabled()
  const { id, key } = attempts[0]
  const path = '/api/tasks/' + id
  const original: Task = await (await request.get(path)).json()
  const recipients = ['demo-318', 'demo-319']
  // Only one recipient changed. Counts, title, template and content all match.
  const replace = await request.post(path + '/edit', {
    headers: actorHeaders('AUTHOR'),
    data: { version: original.version, title, templateId: original.templateId, recipients },
  })
  expect(replace.status()).toBe(200)
  await page.getByRole('button', { name: '创建草稿', exact: true }).click()
  await expect(review).toBeVisible()
  await expect(review.locator('.added-recipients')).toHaveText('新增 1 位 · demo-319')
  await expect(review.locator('.removed-recipients')).toHaveText('移除 1 位 · demo-317')
  await expect(page.locator('.detail')).toHaveCount(0)
  expect(await storage()).toContain(key)
  await review.getByRole('button', { name: '返回表单' }).click()
  await expect(page.locator('#recipients')).toHaveValue('demo-317, demo-318')
  await expect(check).toBeEnabled()

  // A later check must use the latest edited version, even after leaving the comparison.
  const edit = await request.post(path + '/edit', {
    headers: actorHeaders('AUTHOR'),
    data: { version: (await replace.json()).version, title: '改成周报', templateId: 'weekly', recipients },
  })
  expect(edit.status()).toBe(200)
  const saved: Task = await edit.json()
  await page.reload()
  await page.getByRole('button', { name: '新建任务', exact: true }).click()
  await page.locator('#title').fill(title)
  await page.locator('#recipients').fill('demo-317, demo-318')
  await check.click()
  const sides = review.locator('.draft-review article')
  await expect(sides.nth(0)).toContainText(title)
  await expect(sides.nth(0)).toContainText('包裹到站提醒 V1')
  await expect(sides.nth(0)).toContainText(original.content)
  await expect(sides.nth(1)).toContainText(saved.title)
  await expect(sides.nth(1)).toContainText('每周精选周报 V1')
  await expect(sides.nth(1)).toContainText(saved.content)
  expect(await review.evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true)
  await review.getByRole('button', { name: '确认打开已存任务' }).click()
  await expect(page.locator('.detail .task-id')).toHaveText(id)
  await expect(page.locator('.detail .preview p')).toHaveText(saved.content)
  expect(await storage()).not.toContain(key)
  expect(attempts.map(a => a.status)).toEqual([201, 200, 200])
  expect(attempts.every(a => a.key === key && a.id === id)).toBe(true)
})

test('a reviewed replay must be confirmed again if the saved task advanced during comparison', async ({ page, request }) => {
  const attempts = await loseFirstCreate(page)
  const title = '核对期间投递 ' + randomUUID()
  await page.goto('/')
  await submitDraft(page, title)
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  const { id, key } = attempts[0]
  const path = '/api/tasks/' + id
  const edit = await request.post(path + '/edit', {
    headers: actorHeaders('AUTHOR'),
    data: { version: 1, title, templateId: 'arrival', recipients: ['demo-001'] },
  })
  expect(edit.status()).toBe(200)
  await page.getByRole('button', { name: '核对旧请求', exact: true }).click()
  const review = page.getByRole('dialog', { name: '核对已存任务' })
  await expect(review.locator('.added-recipients')).toContainText('demo-001')
  await advanceTask(request, await edit.json(), 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const confirm = review.getByRole('button', { name: '确认打开已存任务' })
  await confirm.click()
  await expect(review.getByRole('alert')).toContainText('核对期间任务已更新')
  await expect(review.locator('.external-update')).toContainText('已完成')
  await expect(page.locator('.detail')).toHaveCount(0)
  expect(await page.evaluate(() => JSON.stringify(sessionStorage))).toContain(key)
  await confirm.click()
  await expect(page.locator('.detail-title .badge')).toHaveText('已完成')
  await expect(page.getByRole('button', { name: '提交初审', exact: true })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '编辑草稿', exact: true })).toHaveCount(0)
  expect(await page.evaluate(() => JSON.stringify(sessionStorage))).not.toContain(key)
  expect(attempts.map(a => a.status)).toEqual([201, 200])
})

test('a replay reads linked retries and retains its key through a failed family lookup', async ({ page, request }) => {
  const attempts = await loseFirstCreate(page)
  await page.goto('/')
  await page.getByRole('button', { name: '新建任务', exact: true }).click()
  await page.locator('#template').selectOption('arrival')
  await page.locator('#title').fill('核对重试历史 ' + randomUUID())
  await page.locator('#recipients').fill('demo-010, demo-020')
  await page.getByRole('button', { name: '创建草稿', exact: true }).click()
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  const { id, key } = attempts[0]
  const path = '/api/tasks/' + id
  const run = (task: Task) => advanceTask(request, task, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
  const original = await run(await (await request.get(path)).json())
  const response = await request.post(path + '/retry-draft', {
    headers: actorHeaders('AUTHOR'), data: { version: original.version },
  })
  expect(response.status()).toBe(201)
  const retry = await run(await response.json())
  let reads = 0
  await page.route('**' + path + '/family', route => ++reads === 1
    ? route.fulfill({ status: 409, json: { code: 'TASK_ISOLATED', message: '暂时隔离' } })
    : route.continue())
  await page.getByRole('button', { name: '核对旧请求', exact: true }).click()
  const review = page.getByRole('dialog', { name: '核对已存任务' })
  await expect(review.getByRole('alert')).toContainText('已保留原请求标识')
  expect(await page.evaluate(() => JSON.stringify(sessionStorage))).toContain(key)
  await review.getByRole('button', { name: '确认打开已存任务' }).click()
  await expect(page.locator('.detail .task-id')).toHaveText(id)
  await expect(page.getByRole('button', { name: '重试失败项', exact: true })).toHaveCount(0)
  await page.getByRole('button', { name: '查看重试任务', exact: true }).click()
  await expect(page.locator('.detail .task-id')).toHaveText(retry.id)
  expect(reads).toBe(2)
  expect(attempts.map(a => a.status)).toEqual([201, 200])
  expect(await page.evaluate(() => JSON.stringify(sessionStorage))).not.toContain(key)
})

test('a date-only edit requires review even when the template and recipient list did not change', async ({ page, request }) => {
  const attempts = await loseFirstCreate(page)
  await page.goto('/')
  await page.getByRole('button', { name: '新建任务', exact: true }).click()
  await page.locator('#template').selectOption('event')
  await page.locator('#title').fill('核对日期变动')
  await page.locator('#template-date').fill('2099-06-11')
  await page.locator('#recipients').fill('demo-320')
  await page.getByRole('button', { name: '创建草稿', exact: true }).click()
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  const path = '/api/tasks/' + attempts[0].id
  const { title, templateId, version }: Task = await (await request.get(path)).json()
  const edit = await request.post(path + '/edit', {
    headers: actorHeaders('AUTHOR'),
    data: { version, title, templateId, recipients: ['demo-320'], variables: { eventDate: '2099-06-12' } },
  })
  expect(edit.status()).toBe(200)
  await page.getByRole('button', { name: '核对旧请求', exact: true }).click()
  const review = page.getByRole('dialog', { name: '核对已存任务' })
  await expect(review.locator('.draft-review .changed')).toContainText(['2099-06-11', '2099-06-12'])
  await expect(review).toContainText('名单及顺序未变')
  await review.getByRole('button', { name: '确认打开已存任务' }).click()
  await expect(page.locator('.detail .preview p')).toContainText('2099-06-12')
  expect(attempts).toHaveLength(2)
})

test('an open draft form revalidates the selected date at UTC midnight without losing input', async ({ page }) => {
  await page.clock.install({ time: new Date('2099-01-02T23:59:00Z') })
  await page.goto('/')
  await page.getByRole('button', { name: '新建任务', exact: true }).click()
  await page.locator('#template').selectOption('event')
  await page.locator('#title').fill('活动跨日验证')
  await page.locator('#recipients').fill('demo-207')
  const date = page.locator('#template-date')
  const create = page.getByRole('button', { name: '创建草稿', exact: true })
  const validUntil = page.locator('#new-task .valid-until')
  const problem = page.locator('#new-task [role=alert]')
  await date.fill('2099-01-02')
  await page.clock.pauseAt(new Date('2099-01-02T23:59:59.999Z'))
  await expect(create).toBeEnabled()
  await expect(validUntil).toContainText('2099-01-02 23:59:59 UTC')

  await page.clock.runFor(1)
  await expect(create).toBeDisabled()
  await expect(problem).toContainText('活动日期不能早于今天（UTC）')
  await expect(validUntil).toHaveCount(0)
  await expect(date).toHaveValue('2099-01-02')
  await expect(page.locator('#title')).toHaveValue('活动跨日验证')
  await expect(page.locator('#recipients')).toHaveValue('demo-207')

  await date.fill('2099-01-03')
  await expect(problem).toHaveCount(0)
  await expect(page.locator('#new-task')).toContainText('可选日期从 2099-01-03（UTC）起')
  await expect(validUntil).toContainText('2099-01-03 23:59:59 UTC')
  await expect(create).toBeEnabled()

  // A submit may be the first event after the system clock jumps.
  await page.clock.setSystemTime(new Date('2099-01-04T00:00:01Z'))
  await page.locator('#new-task').evaluate(form => (form as HTMLFormElement).requestSubmit())
  await expect(problem).toContainText('活动日期不能早于今天（UTC）')
  await expect(create).toBeDisabled()
})

test('a lost V2 survey can be reconciled after UTC midnight only for the original date', async ({ page }) => {
  const attempts = await loseFirstCreate(page)
  const deadline = '2099-01-02'
  const date = page.locator('#template-date')
  const create = page.getByRole('button', { name: '创建草稿', exact: true })
  const check = page.getByRole('button', { name: '核对旧请求', exact: true })
  async function fillSurvey() {
    await page.getByRole('button', { name: '新建任务', exact: true }).click()
    await page.locator('#template').selectOption('survey')
    await page.locator('#title').fill('调研跨日核对')
    await page.locator('#recipients').fill('demo-206')
    await date.fill(deadline)
  }

  // Only the browser clock changes. Both POSTs go to the real service.
  await page.clock.setFixedTime(new Date('2099-01-02T23:59:59Z'))
  await page.goto('/')
  await fillSurvey()
  await create.click()
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  expect(attempts[0].status).toBe(201)
  expect(attempts[0].key).toBeTruthy()

  // Simulate resuming a suspended tab before its delayed timer has run.
  await page.clock.setFixedTime(new Date('2099-01-03T00:00:01Z'))
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
  await expect(create).toBeDisabled()
  await expect(check).toBeEnabled()
  await expect(page.locator('#new-task .valid-until')).toHaveCount(0)
  await page.reload()
  await fillSurvey()
  await expect(create).toBeDisabled()
  await expect(check).toBeEnabled()
  await date.fill('2099-01-01')
  await expect(create).toBeDisabled()
  await expect(check).toHaveCount(0)
  await date.fill('2099-01-04')
  await expect(create).toBeEnabled()
  await expect(check).toHaveCount(0)
  expect(attempts).toHaveLength(1)

  await date.fill(deadline)
  await expect(create).toBeDisabled()
  await check.click()
  await expect(page.locator('.detail .task-id')).toHaveText(attempts[0].id)
  await expect(page.locator('.detail .template-version')).toHaveText('V2')
  await expect(page.locator('.detail .preview p')).toContainText('调研截止日期：' + deadline + '。')
  await expect(page.locator('.detail')).toContainText('模板日期已过，请先编辑草稿更新日期')
  await expect(page.getByRole('button', { name: '提交初审', exact: true })).toHaveCount(0)
  await expect(page.getByRole('button', { name: '编辑草稿', exact: true })).toBeEnabled()
  expect(attempts).toHaveLength(2)
  expect(attempts[1]).toEqual({ ...attempts[0], status: 200 })
  expect(await page.evaluate(() => JSON.stringify(sessionStorage))).not.toContain(attempts[0].key)

  // Editing other fields is allowed when preserving the expired snapshot.
  await page.getByRole('button', { name: '编辑草稿', exact: true }).click()
  await expect(date).toHaveValue(deadline)
  await expect(page.locator('#new-task .preview')).toContainText('原稿日期已过')
  await expect(page.locator('#new-task .valid-until')).toHaveCount(0)
  await page.locator('#title').fill('过期原稿更名')
  const save = page.getByRole('button', { name: '保存修改', exact: true })
  await expect(save).toBeEnabled()
  await date.fill('2099-01-01')
  await expect(save).toBeDisabled()
  await date.fill(deadline)
  await expect(save).toBeEnabled()
  const [edit] = await Promise.all([
    page.waitForRequest('**/api/tasks/' + attempts[0].id + '/edit'),
    save.click(),
  ])
  expect(edit.postDataJSON()).not.toHaveProperty('variables')
  await expect(page.locator('.detail .preview p')).toContainText('调研截止日期：' + deadline + '。')
  await expect(page.getByRole('button', { name: '提交初审', exact: true })).toHaveCount(0)
})

test('a pending V1 survey can be checked without inventing a deadline for the original request', async ({ page }) => {
  const data = { title: '旧版调研创建结果核对', templateId: 'survey', recipients: ['demo-205'] }
  const legacyKey = 'relaydesk.pending-create.v1.' + createHash('sha256').update(JSON.stringify(data)).digest('hex')
  const requestId = randomUUID()
  await page.goto('/')
  await page.evaluate(({ key, value }) => sessionStorage.setItem(key, value), { key: legacyKey, value: requestId })
  await page.reload()
  await page.getByRole('button', { name: '新建任务', exact: true }).click()
  await page.locator('#template').selectOption(data.templateId)
  await page.locator('#title').fill(data.title)
  await page.locator('#recipients').fill(data.recipients[0])
  await expect(page.locator('#template-date')).toHaveValue('')

  // The current service cannot create a V1 survey. Replay an old response using the seeded V1 copy.
  const old: Task = await (await page.request.get('/api/tasks/RD-1002')).json()
  const replay = {
    ...old, id: randomUUID(), title: data.title, version: 1, status: 'DRAFT', updatedAt: old.createdAt,
    receipts: [{ recipient: data.recipients[0], status: 'WAITING' }],
    events: [{ action: 'CREATE', actor: 'AUTHOR', at: old.createdAt, note: '' }],
  }
  await page.route('**/api/tasks', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    await route.fulfill({ status: 200, json: replay })
  })
  // The fake V1 record exists only in this test, so its read must match its replay.
  await page.route('**/api/tasks/' + replay.id + '/family', route => route.fulfill({ json: [replay] }))
  const [check] = await Promise.all([
    page.waitForRequest(r => r.method() === 'POST' && r.url().endsWith('/api/tasks')),
    page.getByRole('button', { name: '核对旧请求', exact: true }).click(),
  ])
  expect(check.headers()['idempotency-key']).toBe(requestId)
  expect(check.headers()['x-relay-actor']).toBe('AUTHOR')
  expect(check.postDataJSON()).toEqual(data)
  await expect(page.locator('.detail .task-id')).toHaveText(replay.id)
  await expect(page.locator('.detail .preview p')).toHaveText(old.content)
  await expect(page.locator('.detail .template-version')).toContainText('V1')
  expect(await page.evaluate(key => sessionStorage.getItem(key), legacyKey)).toBeNull()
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

for (const replay of [false, true]) {
  test('a startup rejection preserves input and only keeps a previously uncertain key · ' + (replay ? 'replay' : 'first attempt'),
    async ({ page }) => {
      const title = '启动核对 ' + randomUUID()
      const keys: string[] = []
      const message = '服务正在恢复历史任务，请稍后重试。'
      const check = page.getByRole('button', { name: '核对旧请求', exact: true })
      await page.route('**/api/tasks', async route => {
        if (route.request().method() !== 'POST') return route.continue()
        keys.push(route.request().headers()['idempotency-key'])
        if (replay && keys.length === 1) {
          expect((await route.fetch()).status()).toBe(201)
          return route.abort()
        }
        if (keys.length === (replay ? 2 : 1)) {
          return route.fulfill({ status: 503, json: { code: 'SERVICE_STARTING', message } })
        }
        const response = await route.fetch()
        expect(response.status()).toBe(replay ? 200 : 201)
        return route.fulfill({ response })
      })

      await page.goto('/')
      await submitDraft(page, title)
      if (replay) await check.click()
      await expect(page.locator('dialog [role=alert]')).toContainText(message)
      await expect(page.locator('dialog [role=alert]')).not.toContainText('创建结果未确认')
      await expect(page.locator('#title')).toHaveValue(title)
      await expect(page.locator('#recipients')).toHaveValue('demo-317, demo-318')
      const pending = await page.evaluate(() => JSON.stringify(sessionStorage))
      if (replay) {
        expect(pending).toContain(keys[0])
        await check.click()
        await expect(page.locator('dialog .task-id')).toBeVisible()
        expect(keys).toEqual([keys[0], keys[0], keys[0]])
      } else {
        expect(pending).not.toContain(keys[0])
        await expect(check).toHaveCount(0)
        await page.getByRole('button', { name: '创建草稿', exact: true }).click()
        await expect(page.locator('dialog .task-id')).toBeVisible()
        expect(keys).toHaveLength(2)
        expect(keys[1]).not.toBe(keys[0])
      }
      expect(await page.evaluate(() => JSON.stringify(sessionStorage))).not.toContain(keys[0])
    })
}
