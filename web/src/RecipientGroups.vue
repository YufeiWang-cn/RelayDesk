<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ChevronDown, RefreshCw, Users } from '@lucide/vue'
import { t } from './i18n'
import { useTaskNotice } from './taskNotice'
import { ApiError, fetchJson, hasVisibleText, recipientStats, request, type Group } from './relay'
import { canCreate, type Actor } from './actors'

const props = defineProps<{ entries: string[], disabled: boolean, actor: Actor }>()
const emit = defineEmits<{ append: [entries: string[]], lock: [locked: boolean] }>()
const open = ref(false)
const busy = ref(false)
const ready = ref(false)
const groups = ref<Group[]>([])
const isolatedCount = ref(0)
const selectedId = ref('')
const selected = computed(() => groups.value.find(g => g.id === selectedId.value))
const name = ref('')
const { text: error, set: setError, append: appendError } = useTaskNotice()
const { text: message, set: setMessage } = useTaskNotice()
type ConfirmedChange = { action: 'update' | 'delete', group: Group, recipients: string[] }
const confirmation = ref<ConfirmedChange>()
const uncertain = ref<ConfirmedChange | { action: 'create', name: string, recipients: string[] }>()
const { text: verificationProblem, set: setVerificationProblem } = useTaskNotice()
const awaitingMembers = computed(() => {
  const pending = uncertain.value
  return !!pending && (pending.action === 'create'
    ? pending.name === selected.value?.name : pending.group.id === selectedId.value)
})
const reviewMembers = ref(false)
const locked = computed(() => busy.value || !!confirmation.value || reviewMembers.value)
watch(locked, value => emit('lock', value), { flush: 'sync' })

function clearNotice() {
  setError()
  setMessage()
}

function validGroup(group: Group) {
  return !!group && typeof group.id === 'string' && !!group.id && typeof group.name === 'string' && !!group.name &&
    Number.isSafeInteger(group.version) && group.version > 0 && Array.isArray(group.recipients) &&
    group.recipients.length > 0 && group.recipients.every(id => typeof id === 'string') && !recipientStats(group.recipients).problem
}

function matchesMembers(group: Group, proposed: string[], previous?: Group) {
  if (!validGroup(group) || group.recipients.join(',') !== proposed.join(',')) return false
  if (!previous) return true
  // An unchanged membership is saved without incrementing the group version.
  const expected = previous.version + (previous.recipients.join(',') === proposed.join(',') ? 0 : 1)
  return group.id === previous.id && group.name === previous.name && group.version >= expected
}

// A read can confirm the requested state, but it cannot prove which tab wrote it.
async function checkChange() {
  const pending = uncertain.value
  if (!pending) return
  setVerificationProblem()
  const title = pending.action === 'create' ? pending.name : pending.group.name
  let latest = groups.value.find(group => pending.action === 'create'
    ? group.name === title : group.id === pending.group.id)
  // An isolated entry may be unrelated to this deletion. Resolve the specific ID
  // before deciding that a group missing from the list has really been deleted.
  if (pending.action === 'delete' && !latest && isolatedCount.value) {
    try {
      latest = await request<Group>('groups/' + encodeURIComponent(pending.group.id))
      if (!validGroup(latest) || latest.id !== pending.group.id) throw new Error('分组数据不完整。')
      groups.value.push(latest)
    } catch (e) {
      if (!(e instanceof ApiError && e.status === 404)) {
        setVerificationProblem(() => e instanceof ApiError && e.status === 409
          ? t('「{title}」数据异常，已隔离。请修复后核对删除结果。', { title })
          : t('「{title}」删除结果待核对，请重试。', { title }))
        return
      }
    }
  }
  selectedId.value = latest?.id ?? ''
  if (pending.action === 'delete' && !latest) {
    setMessage(() => t('已核对，「{title}」已删除。当前名单未更改。', { title }))
  } else if (pending.action !== 'delete' && latest &&
      matchesMembers(latest, pending.recipients, pending.action === 'create' ? undefined : pending.group)) {
    setMessage(() => t('已核对「{title}」，当前成员与提交的名单一致。', { title }))
  } else if (latest && pending.action !== 'create' && latest.version > pending.group.version) {
    setError(() => t('「{title}」已有更新，当前结果与提交的操作不同。请核对最新成员，当前输入已保留。', { title }))
  } else {
    setVerificationProblem(() => t('「{title}」的操作结果待核对，原请求仍可能生效。请刷新分组或按当前结果继续。', { title }))
    return
  }
  uncertain.value = undefined
}

async function load(preserveError = false) {
  if (busy.value || props.disabled) return
  if (!preserveError) clearNotice()
  busy.value = true
  ready.value = false
  try {
    const { data, headers } = await fetchJson<Group[]>('groups')
    const count = headers.get('X-Relay-Isolated-Count') ?? '0'
    if (!Array.isArray(data) || !data.every(validGroup) || !/^\d+$/.test(count) || !Number.isSafeInteger(Number(count))) {
      throw new Error('分组数据不完整，请重新加载。')
    }
    groups.value = data
    isolatedCount.value = Number(count)
    if (!selected.value) selectedId.value = preserveError || selectedId.value ? '' : groups.value[0]?.id ?? ''
    await checkChange()
    ready.value = true
  } catch (e) {
    if (uncertain.value) appendError('分组操作结果待核对，请重新加载。')
    appendError((e as Error).message)
  } finally { busy.value = false }
}

function toggle() {
  if (locked.value) return
  open.value = !open.value
  if (open.value) load()
}

async function append(reviewed: boolean) {
  const group = selected.value
  if (!group || busy.value || props.disabled || confirmation.value || awaitingMembers.value || !ready.value || reviewed !== reviewMembers.value) return
  clearNotice()
  const entries = props.entries
  const current = recipientStats(entries)
  if (current.invalid || props.entries.length > 100) {
    setError(() => recipientStats(entries).problem, ' 当前名单未更改。')
    return
  }
  busy.value = true
  reviewMembers.value = false
  let latest: Group
  try {
    latest = await request<Group>('groups/' + encodeURIComponent(group.id))
    if (!validGroup(latest) || latest.id !== group.id) {
      throw new Error('分组数据不完整，请刷新后重试。')
    }
    groups.value = groups.value.map(item => item.id === group.id ? latest : item)
    if (latest.version !== group.version || latest.name !== group.name ||
        latest.recipients.join(',') !== group.recipients.join(',')) {
      reviewMembers.value = true
      return
    }
  } catch (e) {
    if (e instanceof ApiError && (e.status === 404 || e.status === 409)) {
      groups.value = groups.value.filter(item => item.id !== group.id)
      selectedId.value = ''
      if (e.status === 409) isolatedCount.value++
      setError(() => e.status === 404
        ? t('「{name}」已删除，当前名单未更改。', { name: group.name })
        : t('「{name}」数据异常，已隔离，当前名单未更改。', { name: group.name }))
      return
    }
    setError('无法核对最新分组，当前名单未更改。', (e as Error).message)
    return
  } finally { busy.value = false }
  const combined = [...new Set([...props.entries, ...latest.recipients])]
  if (combined.length > 100) {
    setError(() => t('合并后共 {n} 位，超过 100 位上限。当前名单未更改。', { n: combined.length }))
    return
  }
  const merged = recipientStats(combined)
  if (merged.problem) { setError(() => recipientStats(combined).problem); return }
  const added = combined.length - current.unique.length
  const duplicates = props.entries.length + latest.recipients.length - combined.length
  // A no-op must preserve the exact input and any unconfirmed create tied to it.
  if (added > 0) emit('append', combined)
  setMessage(() => t('新增 {added} 位，重复 {duplicates} 项。合并后共 {total} 位，其中 {blocked} 位将被拦截。', {
    added, duplicates, total: combined.length, blocked: merged.blocked,
  }))
}

function prepare(action: 'update' | 'delete') {
  if (locked.value || uncertain.value || !selected.value || !ready.value) return
  clearNotice()
  const entries = props.entries
  const stats = recipientStats(entries)
  if (action === 'update' && (!props.entries.length || stats.problem)) {
    setError(() => recipientStats(entries).problem || t('请先填写虚拟收件人。'))
    return
  }
  // Freeze both the selected version and proposed members until confirmation.
  confirmation.value = { action, group: selected.value, recipients: stats.unique }
}

async function applyChange() {
  const actor = props.actor
  if (busy.value || uncertain.value || props.disabled || !ready.value || !canCreate(actor)) return
  clearNotice()
  const pending = confirmation.value
  const title = name.value.trim()
  const entries = props.entries
  const stats = recipientStats(entries)
  if (!pending) {
    if (!hasVisibleText(title)) { setError('请填写可见的分组名称。'); return }
    if (Array.from(title).length > 30) { setError('分组名称最多 30 个字符。'); return }
    if (!props.entries.length || stats.problem) { setError(() => recipientStats(entries).problem || t('请先填写虚拟收件人。')); return }
  }
  busy.value = true
  confirmation.value = undefined
  let conflict = false
  try {
    if (!pending) {
      const saved = await request<Group>('groups', { actor, body: { name: title, recipients: stats.unique } })
      if (!matchesMembers(saved, stats.unique) || saved.name !== title) {
        throw new ApiError('分组保存结果待核对。', 0)
      }
      groups.value = [saved, ...groups.value.filter(g => g.id !== saved.id)]
      selectedId.value = saved.id
      name.value = ''
      setMessage(() => t('已保存「{name}」，共 {n} 位。', { name: saved.name, n: saved.recipients.length }))
    } else {
      const { group, action, recipients } = pending
      const path = 'groups/' + encodeURIComponent(group.id)
      if (action === 'update') {
        const updated = await request<Group>(path, { actor, method: 'PUT', body: { version: group.version, recipients } })
        if (!matchesMembers(updated, recipients, group)) throw new ApiError('分组更新结果待核对。', 0)
        groups.value = groups.value.map(g => g.id === updated.id ? updated : g)
        setMessage(() => t('已更新「{name}」，共 {n} 位。', { name: updated.name, n: updated.recipients.length }))
      } else {
        const deleted = await request<Group>(path + '?version=' + group.version, { actor, method: 'DELETE' })
        if (deleted?.id !== group.id || deleted.version !== group.version) throw new ApiError('分组删除结果待核对。', 0)
        groups.value = groups.value.filter(g => g.id !== group.id)
        selectedId.value = ''
        setMessage(() => t('已删除「{name}」。当前名单未更改。', { name: group.name }))
      }
    }
  } catch (e) {
    setError((e as Error).message)
    if (e instanceof ApiError && e.uncertainWrite) {
      uncertain.value = pending ?? { action: 'create', name: title, recipients: stats.unique }
    }
    conflict = e instanceof ApiError && (e.status === 404 || e.status === 409)
    if (conflict) appendError(' 请核对最新分组，当前输入已保留。')
  } finally {
    busy.value = false
    if (conflict || uncertain.value) await load(conflict)
  }
}
</script>

<template>
  <section class="groups">
    <div class="group-row">
      <button type="button" class="toggle" :aria-expanded="open" aria-controls="group-tools"
        :disabled="disabled || locked" @click="toggle">
        <Users :size="16"/>{{ t('常用分组') }}<ChevronDown :size="15" :class="{ up: open }"/>
      </button>
      <button v-if="open" type="button" class="icon-btn" :title="t('刷新分组')" :aria-label="t('刷新分组')"
        :disabled="disabled || locked" @click="load()"><RefreshCw :class="{ spin: busy }"/></button>
    </div>
    <div v-show="open" id="group-tools">
      <p v-if="busy && !ready" role="status">{{ uncertain ? t('正在核对分组操作结果…') : t('正在加载分组…') }}</p>
      <template v-else-if="ready">
        <p v-if="isolatedCount" role="status" class="remove">{{ t('已隔离 {n} 条异常分组。其余分组仍可使用，请核对本地数据，修复后刷新分组。', { n: isolatedCount }) }}</p>
        <fieldset :disabled="disabled || locked">
          <div class="group-row" v-if="groups.length">
            <select id="group-select" :aria-label="t('选择分组')" v-model="selectedId" @change="clearNotice">
              <option value="" disabled>{{ t('选择分组') }}</option>
              <option v-for="group in groups" :key="group.id" :value="group.id">
                {{ group.name }} · {{ t('{n} 人', { n: group.recipients.length }) }}
              </option>
            </select>
            <button type="button" class="btn" :disabled="!selected || awaitingMembers" @click="append(false)">{{ t('加入名单') }}</button>
          </div>
          <p v-else-if="!isolatedCount">{{ t('暂无分组，可将当前收件人保存为常用分组。') }}</p>
          <template v-if="selected">
            <p class="members">{{ selected.recipients.join(t('、')) }}</p>
            <div class="group-actions">
              <button type="button" class="text-btn" :disabled="!!uncertain" @click="prepare('update')">{{ t('更新分组') }}</button>
              <button type="button" class="text-btn remove" :disabled="!!uncertain" @click="prepare('delete')">{{ t('删除分组') }}</button>
            </div>
          </template>
        </fieldset>
        <div v-if="reviewMembers" class="confirm-group">
          <p role="alert">{{ t('分组已更新，当前名单未更改。请核对上方最新成员后再加入。') }}</p>
          <div class="group-actions">
            <button type="button" class="btn" @click="reviewMembers = false">{{ t('返回') }}</button>
            <button type="button" class="btn primary" @click="append(true)">{{ t('确认加入') }}</button>
          </div>
        </div>
        <div v-else-if="uncertain" class="confirm-group">
          <p role="alert" class="remove">{{ verificationProblem }}</p>
          <div class="group-actions">
            <button type="button" class="btn" :disabled="disabled" @click="uncertain = undefined; clearNotice()">{{ t('按当前结果继续') }}</button>
            <button type="button" class="btn primary" :disabled="disabled" @click="load()">{{ t('重试核对') }}</button>
          </div>
        </div>
        <div v-else-if="confirmation" class="confirm-group">
          <p v-if="confirmation.action === 'update'">{{ t('用当前名单的 {next} 位收件人替换「{name}」原有的 {old} 位收件人？', {
            next: confirmation.recipients.length, name: confirmation.group.name, old: confirmation.group.recipients.length,
          }) }}</p>
          <p v-else>{{ t('确认删除「{name}」？删除后无法恢复，已创建的任务不受影响。', { name: confirmation.group.name }) }}</p>
          <div class="group-actions">
            <button type="button" class="btn" @click="confirmation = undefined">{{ t('返回') }}</button>
            <button type="button" class="btn" :class="confirmation.action === 'update' ? 'primary' : 'remove'" @click="applyChange">
              {{ confirmation.action === 'update' ? t('确认更新') : t('确认删除') }}
            </button>
          </div>
        </div>
        <fieldset v-else :disabled="disabled || busy" class="group-row save-group">
          <input id="group-name" :aria-label="t('分组名称')" v-model="name" :placeholder="t('新分组名称（最多 30 字）')"
            autocomplete="off" @keydown.enter.prevent @input="clearNotice"/>
          <button type="button" class="btn" @click="applyChange">{{ t('保存分组') }}</button>
        </fieldset>
      </template>
      <p v-if="error" role="alert" class="remove">{{ error }}</p>
      <p v-if="message" role="status" class="result">{{ message }}</p>
      <button v-if="!ready && !busy" type="button" class="text-btn" :disabled="disabled" @click="load()">{{ t('重新加载') }}</button>
    </div>
  </section>
</template>

<style scoped>
.groups { margin-top: 15px; padding: 5px 12px; background: #f7f8fc; border: 1px solid var(--line); border-radius: 10px; font-size: 13px }
.group-row, .group-actions, .toggle { display: flex; align-items: center; gap: 8px; min-width: 0 }
.toggle { flex: 1; min-height: 34px; font-weight: 580; color: var(--accent) }
.toggle .up { transform: rotate(180deg) }
#group-tools { padding: 5px 0 8px }
#group-tools input, #group-tools select { flex: 1; min-width: 0; min-height: 36px; font-size: 13px }
#group-tools .btn { font-size: 13px; padding: 0 12px; height: 36px }
.members { max-height: 64px; overflow-y: auto; overflow-wrap: anywhere; color: var(--sub); margin-top: 8px; font-size: 12px }
.group-actions { justify-content: flex-end; gap: 14px; margin-top: 5px; flex-wrap: wrap }
.group-actions .text-btn { min-height: 32px }
.remove { color: var(--red) }
.result { color: #087458 }
.groups p[role], .confirm-group p { overflow-wrap: anywhere }
.groups p[role] { margin-top: 9px }
@media (max-width: 470px) {
  #group-tools:lang(en) .group-row { flex-wrap: wrap }
  #group-tools:lang(en) .group-row > :is(input, select) { flex-basis: 100% }
  #group-tools:lang(en) .group-row .btn { margin-left: auto }
}
#group-tools .save-group, .confirm-group { border-top: 1px solid var(--line); padding-top: 10px; margin-top: 8px }
@media (max-width: 400px) {
  #group-tools input, #group-tools select { padding-left: 8px }
  #group-tools .btn { padding: 0 9px }
}
</style>
