import { channelIds, validRetryRecipients, type Channel, type Task } from './relay'
import { expiresAt } from './deliveryPolicy'
import { legacyFollowUp, readFollowUp, type FollowUp } from './followUp'

type Reference = Pick<Task, 'id' | 'channel' | 'title' | 'sourceTaskId'>
export type Report = ReturnType<typeof deliveryReport>
interface RecipientDelivery extends FollowUp { lastDeliveryId: string }
export interface Outstanding extends RecipientDelivery {
  task: Reference, failed: number, recovered: number, remaining: number,
  recipients: string[]
  recipientOverrides?: Record<string, RecipientDelivery>
}

function emptyTotals() {
  return { tasks: 0, attempted: 0, delivered: 0, failed: 0, blocked: 0, recovered: 0, remaining: 0 }
}

function emptyExpired() {
  return { tasks: 0, notSent: 0, blocked: 0 }
}

// Compatibility path for servers returning full task arrays instead of summaries.
export function deliveryReport(tasks: readonly Task[], channel: Channel | 'ALL' = 'ALL', isolated = 0,
                               utcDay = Math.floor(Date.now() / 86_400_000)) {
  const retry = { tasks: 0, attempted: 0, delivered: 0, failed: 0 }
  const entries: { task: Reference, notSent: number, blocked: number }[] = []
  const latest = new Map<string, Task>()
  const lastDelivery = new Map<string, string>()
  const failedRetries = new Map<string, string>()
  const blockedRetries = new Set<string>()
  const now = Date.now()
  const expired = { initial: emptyExpired(), retry: emptyExpired(), entries }
  // Index completed retries across all channels so channel comparisons stay independent of the filter.
  const retries = new Map(channelIds.map(id => [id, new Map<string, Set<string>>()] as const))
  for (const task of tasks) {
    if (task.sourceTaskId) {
      const key = task.channel + '/' + task.sourceTaskId
      if ((task.generation ?? 1) > (latest.get(key)?.generation ?? 0)) latest.set(key, task)
      if (task.status === 'COMPLETED' && !lastDelivery.has(key) &&
          task.receipts.some(r => r.status === 'DELIVERED' || r.status === 'FAILED')) lastDelivery.set(key, task.id)
    }
    const selected = channel === 'ALL' || task.channel === channel
    if (task.status === 'EXPIRED' && selected) {
      const notSent = task.receipts.filter(r => r.status === 'NOT_SENT').length
      const blocked = task.receipts.filter(r => r.status === 'BLOCKED').length
      const group = task.sourceTaskId ? expired.retry : expired.initial
      group.tasks++
      group.notSent += notSent
      group.blocked += blocked
      entries.push({ task, notSent, blocked })
    }
    if (task.status !== 'COMPLETED' || !task.sourceTaskId) continue
    const bySource = retries.get(task.channel)!
    const delivered = bySource.get(task.sourceTaskId) ?? new Set<string>()
    if (selected) retry.tasks++
    for (const receipt of task.receipts) {
      if (receipt.status === 'DELIVERED') {
        delivered.add(receipt.recipient)
        if (selected) retry.delivered++
      } else if (selected) {
        const key = task.channel + '/' + task.sourceTaskId + '/' + receipt.recipient
        if (receipt.status === 'FAILED') {
          retry.failed++
          if (!failedRetries.has(key)) failedRetries.set(key, task.id)
        } else if (receipt.status === 'BLOCKED') blockedRetries.add(key)
      }
    }
    bySource.set(task.sourceTaskId, delivered)
  }
  retry.attempted = retry.delivered + retry.failed

  const total = emptyTotals()
  const channels = channelIds.map(channel => ({ channel, ...emptyTotals() }))
  const unresolved: Outstanding[] = []
  for (const task of tasks) {
    if (task.status !== 'COMPLETED' || task.sourceTaskId) continue
    const retried = retries.get(task.channel)?.get(task.id)
    const recipients: string[] = []
    let delivered = 0, failed = 0, recovered = 0, blocked = 0
    for (const receipt of task.receipts) {
      if (receipt.status === 'BLOCKED') blocked++
      if (receipt.status === 'DELIVERED') delivered++
      if (receipt.status === 'FAILED') {
        failed++
        // Consume a match only once, even if a historical receipt was duplicated.
        if (retried?.delete(receipt.recipient)) recovered++
        else recipients.push(receipt.recipient)
      }
    }

    const remaining = failed - recovered
    const selected = channel === 'ALL' || task.channel === channel
    if (selected && remaining) {
      const key = task.channel + '/' + task.id
      const facts = {
        isolated: isolated > 0, sent: lastDelivery.has(key), latest: latest.get(key)?.status,
        bodyExpired: utcDay * 86_400_000 >= expiresAt(task), invalidRecipients: !validRetryRecipients(task),
      }
      const advice = legacyFollowUp(facts)
      const lastDeliveryId = lastDelivery.get(key) ?? task.id
      const recipientOverrides: Record<string, RecipientDelivery> = {}
      if (lastDelivery.has(key)) for (const id of recipients) {
        const member = key + '/' + id
        const actual = failedRetries.get(member) ?? task.id
        if (actual === lastDeliveryId) continue
        const reason = failedRetries.has(member) ? advice
          : legacyFollowUp(facts, blockedRetries.has(member) ? 'memberBlocked' : 'memberSkipped')
        recipientOverrides[id] = { lastDeliveryId: actual, ...reason }
      }
      unresolved.push({ task, failed, recovered, remaining, recipients, lastDeliveryId, ...advice, recipientOverrides })
    }
    const group = channels.find(row => row.channel === task.channel)!
    for (const counts of selected ? [group, total] : [group]) {
      counts.tasks++
      counts.attempted += delivered + failed
      counts.delivered += delivered
      counts.failed += failed
      counts.blocked += blocked
      counts.recovered += recovered
      counts.remaining += remaining
    }
  }

  unresolved.sort((a, b) => b.remaining - a.remaining)
  return { total, channels, unresolved, retry, expired, isolated, observedAt: new Date(now).toISOString() }
}

// Validate the transport response once, before replacing the current report.
export function readReport(result: Report): Report {
  if (!result?.total || !result.retry || !result.expired || !Array.isArray(result.channels) ||
      !Number.isFinite(Date.parse(result.observedAt)) || !Number.isSafeInteger(result.isolated) || result.isolated < 0 ||
      !Array.isArray(result.unresolved) || result.unresolved.some(row =>
        !Array.isArray(row?.recipients) || row.recipients.length !== row.remaining) ||
      result.unresolved.reduce((sum, row) => sum + row.remaining, 0) !== result.total.remaining) {
    throw new Error('投递统计与明细不一致，请刷新核对。')
  }
  const unresolved = result.unresolved.map(row => {
    const recipientOverrides: Record<string, RecipientDelivery> = {}
    for (const [member, override] of Object.entries(row.recipientOverrides ?? {})) {
      if (!row.recipients.includes(member)) throw new Error('跟进名单与投递明细不一致，请刷新核对。')
      recipientOverrides[member] = { lastDeliveryId: override.lastDeliveryId, ...readFollowUp(override) }
    }
    return { ...row, ...readFollowUp(row), recipientOverrides }
  })
  return { ...result, unresolved }
}

function validId(id: unknown) {
  return typeof id === 'string' && /^[A-Za-z0-9_-]{1,40}$/.test(id)
}

// Export exactly the snapshot on screen. Original, per-attempt receipts remain untouched.
export function outstandingCsv(report: Report) {
  if (report.isolated) throw new Error('存在隔离记录，请先核对数据。')
  const lines = ['首发任务编号,最近实际投递编号,投递通道,虚拟收件人,重试状态,统计时间(UTC)']
  for (const entry of report.unresolved) {
    const { task, recipients } = entry
    if (!validId(task.id) || !channelIds.includes(task.channel) || !Number.isFinite(Date.parse(report.observedAt)) ||
        !/^\d{4}-[0-9T:.-]+Z$/.test(report.observedAt)) throw new Error('统计字段异常，无法导出。')
    for (const recipient of recipients) {
      if (!/^demo-(?!000)\d{3}$/.test(recipient)) throw new Error('收件人记录异常，无法导出。')
      const delivery = entry.recipientOverrides?.[recipient] ?? entry
      const { lastDeliveryId } = delivery
      const { followUp } = readFollowUp(delivery)
      if (!validId(lastDeliveryId)) {
        throw new Error('统计字段异常，无法导出。')
      }
      lines.push([task.id, lastDeliveryId, task.channel, recipient, followUp, report.observedAt].join(','))
    }
  }
  if (lines.length !== report.total.remaining + 1) throw new Error('统计数量与名单不一致，请刷新核对。')
  return '\uFEFF' + lines.join('\r\n') + '\r\n'
}
