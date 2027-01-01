import type { Actor } from './actors'
import type { Task, Template } from './relay'

// One entry per unacknowledged create. Keep no draft fields in browser storage.
const memory = new Map<string, string>()
const prefix = 'relaydesk.pending-create.v1.'

interface DraftBody {
  title: string
  templateId: string
  recipients: string[]
  variables?: Record<string, string>
}

async function lookupSlot(actor: Actor, body: DraftBody) {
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
  return { slot, key, persisted, body }
}

// TaskForm validates the original entry count first. New requests use the same
// ordered unique list for both the lookup and POST. Older keys require their exact body.
async function lookup(actor: Actor, body: DraftBody) {
  const recipients = [...new Set(body.recipients)]
  if (recipients.length === body.recipients.length) return lookupSlot(actor, body)
  const legacy = await lookupSlot(actor, body)
  return legacy.key ? legacy : lookupSlot(actor, { ...body, recipients })
}

export async function findDraftRequest(actor: Actor, body: DraftBody) {
  const found = await lookup(actor, body)
  return found.key ? { ...found, key: found.key, replay: true } : undefined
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
  return { slot, key, persisted, body: previous.body, replay: !!previous.key }
}

// Replaying a create returns the current task. Compare the effective input, ignoring
// duplicate recipients, receipt states and workflow changes since creation.
export function draftChanges(body: DraftBody, template: Template, content: string, task: Task) {
  const original = [...new Set(body.recipients)]
  const current = task.receipts.map(r => r.recipient)
  // Requests without a date for a now-dated template predate the V2 catalog.
  const version = template.dateVariable && !body.variables ? 1 : template.version
  const titleChanged = body.title !== task.title
  const templateChanged = template.id !== task.templateId || template.channel !== task.channel ||
    version !== (task.templateVersion ?? 1)
  const contentChanged = content !== task.content
  const recipientsChanged = original.length !== current.length || original.some((id, i) => current[i] !== id)
  const before = new Set(original)
  const after = new Set(current)
  const common = current.filter(id => before.has(id))
  return {
    changed: titleChanged || templateChanged || contentChanged || recipientsChanged,
    titleChanged, templateChanged, contentChanged,
    added: current.filter(id => !before.has(id)),
    removed: original.filter(id => !after.has(id)),
    reordered: original.filter(id => after.has(id)).some((id, i) => id !== common[i]),
    sides: [
      { label: '原请求', title: body.title, templateId: template.id, templateVersion: version,
        variables: body.variables, channel: template.channel, content, recipients: original },
      { label: '已存任务', title: task.title, templateId: task.templateId, templateVersion: task.templateVersion ?? 1,
        variables: task.variables, channel: task.channel, content: task.content, recipients: current },
    ],
  }
}

export function finishDraftRequest({ slot, key }: { slot: string, key: string }) {
  if (memory.get(slot) === key) memory.delete(slot)
  try {
    if (sessionStorage.getItem(slot) === key) sessionStorage.removeItem(slot)
  } catch {
    // Closing a successful request must not depend on storage availability.
  }
}
