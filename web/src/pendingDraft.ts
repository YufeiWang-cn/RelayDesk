import type { Actor } from './actors'

// One entry per unacknowledged create. Keep no draft fields in browser storage.
const memory = new Map<string, string>()
const prefix = 'relaydesk.pending-create.v1.'

export async function beginDraftRequest(actor: Actor, body: { title: string, templateId: string, recipients: string[] }) {
  // Keep the original AUTHOR namespace so pre-upgrade retries can still be reconciled.
  const bytes = new TextEncoder().encode(JSON.stringify(actor === 'AUTHOR' ? body : [actor, body]))
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  const slot = prefix + Array.from(digest, byte => byte.toString(16).padStart(2, '0')).join('')
  let key = memory.get(slot)
  let persisted = false
  try {
    const stored = sessionStorage.getItem(slot)
    if (stored && /^[0-9a-f-]{36}$/i.test(stored)) key ??= stored
    key ??= crypto.randomUUID()
    // Record before POST so a reload during the request is recoverable too.
    sessionStorage.setItem(slot, key)
    persisted = true
  } catch {
    // Some browsers disable storage or reject writes when the quota is full.
    key ??= crypto.randomUUID()
  }
  memory.set(slot, key)
  return { slot, key, persisted }
}

export function finishDraftRequest({ slot, key }: { slot: string, key: string }) {
  if (memory.get(slot) === key) memory.delete(slot)
  try {
    if (sessionStorage.getItem(slot) === key) sessionStorage.removeItem(slot)
  } catch {
    // Closing a successful request must not depend on storage availability.
  }
}
