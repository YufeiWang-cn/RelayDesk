import { onBeforeUnmount, onMounted, reactive } from 'vue'
import type { Task } from './relay'

// A same-origin notification is only a hint. The receiving tab must read the task from the API.
export function useTaskUpdates(current: (id: string) => Pick<Task, 'id' | 'version'> | undefined, check: () => void) {
  const pending = reactive(new Map<string, number>())
  let channel: BroadcastChannel | undefined

  onMounted(() => {
    try {
      channel = new BroadcastChannel('relaydesk.task-updates.v1')
    } catch {
      return // Storage partition or browser policy forbids cross-tab messaging.
    }
    channel.onmessage = ({ data }) => {
      const { id, version } = data ?? {}
      if (typeof id !== 'string' || !/^[a-zA-Z0-9-]{1,40}$/.test(id) || !Number.isSafeInteger(version)) return
      const task = current(id)
      if (version <= Math.max(task?.version ?? 0, pending.get(id) ?? 0)) return
      pending.set(id, version)
      if (task) check()
    }
  })
  onBeforeUnmount(() => channel?.close())

  function acknowledge(task: Pick<Task, 'id' | 'version'>) {
    if ((pending.get(task.id) ?? Infinity) <= task.version) pending.delete(task.id)
  }
  function publish(task: Task) {
    acknowledge(task)
    try {
      channel?.postMessage({ id: task.id, version: task.version })
    } catch {
      // The write already succeeded. Manual refresh and due-time polling remain available.
    }
  }
  return { pending, acknowledge, publish }
}
