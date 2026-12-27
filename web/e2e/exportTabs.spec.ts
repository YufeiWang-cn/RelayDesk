import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { expect, test, type Page } from '@playwright/test'
import type { Task } from '../src/relay'
import { advanceTask, createDraft, detailActor } from './actors'

const button = (page: Page, name: string) => page.getByRole('button', { name, exact: true })

async function openTask(page: Page, task: Task) {
  await page.goto('/')
  await page.getByRole('searchbox').fill(task.id)
  await button(page, '查看 ' + task.title).click()
  await expect(page.locator('dialog .task-id')).toHaveText(task.id)
}

test('a pending CSV download finishes while the user stays on the task history tab', async ({ page }) => {
  const task: Task = await (await page.request.get('/api/tasks/RD-1006')).json()
  await openTask(page, task)
  await button(page, '已拦截 1').click()
  const path = '/api/tasks/' + task.id + '/receipts.csv'
  let release!: () => void
  const hold = new Promise<void>(resolve => { release = resolve })
  await page.route('**' + path + '*', async route => {
    await hold
    await route.continue()
  })

  const history = page.locator('dialog .timeline')
  async function switchTabsDuringExport() {
    try {
      await Promise.all([
        page.waitForRequest('**' + path + '?status=BLOCKED'),
        button(page, '导出 CSV').click(),
      ])
      await button(page, '操作记录').click()
      await expect(history).toBeVisible()
      await expect(page.getByRole('status').filter({ hasText: '正在导出 已拦截 · 1 行' })).toBeVisible()
    } finally {
      release()
    }
  }
  const [file] = await Promise.all([page.waitForEvent('download'), switchTabsDuringExport()])
  await expect(history).toBeVisible()
  expect(file.suggestedFilename()).toBe('relaydesk-RD-1006-BLOCKED.csv')
  const rows = (await readFile(await file.path(), 'utf8')).split('\r\n')
  expect(rows.slice(1)).toEqual(['RD-1006,' + task.version + ',SMS,demo-013,BLOCKED,' + task.updatedAt, ''])
})

test('an administrator cannot reject an old initial review after a reviewer approves it in another tab', async ({ page, context }) => {
  const draft = await createDraft(page.request, randomUUID(), {
    title: '双页并发审批演练', templateId: 'arrival', recipients: ['demo-005'],
  })
  const pending = await advanceTask(page.request, draft, 'SUBMIT')
  const path = '/api/tasks/' + pending.id
  await openTask(page, pending)
  await detailActor(page).selectOption('REVIEWER')

  // Open the initial review decision before the other tab advances the task to the second review.
  const admin = await context.newPage()
  await openTask(admin, pending)
  await detailActor(admin).selectOption('ADMIN')
  await button(admin, '驳回').click()
  const note = '请核对演练名单'
  await admin.locator('#reason').fill(note)
  await page.bringToFront()
  await button(page, '初审通过').click()
  await button(page, '确认初审通过').click()
  await expect(page.locator('.detail-title .badge')).toHaveText('待复核')

  await admin.bringToFront()
  await expect(admin.locator('dialog .external-update')).toBeVisible()
  await expect(admin.locator('#reason')).toHaveValue(note)
  const [conflict] = await Promise.all([
    admin.waitForResponse(response => new URL(response.url()).pathname === path + '/actions'),
    button(admin, '确认驳回').click(),
  ])
  expect(conflict.request().headers()['x-relay-actor']).toBe('ADMIN')
  expect(conflict.request().postDataJSON()).toEqual({ action: 'REJECT', version: pending.version, note })
  expect(conflict.status()).toBe(409)
  await expect(admin.locator('dialog [role=alert]')).toContainText('版本')
  await expect(admin.locator('.detail-title .badge')).toHaveText('待复核')
  const saved: Task = await (await admin.request.get(path)).json()
  expect(saved).toMatchObject({ status: 'REVIEW', version: pending.version + 1 })
  expect(saved.events.slice(pending.events.length)).toEqual([expect.objectContaining({ action: 'APPROVE', actor: 'REVIEWER' })])
})
