import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import { advanceTask, createDraft } from './actors'
import type { Task } from '../src/relay'

const examples = [
  { templateId: 'arrival', temporary: 'demo-991', persistent: 'demo-993', causes: ['短信网关暂时繁忙', '手机号码已停用'] },
  { templateId: 'weekly', temporary: 'demo-992', persistent: 'demo-991', causes: ['邮件服务器暂时拒收', '邮箱地址不存在'] },
  { templateId: 'exhibition', temporary: 'demo-993', persistent: 'demo-992', causes: ['RCS 服务暂时不可用', '终端不支持 RCS'] },
]

for (const { templateId, temporary, persistent, causes } of examples) {
  test('channel simulation preserves the first cause after retry · ' + templateId, async ({ request, page }) => {
    const recipients = ['demo-991', 'demo-992', 'demo-993']
    const draft = await createDraft(request, randomUUID(), { title: '通道演练 ' + templateId, templateId, recipients })
    const first = await advanceTask(request, draft, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    const button = (name: string) => page.getByRole('button', { name, exact: true })
    const row = (id: string) => page.locator('.receipt').filter({ hasText: id })
    await page.goto('/')
    await page.getByRole('searchbox').fill(first.id)
    await button('查看 ' + first.title).click()
    await expect(page.locator('.failure-reason')).toHaveCount(2)
    await expect(row(temporary).locator('.failure-reason')).toHaveText(causes[0])
    await expect(row(persistent).locator('.failure-reason')).toHaveText(causes[1])
    await button('重试失败项').click()
    const [response] = await Promise.all([
      page.waitForResponse('**/' + first.id + '/retry-draft'), button('创建重试草稿').click(),
    ])
    expect(response.status()).toBe(201)
    const retry: Task = await response.json()
    expect(retry.receipts).toEqual(recipients.filter(id => id === temporary || id === persistent)
      .map(recipient => ({ recipient, status: 'WAITING' })))
    await advanceTask(request, retry, 'SUBMIT', 'APPROVE', 'CONFIRM', 'DISPATCH')
    await page.reload()
    await page.getByRole('searchbox').fill(retry.id)
    await button('查看 ' + retry.title).click()
    await expect(row(temporary).locator('.badge')).toHaveText('已送达')
    await expect(page.locator('.failure-reason')).toHaveText(causes[1])
    await expect(button('重试失败项')).toHaveCount(0)
    await button('查看原任务').click()
    await expect(row(temporary).locator('.failure-reason')).toHaveText(causes[0])
  })
}
