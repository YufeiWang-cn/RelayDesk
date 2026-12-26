import { expect, type APIRequestContext, type Page } from '@playwright/test'
import type { Task } from '../src/relay'

export type Actor = 'AUTHOR' | 'REVIEWER' | 'VERIFIER' | 'ADMIN'

export const actorHeaders = (actor: Actor) => ({ 'X-Relay-Actor': actor })
export const topActor = (page: Page) => page.locator('.topbar select[aria-label="演示身份"]')
export const detailActor = (page: Page) => page.locator('dialog[open] select[aria-label="演示身份"]')

export async function createDraft(
  request: APIRequestContext,
  key: string,
  data: Pick<Task, 'title' | 'templateId'> & { recipients: string[], variables?: Record<string, string> },
): Promise<Task> {
  const response = await request.post('/api/tasks', {
    headers: { ...actorHeaders('AUTHOR'), 'Idempotency-Key': key },
    data,
  })
  expect(response.status()).toBe(201)
  return response.json()
}

// Standard path for API fixtures. Permission tests choose the acting identity explicitly.
const actorFor = {
  SUBMIT: 'AUTHOR', APPROVE: 'REVIEWER', CONFIRM: 'VERIFIER', DISPATCH: 'AUTHOR',
} as const

export async function advanceTask(request: APIRequestContext, task: Task, ...actions: (keyof typeof actorFor)[]) {
  for (const action of actions) {
    const response = await request.post('/api/tasks/' + task.id + '/actions', {
      headers: actorHeaders(actorFor[action]),
      data: { action, version: task.version },
    })
    expect(response.status()).toBe(200)
    task = await response.json()
  }
  return task
}
