import { expect, test, type Page } from '@playwright/test'
import type { Task, Template } from '../src/relay'
import { actorHeaders, createDraft, detailActor } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const search = (page: Page) => page.getByRole('searchbox')
if (process.env.CAPTURE_DOCS) test.use({ deviceScaleFactor: 2 })

async function approveDraft(page: Page) {
  for (const [actor, action, stage] of [
    ['AUTHOR', '提交初审', '待初审'],
    ['REVIEWER', '初审通过', '待复核'],
    ['VERIFIER', '复核通过', '待发送'],
  ] as const) {
    await detailActor(page).selectOption(actor)
    await button(page, action).click()
    await button(page, '确认' + action).click()
    await expect(page.locator('.detail-title')).toContainText(stage)
  }
  await detailActor(page).selectOption('AUTHOR')
}

test('desktop · filters, detail and template navigation', async ({ page }) => {
  await page.goto('/')
  const rows = page.locator('tbody tr')
  await expect(rows).toHaveCount(8)
  if (process.env.CAPTURE_DOCS) {
    // Both README images use the same seeded tasks, clock and viewport.
    const snapshot = () => rows.evaluateAll(items => items.map(row => [
      '.task-title small', '.task-count', '.task-stage .badge', '.task-time',
    ].map(selector => {
      const cell = row.querySelector(selector)!
      return selector.endsWith('.badge') ? cell.className : cell.textContent!.replace(/\D/g, '')
    })))
    const before = await snapshot()
    await expect(rows.locator('.task-title small')).toHaveText(
      Array.from({ length: 8 }, (_, i) => 'RD-' + (1008 - i)))
    const capture = async (name: string) => {
      await page.mouse.move(0, 0)
      await page.evaluate(() => document.fonts.ready)
      await page.screenshot({ path: '../docs/images/' + name + '.png', fullPage: true, animations: 'disabled' })
    }
    await capture('console')
    await button(page, 'Switch to English').click()
    await expect(page.getByRole('heading', { name: 'Task list' })).toBeVisible()
    expect(await snapshot()).toEqual(before)
    await capture('console-en')
    await button(page, '切换到中文').click()
  }
  await page.getByRole('button', { name: /^待审核/ }).click()
  await expect(rows).toHaveCount(2)
  await search(page).fill('RD-1007')
  await expect(rows).toHaveCount(1)
  await button(page, '查看 社区新成员欢迎计划').click()
  await expect(page.locator('.timeline').getByText('初审通过', { exact: true })).toBeVisible()
  await page.keyboard.press('Escape')
  await button(page, '消息模板').click()
  await expect(page.locator('article')).toHaveCount(6)
  await search(page).fill('到站')
  await button(page, '使用模板').click()
  await expect(page.locator('#template')).toHaveValue('arrival')
})

test('draft · validation, review, delivery and receipts after refresh', async ({ page }) => {
  await page.goto('/')
  await button(page, '新建任务').click()
  await page.locator('#title').fill('回执验证')
  const recipients = page.locator('#recipients')
  await recipients.fill('demo-013, demo-099')
  await expect(button(page, '创建草稿')).toBeDisabled()
  await recipients.fill('demo-001, demo-010，demo-013 demo-001')
  await expect(page.getByText('，已合并 1 项重复编号')).toBeVisible()
  await button(page, '创建草稿').click()
  await approveDraft(page)
  await button(page, '模拟发送').click()
  await expect(page.getByText(/确认向 2 位虚拟收件人模拟投递/)).toBeVisible()
  await button(page, '确认模拟发送').click()
  await expect(page.locator('.receipt')).toHaveCount(3)
  await page.reload()
  await button(page, '查看 回执验证').click()
  const receipts = page.locator('.receipt')
  await expect(receipts).toHaveText([/demo-001.*已送达/, /demo-010.*发送失败/, /demo-013.*已拦截/])
  await button(page, '发送失败 1').click()
  await expect(receipts).toHaveCount(1)
  await button(page, '操作记录').click()
  await expect(page.locator('.timeline li')).toHaveCount(5)
  await expect(page.locator('.timeline .event-actor')).toHaveText(['创建人', '创建人', '初审员', '复核员', '创建人'])
})

test('a concurrent review refreshes the stale dialog without overwriting the winner', async ({ page, request }) => {
  await page.goto('/')
  await button(page, '查看 周末影像展 · 首场邀请').click()
  await detailActor(page).selectOption('REVIEWER')
  const review = await request.post('/api/tasks/RD-1008/actions', {
    headers: actorHeaders('REVIEWER'),
    data: { action: 'APPROVE', version: 2 },
  })
  expect(review.status()).toBe(200)
  await button(page, '初审通过').click()
  await button(page, '确认初审通过').click()
  await expect(page.getByRole('alert')).toContainText('核对最新状态')
  await expect(page.locator('.detail-title')).toContainText('待复核')
  await detailActor(page).selectOption('VERIFIER')
  await expect(button(page, '复核通过')).toBeVisible()
  await expect(page.locator('.timeline li')).toHaveCount(3)
})

test('mobile · no horizontal overflow and a rejection needs a reason', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/')
  await search(page).fill('RD-1007')
  await expect(page.locator('tbody tr')).toHaveCount(1)
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  await button(page, '查看 社区新成员欢迎计划').click()
  await detailActor(page).selectOption('VERIFIER')
  await button(page, '驳回').click()
  await button(page, '确认驳回').click()
  await expect(page.getByRole('alert')).toContainText('驳回意见')
  await page.locator('#reason').fill('\u200b\u00a0\u2800')
  await button(page, '确认驳回').click()
  await expect(page.getByRole('alert')).toContainText('可见的驳回意见')
  await expect(page.locator('.detail-title')).toContainText('待复核')
  await page.locator('#reason').fill('请核对模板')
  await button(page, '确认驳回').click()
  await expect(page.locator('.timeline')).toContainText('请核对模板')
  await expect(page.locator('.detail-title')).toContainText('已驳回')
  await button(page, '收件人与回执（32）').click()
  await expect(button(page, '未投递 31')).toBeVisible()
  await expect(button(page, '已拦截 1')).toBeVisible()
  await expect(page.locator('.receipts')).not.toContainText('待发送')
})

test('retry · reapprove failed recipients only and preserve both histories', async ({ page }) => {
  await page.goto('/')
  await search(page).fill('RD-1006')
  await button(page, '查看 自提点到站通知').click()
  await button(page, '重试失败项').click()
  await expect(page.locator('.confirm')).toContainText('仅为 8 位失败收件人')
  await button(page, '创建重试草稿').click()
  await expect(page.locator('.task-source')).toContainText('自提点到站通知')
  await expect(button(page, '编辑草稿')).toHaveCount(0)
  await expect(page.locator('.detail-title')).toContainText('草稿')
  await expect(page.locator('.timeline li')).toHaveCount(1)
  await button(page, '收件人与回执（8）').click()
  await expect(page.locator('.receipt code')).toHaveText([
    'demo-010', 'demo-020', 'demo-030', 'demo-040', 'demo-050', 'demo-060', 'demo-070', 'demo-080',
  ])
  await approveDraft(page)
  await button(page, '模拟发送').click()
  await button(page, '确认模拟发送').click()
  await expect(button(page, '已送达 4')).toBeVisible()
  await expect(button(page, '发送失败 4')).toBeVisible()
  await expect(button(page, '重试失败项')).toHaveCount(0)
  await button(page, '查看原任务').click()
  await expect(button(page, '发送失败 8')).toBeVisible()
  await expect(button(page, '已拦截 1')).toBeVisible()
  await page.reload()
  await search(page).fill('RD-1006')
  await button(page, '查看 自提点到站通知').click()
  await button(page, '查看重试任务').click()
  await expect(button(page, '已送达 4')).toBeVisible()
})

test('mobile draft · edit in place, cancel, save and submit', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await page.goto('/')
  await search(page).fill('RD-1005')
  await button(page, '查看 影像展第二场预约').click()
  await button(page, '编辑草稿').click()
  await expect(page.locator('#template')).toHaveValue('exhibition')
  await expect(page.locator('#recipients')).toHaveValue(/demo-001.*demo-012/)
  await page.locator('#title').fill('放弃的改名')
  await button(page, '取消').click()
  await expect(page.locator('.detail-title')).toContainText('影像展第二场预约')
  await button(page, '编辑草稿').click()
  await page.locator('#title').fill('更新后的预约')
  await page.locator('#template').selectOption('weekly')
  await page.locator('#recipients').fill('demo-013')
  await expect(button(page, '保存修改')).toBeDisabled()
  await page.locator('#recipients').fill('demo-013, demo-021, demo-021')
  await button(page, '保存修改').click()
  await expect(page.locator('.detail-title')).toContainText('更新后的预约')
  await expect(page.locator('.detail .preview')).toContainText('每周精选周报')
  await expect(page.locator('.timeline li')).toHaveCount(2)
  await expect(page.locator('.timeline')).toContainText('已修改任务名称、消息模板、收件人')
  await button(page, '收件人与回执（2）').click()
  await expect(page.locator('.receipt')).toHaveText([/demo-013.*已拦截/, /demo-021.*待发送/])
  await button(page, '提交初审').click()
  await button(page, '确认提交初审').click()
  await expect(page.locator('.detail-title')).toContainText('待初审')
  await expect(button(page, '编辑草稿')).toHaveCount(0)
  await page.reload()
  await search(page).fill('RD-1005')
  await expect(page.locator('tbody tr')).toContainText('更新后的预约')
})

test('concurrent draft edits retain unsaved input without overwriting the newer version', async ({ page, request }) => {
  const draft = await createDraft(request, 'edit-conflict', {
    title: '并发修改', templateId: 'welcome', recipients: ['demo-001'],
  })
  await page.goto('/')
  await button(page, '查看 并发修改').click()
  await button(page, '编辑草稿').click()
  await page.locator('#title').fill('未保存的标题')
  const updated = await request.post('/api/tasks/' + draft.id + '/edit', {
    headers: actorHeaders('AUTHOR'),
    data: { title: '先保存的标题', templateId: 'welcome', recipients: ['demo-002'], version: draft.version },
  })
  expect(updated.status()).toBe(200)
  await button(page, '保存修改').click()
  await expect(page.getByRole('alert')).toContainText('本次输入已保留')
  await expect(page.locator('#title')).toHaveValue('未保存的标题')
  await expect(button(page, '保存修改')).toBeDisabled()
  await button(page, '返回核对最新任务').click()
  await expect(page.locator('.detail-title')).toContainText('先保存的标题')
  await button(page, '编辑草稿').click()
  await expect(page.locator('#recipients')).toHaveValue('demo-002')
})

test('revision · add the requested survey deadline without rewriting the rejected V1 task', async ({ page, request }) => {
  const original: Task = await (await request.get('/api/tasks/RD-1002')).json()
  expect(original).toMatchObject({ templateId: 'survey', templateVersion: 1, status: 'REJECTED' })
  expect(original.variables).toEqual({})
  const templates: Template[] = await (await request.get('/api/templates')).json()
  const survey = templates.find(template => template.id === 'survey')!
  expect(survey).toMatchObject({ version: 2, dateVariable: { key: 'deadline', label: '调研截止日期' } })
  const deadline = '2099-12-31'
  const revisedContent = survey.content + '调研截止日期：' + deadline + '。'

  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/')
  await search(page).fill('RD-1002')
  await button(page, '查看 体验日满意度调研').click()
  await expect(page.locator('.detail .preview p')).toHaveText(original.content)
  await expect(page.locator('.detail .template-version')).toContainText('V1')
  await button(page, '修订草稿').click()
  const reason = '请在邀请中补充调研截止日期。'
  await expect(page.locator('.confirm .rejection-note')).toContainText(reason)
  await button(page, '创建修订草稿').click()
  await expect(page.locator('.detail-title')).toContainText('草稿')
  await expect(page.locator('.task-source')).toContainText('RD-1002')
  await expect(page.locator('.timeline li')).toHaveCount(1)
  await expect(page.locator('.missing-deadline')).toContainText('请先编辑草稿，填写调研截止日期')
  await expect(button(page, '提交初审')).toHaveCount(0)
  const path = '/api/tasks/' + await page.locator('dialog .task-id').innerText()
  const draft: Task = await (await request.get(path)).json()
  const premature = await request.post(path + '/actions', {
    headers: actorHeaders('AUTHOR'), data: { action: 'SUBMIT', version: draft.version },
  })
  expect(premature.status()).toBe(409)
  expect(await (await request.get(path)).json()).toEqual(draft)

  await button(page, '编辑草稿').click()
  await expect(page.locator('form .rejection-note')).toContainText(reason)
  await expect(page.locator('#template')).toHaveValue('survey')
  await page.locator('#title').fill('调研邀请修订版')
  await expect(page.locator('#template-date')).toHaveValue('')
  await expect(button(page, '保存修改')).toBeDisabled()
  await page.locator('#template-date').fill(deadline)
  await expect(page.locator('form .preview p')).toHaveText(revisedContent)
  await button(page, '保存修改').click()
  await expect(page.locator('.detail .preview p')).toHaveText(revisedContent)
  await expect(page.locator('.detail .template-version')).toContainText('V2')
  await expect(page.locator('.missing-deadline')).toHaveCount(0)
  await button(page, '提交初审').click()
  await button(page, '确认提交初审').click()
  await expect(page.locator('.detail-title')).toContainText('待初审')
  const submitted: Task = await (await request.get(path)).json()
  expect(submitted).toMatchObject({
    revisionOf: original.id, templateId: 'survey', templateVersion: 2, content: revisedContent, status: 'PENDING',
  })
  expect(submitted.variables).toEqual({ deadline })
  expect(await (await request.get('/api/tasks/RD-1002')).json()).toEqual(original)

  await button(page, '查看上一版').click()
  await expect(page.locator('.detail-title')).toContainText('已驳回')
  await expect(page.locator('.detail .preview p')).toHaveText(original.content)
  await expect(page.locator('.timeline')).toContainText(reason)
  await expect(button(page, '修订草稿')).toHaveCount(0)
  await page.reload()
  await search(page).fill('RD-1002')
  await button(page, '查看 体验日满意度调研').click()
  await button(page, '查看修订任务').click()
  await expect(page.locator('.detail-title')).toContainText('调研邀请修订版')
  await expect(page.locator('.detail-title')).toContainText('待初审')
  await expect(page.locator('.timeline li')).toHaveCount(3)
  await detailActor(page).selectOption('REVIEWER')
  await button(page, '修订对比').click()
  const comparison = page.locator('.revision-comparison')
  await expect(comparison.locator('.before-content')).toHaveText(original.content)
  await expect(comparison.locator('.after-content')).toHaveText(revisedContent)
  await expect(comparison).toContainText('V1')
  await expect(comparison).toContainText('V2')
})
