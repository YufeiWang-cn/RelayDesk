import { createHash, randomUUID } from 'node:crypto'
import { expect, test, type Page } from '@playwright/test'
import { actorHeaders, createDraft } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
async function openForm(page: Page) {
  await page.goto('/')
  await button(page, '新建任务').click()
  await button(page, '常用分组').click()
  await expect(page.locator('#group-name')).toBeEnabled()
}

test('adding zero members preserves a lost create and retries with the same ordered unique request', async ({ page, request }) => {
  const saved = await request.post('/api/groups', {
    headers: actorHeaders('AUTHOR'), data: { name: '重复成员核对', recipients: ['demo-001'] },
  })
  expect(saved.status()).toBe(201)
  await openForm(page)
  await page.locator('#group-select').selectOption((await saved.json()).id)
  await page.locator('#template').selectOption('arrival')
  const title = '合并后核对 ' + randomUUID()
  await page.locator('#title').fill(title)
  const recipients = page.locator('#recipients')
  const create = button(page, '创建草稿')
  await recipients.fill(Array(101).fill('demo-001').join(', '))
  await expect(create).toBeDisabled()
  await button(page, '加入名单').click()
  await expect(page.locator('#group-tools')).toContainText('最多可输入 100 项')
  await expect(create).toBeDisabled()
  const raw = 'demo-020, demo-001, demo-020'
  await recipients.fill(raw)
  const writes: string[] = []
  await page.route('**/api/tasks', async route => {
    const req = route.request()
    if (req.method() !== 'POST') return route.continue()
    expect(req.postDataJSON().recipients).toEqual(['demo-020', 'demo-001'])
    writes.push(req.headers()['idempotency-key'])
    const response = await route.fetch()
    if (writes.length === 1) {
      expect(response.status()).toBe(201)
      return route.abort('failed')
    }
    expect(response.status()).toBe(200)
    await route.fulfill({ response })
  })
  await create.click()
  const check = button(page, '核对旧请求')
  await expect(check).toBeEnabled()
  await button(page, '加入名单').click()
  await expect(page.locator('#group-tools')).toContainText('新增 0 位')
  await expect(recipients).toHaveValue(raw)
  await expect(page.getByRole('alert')).toContainText('创建结果未确认')
  await expect(check).toBeEnabled()
  // The equivalent input still recovers this create even after a manual edit and reload.
  await page.reload()
  await button(page, '新建任务').click()
  await page.locator('#title').fill(title)
  await page.locator('#template').selectOption('arrival')
  await recipients.fill('demo-020, demo-001')
  await expect(check).toBeEnabled()
  await create.click()
  await expect(page.getByRole('dialog', { name: '任务详情' })).toBeVisible()
  expect(writes).toEqual([writes[0], writes[0]])
  const all = await (await request.get('/api/tasks')).json()
  expect(all.filter((t: { title: string }) => t.title === title)).toHaveLength(1)
})

test('a pre-upgrade duplicate request is replayed with the unmodified body', async ({ page, request }) => {
  const data = { title: '旧版重复项 ' + randomUUID(), templateId: 'arrival', recipients: ['demo-001', 'demo-001'] }
  const key = randomUUID()
  const original = await createDraft(request, key, data)
  const slot = 'relaydesk.pending-create.v1.' + createHash('sha256').update(JSON.stringify(data)).digest('hex')
  await page.goto('/')
  await page.evaluate(({ slot, key }) => sessionStorage.setItem(slot, key), { slot, key })
  await page.reload()
  await button(page, '新建任务').click()
  await page.locator('#title').fill(data.title)
  await page.locator('#template').selectOption(data.templateId)
  await page.locator('#recipients').fill(data.recipients.join(', '))
  const replay = page.waitForRequest(req => req.method() === 'POST' && req.url().endsWith('/api/tasks'))
  await button(page, '核对旧请求').click()
  expect((await replay).postDataJSON()).toEqual(data)
  expect((await replay).headers()['idempotency-key']).toBe(key)
  await expect(page.locator('.detail .task-id')).toHaveText(original.id)
  expect(await page.evaluate(slot => sessionStorage.getItem(slot), slot)).toBeNull()
})

test('lost group writes are followed by reads only, even when verification needs a retry', async ({ page }) => {
  await openForm(page)
  const recipients = page.locator('#recipients')
  const panel = page.locator('#group-tools')
  const name = '分组断网核对'
  await recipients.fill('demo-001')
  await page.locator('#group-name').fill(name)
  const calls: string[] = []
  let failRead = false
  await page.route('**/api/groups**', async route => {
    const method = route.request().method()
    calls.push(method)
    if (method === 'GET') return failRead ? route.abort('failed') : route.continue()
    const response = await route.fetch()
    expect(response.ok()).toBeTruthy()
    return route.abort('failed')
  })
  await button(page, '保存分组').click()
  await expect(panel).toContainText('已核对「' + name + '」')
  await expect(panel.locator('.members')).toHaveText('demo-001')
  await recipients.fill('demo-008')
  await button(page, '更新分组').click()
  await button(page, '确认更新').click()
  await expect(panel.locator('.members')).toHaveText('demo-008')
  await expect(panel).toContainText('已核对「' + name + '」')
  await expect(recipients).toHaveValue('demo-008')
  failRead = true
  await button(page, '删除分组').click()
  await button(page, '确认删除').click()
  await expect(panel.getByRole('alert')).toContainText('待核对')
  await expect(button(page, '更新分组')).toHaveCount(0)
  failRead = false
  await button(page, '重新加载').click()
  await expect(panel).toContainText('「' + name + '」已删除')
  await expect(panel.locator('.members')).toHaveCount(0)
  await expect(recipients).toHaveValue('demo-008')
  expect(calls).toEqual(['POST', 'GET', 'PUT', 'GET', 'DELETE', 'GET', 'GET'])
})

for (const interrupted of [false, true]) {
  test('a lost delete checks its own ID despite unrelated isolation · ' + (interrupted ? 'temporary failures' : 'missing'), async ({ page, request }) => {
    async function save(name: string, member: string) {
      const response = await request.post('/api/groups', {
        headers: actorHeaders('AUTHOR'), data: { name, recipients: [member] },
      })
      expect(response.status()).toBe(201)
      return response.json()
    }
    const healthy = await save('正常组 ' + Number(interrupted), 'demo-055')
    const target = await save('待删组 ' + Number(interrupted), 'demo-066')
    await openForm(page)
    const select = page.locator('#group-select')
    const panel = page.locator('#group-tools')
    await select.selectOption(target.id)
    const inputs = page.locator('#recipients')
    await inputs.fill('demo-044')
    await page.route('**/api/groups', async route => {
      const response = await route.fetch()
      return route.fulfill({ response, headers: { ...response.headers(), 'x-relay-isolated-count': '1' } })
    })
    let deletes = 0, reads = 0
    await page.route('**/api/groups/' + target.id + '**', async route => {
      if (route.request().method() === 'DELETE') {
        deletes++
        expect((await route.fetch()).status()).toBe(200)
        return route.abort('failed')
      }
      expect(route.request().method()).toBe('GET')
      reads++
      if (interrupted && reads === 1) return route.abort('failed')
      if (interrupted && reads === 2) return route.fulfill({ status: 409, json: { message: '已隔离' } })
      const response = await route.fetch()
      expect(response.status()).toBe(404)
      return route.fulfill({ response })
    })
    await button(page, '删除分组').click()
    await button(page, '确认删除').click()
    if (interrupted) {
      await expect(panel.getByRole('alert')).toContainText('删除结果待核对')
      await select.selectOption(healthy.id)
      await button(page, '加入名单').click()
      await expect(inputs).toHaveValue('demo-044, demo-055')
      await button(page, '重试核对').click()
      await expect(panel.getByRole('alert')).toContainText('数据异常，已隔离')
      await expect(select).toBeEnabled()
      await button(page, '重试核对').click()
    }
    await expect(panel).toContainText('「' + target.name + '」已删除')
    await expect(panel).toContainText('已隔离 1 条异常分组')
    await expect(button(page, '重试核对')).toHaveCount(0)
    await expect(inputs).toHaveValue(interrupted ? 'demo-044, demo-055' : 'demo-044')
    await select.selectOption(healthy.id)
    await expect(button(page, '更新分组')).toBeEnabled()
    await button(page, '加入名单').click()
    await expect(inputs).toHaveValue('demo-044, demo-055')
    expect(deletes).toBe(1)
    expect(reads).toBe(interrupted ? 3 : 1)
  })
}

test('an unchanged read after an uncertain group update keeps writes paused until checked', async ({ page, request }) => {
  const saved = await request.post('/api/groups', {
    headers: actorHeaders('AUTHOR'), data: { name: '未提交的更新', recipients: ['demo-011'] },
  })
  const group = await saved.json()
  await openForm(page)
  await page.locator('#group-select').selectOption(group.id)
  await page.locator('#recipients').fill('demo-022')
  let writes = 0
  await page.route('**/api/groups/' + group.id, route => {
    writes++
    return route.abort('failed')
  })
  await button(page, '更新分组').click()
  await button(page, '确认更新').click()
  const panel = page.locator('#group-tools')
  await expect(panel.getByRole('alert')).toContainText('待核对')
  await expect(button(page, '更新分组')).toBeDisabled()
  await expect(button(page, '加入名单')).toBeDisabled()
  await button(page, '重试核对').click()
  await expect(panel.locator('.members')).toHaveText('demo-011')
  await button(page, '按当前结果继续').click()
  await expect(button(page, '更新分组')).toBeEnabled()
  await expect(page.locator('#recipients')).toHaveValue('demo-022')
  expect(writes).toBe(1)
})

test('mobile · reuse a saved group, review changes and keep the task snapshot independent', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await openForm(page)
  const recipients = page.locator('#recipients')
  const result = page.locator('#group-tools [role=status]')
  await recipients.fill('demo-002, demo-013, demo-002')
  await page.locator('#group-name').fill('演练名单')
  await button(page, '保存分组').click()
  await expect(result).toContainText('已保存「演练名单」，共 2 位')
  await expect(page.getByRole('dialog')).toHaveAccessibleName('新建任务')
  await button(page, '取消').click()
  await openForm(page)
  await expect(page.locator('#group-select option:checked')).toContainText('演练名单')
  await page.locator('#title').fill('分组独立性测试')
  await recipients.fill('demo-005 demo-002')
  await button(page, '加入名单').click()
  await expect(recipients).toHaveValue('demo-005, demo-002, demo-013')
  await expect(result).toContainText('新增 1 位，重复 1 项')
  await expect(result).toContainText('1 位将被拦截')
  await button(page, '创建草稿').click()
  await button(page, '编辑草稿').click()
  await button(page, '常用分组').click()
  await recipients.fill('demo-055')
  await button(page, '更新分组').click()
  await expect(button(page, '保存修改')).toBeDisabled()
  await button(page, '确认更新').click()
  await expect(result).toContainText('已更新「演练名单」，共 1 位')
  await button(page, '删除分组').click()
  await button(page, '返回').click()
  await expect(page.locator('#group-tools .members')).toHaveText('demo-055')
  await button(page, '删除分组').click()
  await button(page, '确认删除').click()
  await expect(result).toContainText('已删除「演练名单」')
  await expect(recipients).toHaveValue('demo-055')
  await button(page, '取消').click()
  await button(page, '收件人与回执（3）').click()
  await expect(page.locator('.receipt code')).toHaveText(['demo-005', 'demo-002', 'demo-013'])
})

test('stale changes reload current members and an oversized merge leaves all input intact', async ({ page, request }) => {
  const created = await request.post('/api/groups', {
    headers: actorHeaders('AUTHOR'), data: { name: '容量演练', recipients: ['demo-111'] },
  })
  expect(created.status()).toBe(201)
  const group = await created.json()
  await openForm(page)
  await page.locator('#group-select').selectOption(group.id)
  const recipients = page.locator('#recipients')
  const input = Array.from({ length: 100 }, (_, i) => 'demo-' + (i + 200)).join(' ')
  await recipients.fill(input)
  await button(page, '加入名单').click()
  await expect(page.locator('#group-tools [role=alert]')).toContainText('超过 100 位上限')
  await expect(recipients).toHaveValue(input)
  await recipients.fill('demo-001')
  await button(page, '更新分组').click()
  const changed = await request.put('/api/groups/' + group.id, {
    headers: actorHeaders('ADMIN'),
    data: { version: group.version, recipients: ['demo-222'] },
  })
  expect(changed.status()).toBe(200)
  await button(page, '确认更新').click()
  await expect(page.locator('#group-tools [role=alert]')).toContainText('当前输入已保留')
  await expect(page.locator('#group-tools .members')).toHaveText('demo-222')
  await expect(recipients).toHaveValue('demo-001')
  await button(page, '加入名单').click()
  await expect(recipients).toHaveValue('demo-001, demo-222')
})

test('joining checks the displayed group version again, including after review and deletion', async ({ page, request }) => {
  const saved = await request.post('/api/groups', {
    headers: actorHeaders('AUTHOR'), data: { name: '加入前核对', recipients: ['demo-121'] },
  })
  expect(saved.status()).toBe(201)
  const group = await saved.json()
  const path = '/api/groups/' + group.id
  await openForm(page)
  await page.locator('#group-select').selectOption(group.id)
  const recipients = page.locator('#recipients')
  const warning = page.locator('#group-tools [role=alert]')
  await recipients.fill('demo-201')
  await page.locator('#group-name').fill('尚未保存的分组')

  const update = await request.put(path, {
    headers: actorHeaders('ADMIN'), data: { version: group.version, recipients: ['demo-122'] },
  })
  expect(update.status()).toBe(200)
  await button(page, '加入名单').click()
  await expect(warning).toContainText('分组已更新')
  await expect(page.locator('#group-tools .members')).toHaveText('demo-122')
  await expect(recipients).toHaveValue('demo-201')
  await expect(button(page, '创建草稿')).toBeDisabled()

  const again = await request.put(path, {
    headers: actorHeaders('ADMIN'), data: { version: (await update.json()).version, recipients: ['demo-123'] },
  })
  expect(again.status()).toBe(200)
  await button(page, '确认加入').click()
  await expect(page.locator('#group-tools .members')).toHaveText('demo-123')
  await expect(recipients).toHaveValue('demo-201')
  await button(page, '确认加入').click()
  await expect(recipients).toHaveValue('demo-201, demo-123')
  await expect(page.locator('#group-name')).toHaveValue('尚未保存的分组')

  await recipients.fill('demo-202')
  const removed = await request.delete(path + '?version=' + (await again.json()).version, {
    headers: actorHeaders('ADMIN'),
  })
  expect(removed.ok()).toBeTruthy()
  await button(page, '加入名单').click()
  await expect(warning).toContainText('已删除')
  await expect(recipients).toHaveValue('demo-202')
  await expect(page.locator('#group-tools .members')).toHaveCount(0)
  await expect(page.locator('#group-name')).toHaveValue('尚未保存的分组')
})

test('a failed membership check never appends cached recipients', async ({ page, request }) => {
  const saved = await request.post('/api/groups', {
    headers: actorHeaders('AUTHOR'), data: { name: '断网保护', recipients: ['demo-441'] },
  })
  expect(saved.status()).toBe(201)
  await openForm(page)
  await page.locator('#group-select').selectOption((await saved.json()).id)
  const recipients = page.locator('#recipients')
  await recipients.fill('demo-442')
  await page.route('**/api/groups/*', route => route.abort('failed'), { times: 1 })
  await button(page, '加入名单').click()
  await expect(page.locator('#group-tools [role=alert]')).toContainText('无法核对最新分组')
  await expect(recipients).toHaveValue('demo-442')
  await button(page, '加入名单').click()
  await expect(recipients).toHaveValue('demo-442, demo-441')
})

test('isolated groups are disclosed, joining checks only the chosen ID and repair restores the group', async ({ page, request }) => {
  const saved = await request.post('/api/groups', {
    headers: actorHeaders('AUTHOR'), data: { name: '分组数据核对', recipients: ['demo-551'] },
  })
  expect(saved.status()).toBe(201)
  const group = await saved.json()
  const path = '/api/groups/' + group.id
  let listRequests = 0
  await page.route('**/api/groups', async route => {
    listRequests++
    if (listRequests === 1) {
      return route.fulfill({ json: [group], headers: { 'X-Relay-Isolated-Count': '1' } })
    }
    return route.continue()
  })
  await openForm(page)
  const panel = page.locator('#group-tools')
  const recipients = page.locator('#recipients')
  await expect(panel).toContainText('已隔离 1 条异常分组')
  await recipients.fill('demo-552')
  await button(page, '加入名单').click()
  await expect(recipients).toHaveValue('demo-552, demo-551')
  await recipients.fill('demo-553')
  await page.route('**' + path, route => route.fulfill({ status: 409, json: { message: '分组数据异常' } }), { times: 1 })
  await button(page, '加入名单').click()
  await expect(panel.getByRole('alert')).toContainText('数据异常，已隔离')
  await expect(panel).toContainText('已隔离 2 条异常分组')
  await expect(panel.locator('.members')).toHaveCount(0)
  await expect(recipients).toHaveValue('demo-553')
  expect(listRequests).toBe(1)
  await button(page, '刷新分组').click()
  await expect(panel).not.toContainText('已隔离')
  await page.locator('#group-select').selectOption(group.id)
  await button(page, '加入名单').click()
  await expect(recipients).toHaveValue('demo-553, demo-551')
  expect(listRequests).toBe(2)
})
