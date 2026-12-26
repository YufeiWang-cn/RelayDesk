import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { actorHeaders, advanceTask, createDraft, detailActor, topActor, type Actor } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const hint = (page: Page) => page.locator('dialog[open] .actor-hint')

async function currentTask(page: Page): Promise<Task> {
  const id = await page.locator('dialog .task-id').innerText()
  const response = await page.request.get('/api/tasks/' + id)
  expect(response.status()).toBe(200)
  return response.json()
}

async function expectDenied(page: Page, actor: Actor, ...actions: string[]) {
  const before = await currentTask(page)
  for (const action of actions) {
    const response = await page.request.post('/api/tasks/' + before.id + '/actions', {
      headers: actorHeaders(actor),
      data: { action, version: before.version, ...(action === 'REJECT' ? { note: '请核对内容' } : {}) },
    })
    expect(response.status(), actor + ' / ' + action).toBe(403)
  }
  expect(await currentTask(page)).toEqual(before)
}

async function confirmAction(page: Page, label: string, stage: string) {
  await button(page, label).click()
  await expect(detailActor(page)).toBeDisabled()
  await button(page, '确认' + label).click()
  await expect(page.locator('.detail-title')).toContainText(stage)
}

test('mobile · even an administrator cannot review or reject their own task at either stage', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await page.goto('/')
  const identity = topActor(page)
  await expect(identity).toHaveValue('AUTHOR')
  await expect(button(page, '新建任务')).toBeEnabled()
  await identity.selectOption('REVIEWER')
  await expect(button(page, '新建任务')).toHaveCount(0)
  await identity.selectOption('ADMIN')
  await expect(identity).toBeInViewport()
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(360)

  await button(page, '新建任务').click()
  await page.locator('#title').fill('管理员创建的任务')
  await page.locator('#recipients').fill('demo-015')
  await button(page, '创建草稿').click()
  const actor = detailActor(page)
  await expect(actor).toHaveValue('ADMIN')
  await confirmAction(page, '提交初审', '待初审')
  await expect(hint(page)).toContainText('不能审核自己创建的任务')
  await expect(button(page, '初审通过')).toHaveCount(0)
  await expect(button(page, '驳回')).toHaveCount(0)
  await expect(button(page, '取消任务')).toBeEnabled()
  await expect(actor).toBeInViewport()
  const dialog = page.getByRole('dialog', { name: '任务详情' })
  expect(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true)
  await expectDenied(page, 'ADMIN', 'APPROVE', 'REJECT')

  await actor.selectOption('REVIEWER')
  await confirmAction(page, '初审通过', '待复核')
  await actor.selectOption('ADMIN')
  await expect(hint(page)).toContainText('不能审核自己创建的任务')
  await expect(button(page, '复核通过')).toHaveCount(0)
  await expect(button(page, '驳回')).toHaveCount(0)
  await expectDenied(page, 'ADMIN', 'CONFIRM', 'REJECT')

  await actor.selectOption('VERIFIER')
  await confirmAction(page, '复核通过', '待发送')
  await expect(page.locator('.timeline .event-actor')).toHaveText(['管理员', '管理员', '初审员', '复核员'])
  await actor.selectOption('AUTHOR')
  await expect(button(page, '模拟发送')).toHaveCount(0)
  await expect(button(page, '定时发送')).toHaveCount(0)
  await expect(button(page, '取消任务')).toHaveCount(0)
  await expectDenied(page, 'AUTHOR', 'DISPATCH', 'CANCEL')
  await actor.selectOption('ADMIN')
  await expect(button(page, '模拟发送')).toBeEnabled()
  await expect(button(page, '定时发送')).toBeEnabled()
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await expect(identity).toHaveValue('ADMIN')
  await page.reload()
  await expect(identity).toHaveValue('AUTHOR')
})

test('an administrator who approved once cannot verify or reject, but can cancel for another creator', async ({ page }) => {
  const draft = await createDraft(page.request, 'admin-first-review', {
    title: '审批分离与管理员取消', templateId: 'arrival', recipients: ['demo-014'],
  })
  const task = await advanceTask(page.request, draft, 'SUBMIT')
  await page.goto('/')
  await page.getByRole('searchbox').fill(task.id)
  await button(page, '查看 ' + task.title).click()
  await expect(hint(page)).toContainText('初审员')
  await expect(button(page, '初审通过')).toHaveCount(0)
  await expectDenied(page, 'AUTHOR', 'APPROVE', 'REJECT')

  const actor = detailActor(page)
  await actor.selectOption('ADMIN')
  await button(page, '初审通过').click()
  await expect(actor).toBeDisabled()

  // Keep the request in flight so that a fast local response cannot mask an unlocked selector.
  const path = '**/api/tasks/' + task.id + '/actions'
  let release!: () => void
  const gate = new Promise<void>(resolve => { release = resolve })
  await page.route(path, async route => {
    await gate
    await route.continue()
  }, { times: 1 })
  try {
    const [request] = await Promise.all([page.waitForRequest(path), button(page, '确认初审通过').click()])
    expect(request.headers()['x-relay-actor']).toBe('ADMIN')
    await expect(actor).toBeDisabled()
  } finally {
    release()
  }

  await expect(page.locator('.detail-title')).toContainText('待复核')
  await expect(hint(page)).toContainText('不能同时担任初审和复核')
  await expect(button(page, '复核通过')).toHaveCount(0)
  await expect(button(page, '驳回')).toHaveCount(0)
  await expectDenied(page, 'ADMIN', 'CONFIRM', 'REJECT')
  await actor.selectOption('VERIFIER')
  await confirmAction(page, '复核通过', '待发送')
  await actor.selectOption('ADMIN')
  await expect(button(page, '定时发送')).toHaveCount(0)
  await expect(button(page, '模拟发送')).toHaveCount(0)
  await expectDenied(page, 'ADMIN', 'DISPATCH')
  await confirmAction(page, '取消任务', '已取消')
  await expect(page.locator('.timeline .event-actor')).toHaveText(['创建人', '创建人', '管理员', '复核员', '管理员'])
  const saved = await currentTask(page)
  expect(saved.events.at(-1)).toMatchObject({ action: 'CANCEL', actor: 'ADMIN' })
})
