import { channelIds, type Channel, type Task } from './relay'

function emptyTotals() {
  return { tasks: 0, attempted: 0, delivered: 0, failed: 0, blocked: 0, recovered: 0, remaining: 0 }
}

function emptyExpired() {
  return { tasks: 0, notSent: 0, blocked: 0 }
}

export function deliveryReport(tasks: readonly Task[], channel: Channel | 'ALL' = 'ALL') {
  const retry = { tasks: 0, attempted: 0, delivered: 0, failed: 0 }
  const entries: { task: Task, notSent: number, blocked: number }[] = []
  const expired = { initial: emptyExpired(), retry: emptyExpired(), entries }
  // Index completed retries across all channels so channel comparisons stay independent of the filter.
  const retries = new Map(channelIds.map(id => [id, new Map<string, Set<string>>()] as const))
  for (const task of tasks) {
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
      } else if (selected && receipt.status === 'FAILED') retry.failed++
    }
    bySource.set(task.sourceTaskId, delivered)
  }
  retry.attempted = retry.delivered + retry.failed

  const total = emptyTotals()
  const channels = channelIds.map(channel => ({ channel, ...emptyTotals() }))
  const unresolved: { task: Task, failed: number, recovered: number, remaining: number }[] = []
  for (const task of tasks) {
    if (task.status !== 'COMPLETED' || task.sourceTaskId) continue
    const retried = retries.get(task.channel)?.get(task.id)
    let delivered = 0, failed = 0, recovered = 0, blocked = 0
    for (const receipt of task.receipts) {
      if (receipt.status === 'BLOCKED') blocked++
      if (receipt.status === 'DELIVERED') delivered++
      if (receipt.status === 'FAILED') {
        failed++
        // Consume a match only once, even if a historical receipt was duplicated.
        if (retried?.delete(receipt.recipient)) recovered++
      }
    }

    const remaining = failed - recovered
    const selected = channel === 'ALL' || task.channel === channel
    if (selected && remaining) unresolved.push({ task, failed, recovered, remaining })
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
  return { total, channels, unresolved, retry, expired }
}
