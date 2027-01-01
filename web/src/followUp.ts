import rules from '../../server/src/main/resources/delivery-follow-up.json' with { type: 'json' }
import type { Stage } from './relay'

export interface FollowUp { followUpCode: string, followUp: string }

const byCode = new Map(rules.map(({ code, label }) => [code, label]))
const legacyCodes = new Map(rules.map(({ code, label }) => [label, code]))

// Old services sent only the display text. A supplied code must be understood even if
// the server also includes a familiar label. Never copy free text into a CSV cell.
export function readFollowUp(row: { followUpCode?: string, followUp: string }): FollowUp {
  const code = row.followUpCode === undefined ? legacyCodes.get(row.followUp) : row.followUpCode
  const label = code && byCode.get(code)
  if (!code || !label) throw new Error('无法识别重试状态，请刷新核对。')
  return { followUpCode: code, followUp: label }
}

interface Facts {
  isolated: boolean
  sent: boolean
  latest?: Stage
  bodyExpired: boolean
  invalidRecipients: boolean
}

// Only the legacy full-list adapter evaluates the shared, ordered table locally.
export function legacyFollowUp(facts: Facts, member?: 'memberBlocked' | 'memberSkipped'): FollowUp {
  const matches = (fact: string) => {
    switch (fact) {
      case 'isolated': case 'sent': case 'bodyExpired': case 'invalidRecipients': return facts[fact]
      case 'noRetry': return !facts.latest
      case 'memberBlocked': case 'memberSkipped': return fact === member
      default: return fact === facts.latest
    }
  }
  const rule = rules.find(row => row.when.some(matches))
  if (!rule) throw new Error('缺少重试跟进规则。')
  return { followUpCode: rule.code, followUp: rule.label }
}
