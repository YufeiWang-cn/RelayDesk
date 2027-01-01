import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { Channel } from './relay'
import { listPath, type Filter } from './workbench'

// Only the query that owns the current task page may replace it. A refresh
// for the same path is still useful if the user briefly visits another view.
export function useListQuery(options: {
  onTasks: () => boolean
  enabled: () => boolean
  refresh: () => void
}) {
  const channel = ref<Channel | 'ALL'>('ALL')
  const stage = ref<Filter>('ALL')
  const query = ref('')
  const currentPage = ref(1)
  const shownPath = ref('')
  const listDirty = ref(false)
  const path = computed(() => listPath(currentPage.value, channel.value, stage.value, query.value))
  const changing = computed(() => path.value !== shownPath.value)
  const loading = ref(false)
  const timer = ref<number>()
  const pending = computed(() => loading.value || timer.value !== undefined)
  let active: { path: string, controller: AbortController } | undefined
  let immediate = false
  let generation = 0

  // Vue's v-model already ignores uncommitted IME text. A composition can
  // commit several code points at once and still be part of a longer query.
  function onInput(event: Event) {
    immediate = event instanceof InputEvent &&
      ['insertFromPaste', 'insertFromDrop', 'insertReplacementText'].includes(event.inputType)
  }

  function cancelDelay() {
    window.clearTimeout(timer.value)
    timer.value = undefined
  }

  function begin() {
    ++generation
    cancelDelay()
    active?.controller.abort()
    active = { path: path.value, controller: new AbortController() }
    loading.value = true
    return active
  }

  function finish(request: ReturnType<typeof begin>) {
    if (active !== request) return
    active = undefined
    loading.value = false
  }

  function cancelRequest() {
    if (!active) return
    active.controller.abort()
    finish(active)
    ++generation
  }

  watch([query, channel, stage], () => { currentPage.value = 1 })
  watch([path, options.onTasks, query, channel, stage], ([next, tasks, keyword, ch, state], [, wasTasks, prior, oldCh, oldState]) => {
    const direct = immediate
    immediate = false
    cancelDelay()
    if (!options.enabled() || !tasks || active?.path === next) return

    const cleared = wasTasks && !!prior.trim() && !keyword.trim()
    cancelRequest()
    if (!changing.value && !listDirty.value && !cleared) return
    if (!direct && wasTasks && ch === oldCh && state === oldState && keyword.trim() && keyword !== prior) {
      timer.value = window.setTimeout(() => {
        timer.value = undefined
        if (options.enabled() && options.onTasks()) options.refresh()
      }, 200)
    } else options.refresh()
  })

  // An editor replacing the page must also invalidate any pending poll.
  function suspend() {
    if (pending.value) listDirty.value = true
    cancelDelay()
    if (active) cancelRequest()
    else ++generation
  }
  onBeforeUnmount(suspend)
  return { generation: () => generation, channel, stage, query, currentPage, shownPath, listDirty, path, changing, loading, pending, begin, finish, suspend, onInput }
}
