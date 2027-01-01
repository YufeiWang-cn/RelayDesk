import { readFile } from 'node:fs/promises'
import { expect, test } from '@playwright/test'
import { legacyFollowUp, readFollowUp } from '../src/followUp'
import { outstandingCsv, readReport, type Report } from '../src/deliveryReport'

test('legacy advice matches the same priority cases as the Java report', async () => {
  const cases = JSON.parse(await readFile('../server/src/test/resources/delivery-follow-up-cases.json', 'utf8'))
  for (const { expected, member, ...facts } of cases) {
    const advice = legacyFollowUp(facts, member)
    expect(advice.followUpCode, JSON.stringify(facts)).toBe(expected)
    expect(readFollowUp({ followUp: advice.followUp })).toEqual(advice)
  }
})

test('a report code controls the screen and export while older label-only reports remain readable', async ({ request }) => {
  const response = await request.get('/api/delivery-report')
  expect(response.ok()).toBe(true)
  const report: Report = await response.json()
  const row = report.unresolved.find(item => item.task.id === 'RD-1006')!
  // The desk walkthrough may have retried this sample before this read-only test.
  expect(row.followUpCode).toBe(row.lastDeliveryId === row.task.id ? 'CAN_RETRY' : 'ALREADY_RETRIED')
  const original = row.followUp
  row.followUp = 'changed, old display text'
  const normalized = readReport(report)
  expect(normalized.unresolved.find(item => item.task.id === row.task.id)!.followUp).toBe(original)
  expect(outstandingCsv(normalized)).toContain(',' + original + ',')
  expect(outstandingCsv(normalized)).not.toContain('changed')

  row.followUp = original
  row.followUpCode = 'NEW_UNKNOWN_REASON'
  expect(() => readReport(report)).toThrow('无法识别重试状态')
  expect(() => outstandingCsv(report)).toThrow('无法识别重试状态')
  Reflect.deleteProperty(row, 'followUpCode')
  expect(outstandingCsv(readReport(report))).toBe(outstandingCsv(normalized))
  row.followUp = '未知提示'
  expect(() => readReport(report)).toThrow('无法识别重试状态')

  row.followUp = original
  const member = row.recipients[0]
  row.recipientOverrides = { [member]: {
    lastDeliveryId: row.lastDeliveryId, followUpCode: 'RECIPIENT_BLOCKED', followUp: 'untrusted text',
  } }
  const resolved = readReport(report)
  expect(outstandingCsv(resolved)).toContain(',' + member + ',重试被拦截，未实际投递,')
  row.recipientOverrides[member].followUpCode = 'NEW_UNKNOWN_REASON'
  expect(() => readReport(report)).toThrow('无法识别重试状态')
  row.recipientOverrides[member].followUpCode = 'RECIPIENT_BLOCKED'
  Reflect.deleteProperty(row.recipientOverrides[member], 'lastDeliveryId')
  expect(() => outstandingCsv(report)).toThrow('统计字段异常')
})
