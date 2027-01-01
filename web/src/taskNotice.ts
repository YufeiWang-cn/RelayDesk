import { computed, shallowRef } from 'vue'
import { t } from './i18n'

// Keep translation keys and message builders until render. A language change
// must not clear a pending operation, replay it, or translate a user-entered name.
export type Notice = string | (() => string)

export function noticeText(part: Notice) {
  return typeof part === 'function' ? part() : t(part)
}

export function useTaskNotice() {
  const parts = shallowRef<Notice[]>([])
  const text = computed(() => parts.value.map(noticeText).join(''))
  function set(...next: Notice[]) { parts.value = next }
  function append(...next: Notice[]) { parts.value = [...parts.value, ...next] }
  return { text, set, append }
}
