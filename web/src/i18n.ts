import { computed, ref } from 'vue'
import common from './messages/common'
import tasks from './messages/tasks'
import reports from './messages/reports'
import errors from './messages/errors'
import help from './messages/help'

type Language = 'zh' | 'en'
const preference = 'relaydesk.language'
const english: Readonly<Record<string, string>> = { ...tasks, ...reports, ...common, ...errors, ...help }

function initialLanguage(): Language {
  if (typeof window === 'undefined') return 'zh'
  const url = new URL(window.location.href)
  const requested = url.searchParams.get('lang')
  if (requested === 'zh' || requested === 'en') {
    // Consume a launcher override once. Reloading must respect a later manual selection.
    url.searchParams.delete('lang')
    try { window.history.replaceState(window.history.state, '', url.href) } catch { /* embedded view */ }
    remember(requested)
    return requested
  }
  try { return window.localStorage.getItem(preference) === 'en' ? 'en' : 'zh' }
  catch { return 'zh' }
}

function remember(value: Language) {
  try { window.localStorage.setItem(preference, value) } catch { /* usable without persistent storage */ }
}

const language = ref<Language>(initialLanguage())
export const en = computed(() => language.value === 'en')
function setDocumentLanguage() {
  if (typeof document !== 'undefined') document.documentElement.lang = en.value ? 'en' : 'zh-CN'
}
setDocumentLanguage()

export function toggleLanguage() {
  language.value = en.value ? 'zh' : 'en'
  setDocumentLanguage()
  remember(language.value)
}

// Interpolate only the message itself. Never pass user-entered values back through the dictionary.
export function t(key: string, values?: Readonly<Record<string, unknown>>): string {
  let message = key
  if (en.value) {
    if (Object.hasOwn(english, key)) message = english[key]
    else message = key.replace(/^请求失败（(\d+)），请稍后重试。$/, 'Request failed ($1). Try again later.')
  }
  return values ? message.replace(/\{(\w+)\}/g, (token, name) =>
    Object.hasOwn(values, name) ? String(values[name]) : token) : message
}

// Preserve enum keys for validation and form values. Read labels lazily in Vue effects.
export function labels<K extends string>(source: Record<K, string>): Readonly<Record<K, string>> {
  const result = {} as Record<K, string>
  for (const key of Object.keys(source) as K[]) {
    Object.defineProperty(result, key, { enumerable: true, get: () => t(source[key]) })
  }
  return result
}
