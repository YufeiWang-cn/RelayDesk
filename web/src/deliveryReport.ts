import { channelIds, type Channel, type Task } from './relay'

function emptyTotals() {
  return { tasks: 0, attempted: 0, delivered: 0, failed: 0, blocked: 0, recovered: 0, remaining: 0 }
}

export function deliveryReport(tasks: readonly Task[], channel: Channel | 'ALL' = 'ALL') {
  // A retry can appear before its source in the newest-first list.
  const retries = new Map<string, Set<string>>()
  for (const task of tasks) {
    if (task.status !== 'COMPLETED' || !task.sourceTaskId) continue
    // Count each source/recipient pair at most once, independent of application order.
    const delivered = retries.get(task.sourceTaskId) ?? new Set<string>()
    for (const receipt of task.receipts) {
      if (receipt.status === 'DELIVERED') delivered.add(receipt.recipient)
    }
    retries.set(task.sourceTaskId, delivered)
  }

  const total = emptyTotals()
  const channels = channelIds.map(channel => ({ channel, ...emptyTotals() }))
  const unresolved: { task: Task, failed: number, recovered: number, remaining: number }[] = []
  for (const task of tasks) {
    if (task.status !== 'COMPLETED' || task.sourceTaskId) continue
    const retried = retries.get(task.id)
    let delivered = 0, failed = 0, recovered = 0, blocked = 0
    for (const receipt of task.receipts) {
      if (receipt.status === 'BLOCKED') blocked++
      if (receipt.status === 'DELIVERED') delivered++
      if (receipt.status === 'FAILED') {
        failed++
        if (retried?.has(receipt.recipient)) recovered++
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
  return { total, channels, unresolved }
}
