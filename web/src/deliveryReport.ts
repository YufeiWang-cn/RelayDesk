import { channelIds, validRetryRecipients, type Channel, type Task } from './relay'
import { expiresAt } from './deliveryPolicy'

type Reference = Pick<Task, 'id' | 'channel' | 'title' | 'sourceTaskId'>
export type Report = ReturnType<typeof deliveryReport>
export interface Outstanding {
  task: Reference, failed: number, recovered: number, remaining: number,
  recipients: string[], lastDeliveryId: string, followUp: string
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
      } else if (selected && receipt.status === 'FAILED') retry.failed++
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
      const status = latest.get(key)?.status
      const followUp = isolated ? '请先核对隔离记录' : lastDelivery.has(key) ? '已重试，不能再次投递'
        : status === 'COMPLETED' ? '重试未实际投递，请核对'
        : utcDay * 86_400_000 >= expiresAt(task) ? '正文已过期'
        : !validRetryRecipients(task) ? '失败名单异常，请核对' : !status ? '可申请重试'
        : ['REJECTED', 'CANCELLED'].includes(status) ? '可重新申请'
        : status === 'EXPIRED' ? '重试已过期' : '已有重试申请'
      unresolved.push({ task, failed, recovered, remaining, recipients, lastDeliveryId: lastDelivery.get(key) ?? task.id, followUp })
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

// Export exactly the snapshot on screen. Original, per-attempt receipts remain untouched.
export function outstandingCsv(report: Report) {
  if (report.isolated) throw new Error('存在隔离记录，请先核对数据。')
  const lines = ['首发任务编号,最近实际投递编号,投递通道,虚拟收件人,重试状态,统计时间(UTC)']
  for (const entry of report.unresolved) {
    const { task, lastDeliveryId, recipients, followUp } = entry
    if (![task.id, lastDeliveryId].every(id => /^[A-Za-z0-9_-]{1,40}$/.test(id)) ||
        !channelIds.includes(task.channel) || !/^[\u4e00-\u9fff，]+$/u.test(followUp) ||
        !/^\d{4}-[0-9T:.-]+Z$/.test(report.observedAt)) throw new Error('统计字段异常，无法导出。')
    for (const recipient of recipients) {
      if (!/^demo-\d{3}$/.test(recipient)) throw new Error('收件人记录异常，无法导出。')
      lines.push([task.id, lastDeliveryId, task.channel, recipient, followUp, report.observedAt].join(','))
    }
  }
  if (lines.length !== report.total.remaining + 1) throw new Error('统计数量与名单不一致，请刷新核对。')
  return '\uFEFF' + lines.join('\r\n') + '\r\n'
}
