import { expect, test } from '@playwright/test'
import { advanceTask } from './actors'
import type { Task } from '../src/relay'

test('undated historical event retries need a fresh confirmation for each planned send', async ({ page, request }) => {
  const button = (name: string) => page.getByRole('button', { name, exact: true })
  const box = page.locator('.event-check input')
  await page.goto('/')
  await page.getByRole('searchbox').fill('RD-1003')
  await button('查看 周末市集报名确认').click()
  await expect(page.locator('.undated-event')).toContainText('无法判断活动是否结束')
  await button('重试失败项').click()
  await expect(button('创建重试草稿')).toBeDisabled()
  await box.check()
  const [created] = await Promise.all([
    page.waitForResponse('**/RD-1003/retry-draft'), button('创建重试草稿').click(),
  ])
  expect(created.status()).toBe(201)
  expect(created.request().headers()['x-relay-event-confirmed']).toBe('true')
  const draft: Task = await created.json()
  expect(draft.variables).toEqual({})
  await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM')
  await page.reload()
  await page.getByRole('searchbox').fill(draft.id)
  await button('查看 ' + draft.title).click()
  await button('模拟发送').click()
  await expect(button('确认模拟发送')).toBeDisabled()
  await box.check()
  await expect(button('确认模拟发送')).toBeEnabled()
  await button('返回').click()
  await button('定时发送').click()
  await expect(box).not.toBeChecked()
  await box.check()
  await page.locator('#schedule-at').fill('2099-01-02T09:00')
  await expect(box).not.toBeChecked()
  await expect(button('确认定时发送')).toBeDisabled()
  await box.check()
  const [scheduled] = await Promise.all([
    page.waitForResponse('**/' + draft.id + '/schedule'), button('确认定时发送').click(),
  ])
  expect(scheduled.status()).toBe(200)
  expect(scheduled.request().headers()['x-relay-event-confirmed']).toBe('true')
  await expect(page.locator('.detail-title')).toContainText('已排期')
  await button('取消任务').click()
  await button('确认取消任务').click()
  await button('重新申请').click()
  await expect(button('确认重新申请')).toBeDisabled()
})
