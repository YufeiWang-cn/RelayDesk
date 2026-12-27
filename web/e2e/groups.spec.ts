import { expect, test, type Page } from '@playwright/test'
import { actorHeaders } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
async function openForm(page: Page) {
  await page.goto('/')
  await button(page, '新建任务').click()
  await button(page, '常用分组').click()
  await expect(page.locator('#group-name')).toBeEnabled()
}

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
