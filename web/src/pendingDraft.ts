import type { Actor } from './actors'

// One entry per unacknowledged create. Keep no draft fields in browser storage.
const memory = new Map<string, string>()
const prefix = 'relaydesk.pending-create.v1.'

interface DraftBody {
  title: string
  templateId: string
  recipients: string[]
  variables?: Record<string, string>
}

async function lookup(actor: Actor, body: DraftBody) {
  // Keep the original AUTHOR namespace so pre-upgrade retries can still be reconciled.
  const bytes = new TextEncoder().encode(JSON.stringify(actor === 'AUTHOR' ? body : [actor, body]))
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
  const slot = prefix + Array.from(digest, byte => byte.toString(16).padStart(2, '0')).join('')
  let key = memory.get(slot)
  let persisted = false
  try {
    const stored = sessionStorage.getItem(slot)
    if (stored && /^[0-9a-f-]{36}$/i.test(stored)) {
      key ??= stored
      persisted = key === stored
    }
  } catch {
    // The tab can still use the in-memory copy.
  }
  return { slot, key, persisted }
}

export async function findDraftRequest(actor: Actor, body: DraftBody) {
  const { slot, key, persisted } = await lookup(actor, body)
  return key ? { slot, key, persisted } : undefined
}

export async function beginDraftRequest(actor: Actor, body: DraftBody) {
  const previous = await lookup(actor, body)
  const { slot } = previous
  const key = previous.key ?? crypto.randomUUID()
  let persisted = previous.persisted
  try {
    // Record before POST so a reload during the request is recoverable too.
    sessionStorage.setItem(slot, key)
    persisted = true
  } catch {
    // Some browsers disable storage or reject writes when the quota is full.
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
