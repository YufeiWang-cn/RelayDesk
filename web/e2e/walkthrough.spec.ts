import { readFile } from 'node:fs/promises'
import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { detailActor, topActor } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const recipients = ['demo-001', 'demo-002', 'demo-010', 'demo-013', 'demo-025']

async function smsReport(page: Page): Promise<Record<string, string>> {
  await button(page, '投递分析').click()
  const sms = button(page, '筛选短信')
  await sms.click()
  await expect(sms).toHaveAttribute('aria-pressed', 'true')
  // Channel controls stay usable while a report is pending or unavailable.
  const report = page.locator('.delivery-insights[aria-busy="false"]')
  await expect(report.getByRole('region', { name: '送达概览' })).toContainText('短信 ·')
  return report.evaluate(root => Object.fromEntries(Array.from(root.querySelectorAll('[data-metric]'),
    node => [node.getAttribute('data-metric')!, node.textContent!.trim()])))
}

// Compare against the live report so this walkthrough also works alongside other completed tasks.
function checkImpact(before: Record<string, string>, after: Record<string, string>, recovered: 0 | 1) {
  const changes = {
    tasks: 1, attempted: 4, blocked: 1, delivered: 3, failed: 1, recovered, remaining: 1 - recovered,
    retryTasks: recovered, retryAttempted: recovered, retryDelivered: recovered, retryFailed: 0,
  }
  for (const [metric, delta] of Object.entries(changes)) {
    expect(Number(after[metric]) - Number(before[metric]), metric).toBe(delta)
  }
  const attempted = Number(before.attempted) + 4
  const delivered = Number(before.delivered) + 3
  expect(after.firstRate).toBe((100 * delivered / attempted).toFixed(1) + '%')
  expect(after.rate).toBe((100 * (delivered + Number(before.recovered) + recovered) / attempted).toFixed(1) + '%')
}

async function approveAndSend(page: Page, waiting: number, blocked: number): Promise<Task> {
  const total = waiting + blocked
  const confirm = page.locator('dialog .confirm')
  for (const [actor, action, stage] of [
    ['AUTHOR', '提交初审', '待初审'],
    ['REVIEWER', '初审通过', '待复核'],
    ['VERIFIER', '复核通过', '待发送'],
  ] as const) {
    await detailActor(page).selectOption(actor)
    await button(page, action).click()
    if (actor === 'VERIFIER') await expect(confirm).toContainText('可投递 ' + waiting + ' 位，已拦截 ' + blocked + ' 位')
    await button(page, '确认' + action).click()
    await expect(page.locator('.detail-title')).toContainText(stage)
  }

  await detailActor(page).selectOption('AUTHOR')
  await button(page, '收件人与回执（' + total + '）').click()
  const filters = page.locator('.receipt-filters')
  await expect(filters.getByText('待发送 ' + waiting, { exact: true })).toBeVisible()
  await expect(filters.getByText('已拦截 ' + blocked, { exact: true })).toBeVisible()
  await button(page, '模拟发送').click()
  await expect(confirm).toContainText('确认向 ' + waiting + ' 位虚拟收件人模拟投递？已拦截 ' + blocked + ' 位')
  await button(page, '确认模拟发送').click()
  await expect(page.locator('.detail-title')).toContainText('已完成')
  await button(page, '操作记录').click()
  await expect(page.locator('.timeline .event-actor')).toHaveText(['创建人', '创建人', '初审员', '复核员', '创建人'])
  await button(page, '收件人与回执（' + total + '）').click()
  const id = await page.locator('dialog .task-id').innerText()
  const response = await page.request.get('/api/tasks/' + id)
  expect(response.status()).toBe(200)
  return response.json()
}

async function exportOne(page: Page, task: Task, status: 'FAILED' | 'DELIVERED') {
  const label = status === 'FAILED' ? '发送失败' : '已送达'
  await button(page, label + ' 1').click()
  await expect(page.locator('.receipt code')).toHaveText(['demo-010'])
  await expect(page.locator('.receipt-export')).toContainText(label + ' · 1 行')
  const [file] = await Promise.all([page.waitForEvent('download'), button(page, '导出 CSV').click()])
  expect(file.suggestedFilename()).toBe('relaydesk-' + task.id + '-' + status + '.csv')
  const bytes = await readFile(await file.path())
  expect(bytes.toString('utf8').split('\r\n')).toEqual([
    '\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,投递完成时间(UTC)',
    [task.id, task.version, 'SMS', 'demo-010', status, task.updatedAt].join(','),
    '',
  ])
  return bytes
}

test('README · five recipients, one failed SMS, one recovery and two independent audit trails', async ({ page }) => {
  test.setTimeout(60_000)
  await page.goto('/')
  const before = await smsReport(page)
  await button(page, '群发任务').click()
  await expect(topActor(page)).toHaveValue('AUTHOR')
  await button(page, '新建任务').click()
  await page.locator('#title').fill('周末到站提醒')
  await page.locator('#template').selectOption({ label: '短信 · 包裹到站提醒' })
  await button(page, '填入示例').click()
  const input = page.locator('#recipients')
  await expect(input).toHaveValue(recipients.join(', '))
  await input.fill((await input.inputValue()) + ', demo-001')
  await expect(page.locator('form .summary')).toContainText('共 5 位收件人，已合并 1 项重复编号，其中 1 位将被拦截')
  await button(page, '创建草稿').click()
  await expect(page.locator('.detail-title')).toContainText('草稿')
  await button(page, '收件人与回执（5）').click()
  await expect(page.locator('.receipt code')).toHaveText(recipients)
  await expect(page.locator('.receipt .badge')).toHaveText(['待发送', '待发送', '待发送', '已拦截', '待发送'])

  const original = await approveAndSend(page, 4, 1)
  expect(original).toMatchObject({ title: '周末到站提醒', templateId: 'arrival', channel: 'SMS', status: 'COMPLETED' })
  await expect(page.locator('.receipt code')).toHaveText(recipients)
  await expect(page.locator('.receipt .badge')).toHaveText(['已送达', '已送达', '发送失败', '已拦截', '已送达'])
  const failedCsv = await exportOne(page, original, 'FAILED')
  await page.keyboard.press('Escape')
  checkImpact(before, await smsReport(page), 0)
  const unresolved = page.locator('.unresolved-row[data-task-id="' + original.id + '"]')
  await unresolved.getByRole('button', { name: '查看原任务 周末到站提醒', exact: true }).click()
  await button(page, '重试失败项').click()
  await expect(page.locator('dialog .confirm')).toContainText('仅为 1 位失败收件人')
  await button(page, '创建重试草稿').click()
  await expect(page.locator('.detail-title')).toContainText('草稿')
  await expect(page.locator('.detail .preview p')).toHaveText(original.content)
  await button(page, '收件人与回执（1）').click()
  await expect(page.locator('.receipt code')).toHaveText(['demo-010'])

  const retry = await approveAndSend(page, 1, 0)
  expect(retry.id).not.toBe(original.id)
  expect(retry).toMatchObject({ sourceTaskId: original.id, content: original.content, channel: original.channel })
  await exportOne(page, retry, 'DELIVERED')
  await button(page, '查看原任务').click()
  await expect(page.locator('dialog .task-id')).toHaveText(original.id)
  expect(await exportOne(page, original, 'FAILED')).toEqual(failedCsv)
  expect(await (await page.request.get('/api/tasks/' + original.id)).json()).toEqual(original)

  await page.reload()
  checkImpact(before, await smsReport(page), 1)
  await expect(unresolved).toHaveCount(0)
})
