<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { CircleAlert, FilePlus2, RefreshCw, Save } from '@lucide/vue'
import Panel from './Panel.vue'
import type { FamilyRead } from './workbench'
import ChannelIcon from './ChannelIcon.vue'
import RecipientGroups from './RecipientGroups.vue'
import { canCreate, type Actor } from './actors'
import { beginDraftRequest, draftChanges, findDraftRequest, finishDraftRequest } from './pendingDraft'
import { t } from './i18n'
import { useTaskNotice } from './taskNotice'
import { taskContent, taskTitle, templateName, variableLabel } from './relay'
import { ApiError, canEditDraft, channels, hasVisibleText, needsDeadline, recipientStats, rejectionReason, request, stages, validSnapshot, type Channel, type Task, type Template } from './relay'

const props = defineProps<{
  externalUpdate: boolean, storageUnavailable: boolean
  readFamily: (id: string, version: number) => Promise<FamilyRead>
  templates: Template[], initialId: string, initialChannel: Channel | 'ALL',
  actor: Actor, draft?: Task, previousVersion?: Task, loading: boolean, loadError: string
}>()
const emit = defineEmits<{ created: [task: Task, family?: FamilyRead], edited: [task: Task], close: [], conflict: [edit?: Task], writing: [task?: Task] }>()
// Keep the opening version and template snapshot even when a conflict refreshes the list.
const original = props.draft
// Localize only an untouched sample. Keep its saved title for requests and never
// reinterpret user input on a language change, even if it matches a sample.
const editedTitle = ref<string>()
const title = computed(() => editedTitle.value ?? original?.title ?? '')
const displayTitle = computed({
  get: () => editedTitle.value ?? (original ? taskTitle(original) : ''),
  set: (value: string) => { editedTitle.value = value },
})
const titleCount = computed(() => Array.from(displayTitle.value.trim()).length)
const templateId = ref(original?.templateId || props.initialId || props.templates.find(t => t.channel === props.initialChannel)?.id || props.templates[0]?.id || '')
const choices = computed(() => {
  if (!original || props.templates.some(item => item.id === original.templateId)) return props.templates
  return [{
    id: original.templateId, name: original.templateId, version: original.templateVersion ?? 1, dateVariable: null,
    channel: original.channel, content: original.content,
  }, ...props.templates]
})
const selected = computed(() => choices.value.find(t => t.id === templateId.value))
const variable = computed(() => selected.value?.dateVariable)
const dateLabel = computed(() => selected.value ? variableLabel(selected.value) : '')
const sameTemplate = computed(() => original?.templateId === templateId.value)
const savedDate = computed(() => sameTemplate.value && variable.value ? original?.variables?.[variable.value.key] ?? '' : '')
const dateValue = ref('')
watch(templateId, () => { dateValue.value = savedDate.value }, { immediate: true })
const optionalDate = computed(() => original && sameTemplate.value && (original.templateVersion ?? 1) === 1 &&
  !savedDate.value && !needsDeadline(original))
const useSnapshot = computed(() => sameTemplate.value && dateValue.value === savedDate.value)
// Keep the canonical template text for replay comparisons, even when the preview is translated.
const preview = computed(() => {
  const item = selected.value
  if (original && useSnapshot.value) {
    return { channel: original.channel, content: original.content, version: original.templateVersion ?? 1 }
  }
  if (!item) return
  const suffix = variable.value && dateValue.value ? variable.value.label + '：' + dateValue.value + '。' : ''
  return { channel: item.channel, content: item.content + suffix, version: item.version }
})
const displayPreview = computed(() => {
  if (!preview.value) return ''
  return taskContent({
    templateId: templateId.value, templateVersion: preview.value.version, content: preview.value.content,
    variables: original && useSnapshot.value ? original.variables
      : variable.value && dateValue.value ? { [variable.value.key]: dateValue.value } : undefined,
  })
})
function templateLabel(id: string) {
  const item = choices.value.find(template => template.id === id)
  return item ? templateName(item) : id
}
const utcToday = ref('')
let midnightTimer: number | undefined
function syncUtcDay() {
  window.clearTimeout(midnightTimer)
  const now = Date.now()
  const day = new Date(now)
  utcToday.value = day.toISOString().slice(0, 10)
  const nextMidnight = day.setUTCHours(24, 0, 0, 0)
  midnightTimer = window.setTimeout(syncUtcDay, nextMidnight - now)
}
// Background tabs and sleeping devices can miss the midnight timer.
syncUtcDay()
document.addEventListener('visibilitychange', syncUtcDay)
window.addEventListener('focus', syncUtcDay)
onBeforeUnmount(() => {
  window.clearTimeout(midnightTimer)
  document.removeEventListener('visibilitychange', syncUtcDay)
  window.removeEventListener('focus', syncUtcDay)
})
const expiredDate = computed(() => !!dateValue.value && dateValue.value < utcToday.value)
const dateProblem = computed(() => {
  if (!variable.value) return ''
  const value = dateValue.value
  if (!value) return optionalDate.value ? '' : t('请填写{label}。', { label: dateLabel.value })
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return t('年份须为四位数字。')
  if (!useSnapshot.value && expiredDate.value) return t('{label}不能早于今天（UTC）。', { label: dateLabel.value })
  return ''
})
const recipients = ref(original?.receipts.map(r => r.recipient).join(', ') ?? '')
const entries = computed(() => recipients.value.split(/[\s,，、;；]+/).filter(Boolean))
const stats = computed(() => recipientStats(entries.value))
const unique = computed(() => stats.value.unique.length)
const blocked = computed(() => stats.value.blocked)
const problem = computed(() => stats.value.problem)
const managingGroup = ref(false)
const busy = ref(false)
const stale = ref(false)
const { text: error, set: setError, append: appendError } = useTaskNotice()
const baseBody = computed(() => ({ title: title.value.trim(), templateId: templateId.value, recipients: entries.value }))
const requestBody = computed(() => variable.value && dateValue.value && !useSnapshot.value
  ? { ...baseBody.value, variables: { [variable.value.key]: dateValue.value } }
  : baseBody.value)
const recoveryKey = ref('')
type Pending = Awaited<ReturnType<typeof beginDraftRequest>>
type Replay = { pending: Pending, task: Task, template: Template, content: string }
const review = shallowRef<Replay>()
const diff = computed(() => {
  const saved = review.value
  if (saved) return draftChanges(saved.pending.body, saved.template, saved.content, saved.task)
})
const reviewNotice = ref<HTMLElement>()
// A replay only identifies the saved task. Its state and linked applications may
// have changed since that response or while the user was comparing the two drafts.
async function openReplay(saved: Replay) {
  const { pending, task, template, content } = saved
  const previous = review.value
  setError()
  recoveryKey.value = pending.key
  try {
    const family = await props.readFamily(task.id, task.version)
    const latest = family.members.find(t => t.id === task.id)
    if (!latest || !validSnapshot(latest, task)) throw new Error('暂时无法读取最新任务。')
    const current = draftChanges(pending.body, template, content, latest)
    const needsReview = previous
      ? latest.version !== task.version || latest.status !== task.status ||
        JSON.stringify(current.sides[1]) !== JSON.stringify(diff.value?.sides[1])
      : current.changed
    if (!needsReview) {
      finishDraftRequest(pending)
      emit('created', latest, family)
      return
    }
    review.value = { ...saved, task: latest }
    if (previous) setError('核对期间任务已更新，请检查最新状态和内容后再次确认。')
  } catch (e) {
    // Keep the key and allow a GET-only retry, including when a task was isolated.
    review.value = saved
    setError('未能核对最新任务，已保留原请求标识。', (e as Error).message)
  }
  await nextTick()
  reviewNotice.value?.focus()
}
async function openReviewedTask() {
  if (!review.value || busy.value) return
  busy.value = true
  try { await openReplay(review.value) }
  finally { busy.value = false }
}
// Missing V1 dates and dates that passed while offline must still allow exact replays.
watch(requestBody, async (body, _, onCleanup) => {
  recoveryKey.value = ''
  if (original || !body.title || !body.recipients.length || problem.value) return
  let outdated = false
  onCleanup(() => { outdated = true })
  const pending = await findDraftRequest(props.actor, body)
  if (!outdated && pending) recoveryKey.value = pending.key
}, { immediate: true })
async function submit(recover = false) {
  const actor = props.actor
  if (review.value || busy.value || managingGroup.value || stale.value || !canCreate(actor) || (original && !canEditDraft(original, actor))) return
  setError()
  if (!hasVisibleText(title.value)) { setError('请填写可见的任务名称。'); return }
  if (titleCount.value > 60) { setError('任务名称最多 60 个字符。'); return }
  const template = selected.value
  const message = preview.value
  if (!template || !message) { setError('请选择消息模板。'); return }
  syncUtcDay()
  if (!recover && dateProblem.value) return
  if (recover && (!recoveryKey.value || original)) return
  if (!entries.value.length) { setError('请添加至少一位收件人。'); return }
  if (problem.value) return
  busy.value = true
  const body = requestBody.value
  let pending: Pending | undefined
  try {
    if (original) {
      emit('writing', original)
      const task = await request<Task>('tasks/' + encodeURIComponent(original.id) + '/edit', {
        actor, body: { ...body, version: original.version },
      })
      if (!validSnapshot(task, original)) throw new ApiError('未收到有效的编辑结果。', 0)
      emit('edited', task)
      return
    }
    if (recover) {
      pending = await findDraftRequest(actor, body)
      if (!pending || pending.key !== recoveryKey.value) {
        recoveryKey.value = ''
        setError('旧请求标识已失效，请刷新核对已有任务。')
        return
      }
    } else {
      pending = await beginDraftRequest(actor, body)
    }
    const task = await request<Task>('tasks', { actor, body: pending.body, key: pending.key })
    if (!validSnapshot(task)) throw new ApiError('未收到完整的任务数据。', 0)
    if (pending.replay) {
      await openReplay({ pending, task, template, content: message.content })
      return
    }
    finishDraftRequest(pending)
    emit('created', task)
  } catch (e) {
    setError((e as Error).message)
    if (pending) {
      const starting = e instanceof ApiError && e.starting
      if ((starting && pending.replay) || (e instanceof ApiError && e.status === 409 && e.code === 'TASK_ISOLATED')) {
        // A restart can reject this replay without resolving the original write.
        recoveryKey.value = pending.key
        appendError(' 已保留原请求标识，请在恢复后点击「核对旧请求」。')
        if (!pending.persisted) appendError('浏览器无法暂存请求，请勿刷新页面。')
      } else if (starting || (e instanceof ApiError && (e.status === 400 || e.status === 403 || e.status === 409))) {
        finishDraftRequest(pending)
        recoveryKey.value = ''
      } else {
        if (body === requestBody.value) recoveryKey.value = pending.key
        const action = recoveryKey.value ? '核对旧请求' : '创建草稿'
        setError(() => t('创建结果未确认，请保持内容不变，点击「{action}」重试。', { action: t(action) }),
          pending.persisted ? '本标签页刷新后，使用相同身份和内容重试可复用原请求。' : '浏览器无法暂存请求，请勿刷新页面。')
      }
    }
    if (e instanceof ApiError && (e.status === 409 || (original && e.uncertainWrite))) {
      if (original) {
        stale.value = true
        appendError(' 本次输入已保留在表单中，请返回核对最新任务后再编辑。')
      }
      emit('conflict', original)
    }
  } finally {
    if (original) emit('writing')
    busy.value = false
  }
}
</script>

<template>
  <Panel :title="t(review ? '核对已存任务' : original ? '编辑草稿' : '新建任务')" :busy="busy || managingGroup || (stale && loading)" @close="emit('close')">
    <section v-if="review && diff" class="draft-review" :aria-label="t('原请求与已存任务的差异')">
      <p class="notice external-update" ref="reviewNotice" tabindex="-1">
        {{ t('已存任务 {id}（{status}，版本 {version}）{result}。打开前会重新核对，不会覆盖任务或另建草稿。', {
          id: review.task.id, status: stages[review.task.status], version: review.task.version,
          result: t(diff.changed ? '与原请求不同' : '与原请求内容一致'),
        }) }}
      </p>
      <article v-for="(side, index) in diff.sides" :key="side.label">
        <h3>{{ t(side.label) }} · {{ t('{n} 位收件人', { n: side.recipients.length }) }}</h3>
        <strong :class="{ changed: diff.titleChanged }">{{ side.title }}</strong>
        <p :class="{ changed: diff.templateChanged }">
          {{ channels[side.channel].name }} · {{ templateLabel(side.templateId) }} V{{ side.version }}
        </p>
        <p :class="{ changed: diff.contentChanged }">{{ taskContent({
          templateId: side.templateId, templateVersion: side.version, content: side.content,
          variables: index === 0 ? review.pending.body.variables : review.task.variables,
        }) }}</p>
      </article>
      <article>
        <h3>{{ t('收件人变化') }}</h3>
        <p v-if="diff.added.length" class="added-recipients">{{ t('新增 {n} 位', { n: diff.added.length }) }} · {{ diff.added.join(t('、')) }}</p>
        <p v-if="diff.removed.length" class="removed-recipients">{{ t('移除 {n} 位', { n: diff.removed.length }) }} · {{ diff.removed.join(t('、')) }}</p>
        <p v-if="diff.reordered">{{ t('共同收件人的顺序已调整。') }}</p>
        <p v-else-if="!diff.added.length && !diff.removed.length">{{ t('名单及顺序未变。') }}</p>
        <details :open="diff.reordered">
          <summary>{{ t('查看完整名单') }}</summary>
          <p v-for="side in diff.sides" :key="side.label">{{ t(side.label) }} · {{ side.recipients.join(' → ') }}</p>
        </details>
      </article>
    </section>
    <form v-show="!review" id="new-task" @submit.prevent="submit()">
      <p v-if="externalUpdate" class="notice external-update" role="status">
        {{ t('其他标签页已更新这份草稿。当前输入已保留，保存时将核对版本。') }}
      </p>
      <div v-if="original?.revisionOf" class="rejection-note">
        <strong>{{ t('上一版驳回原因') }}</strong>
        <p>{{ rejectionReason(previousVersion) }}</p>
      </div>
      <fieldset :disabled="busy || managingGroup">
        <label for="title">{{ t('任务名称') }} <small>{{ titleCount }} / 60</small></label>
        <input id="title" v-model="displayTitle" :placeholder="t('输入便于识别的名称')" required autofocus/>
        <label for="template">{{ t('消息模板') }}</label>
        <select id="template" v-model="templateId" required>
          <option v-for="item in choices" :key="item.id" :value="item.id">{{ channels[item.channel].name }} · {{ templateName(item) }}</option>
        </select>
        <template v-if="variable">
          <label for="template-date">{{ dateLabel }}<small>{{ optionalDate ? t('可选') : t('必填') }}</small></label>
          <input id="template-date" :key="templateId" type="date" v-model="dateValue" :required="!optionalDate"
            :min="original && dateValue !== savedDate ? utcToday : undefined" max="9999-12-31"/>
          <p v-if="dateValue && dateProblem && !recoveryKey" class="invalid" role="alert">{{ dateProblem }}</p>
          <p v-else class="hint">
            {{ optionalDate ? t('留空保留 V1 原文，填写日期后升级至当前模板。') : t('请填写{label}。', { label: dateLabel }) }}
            {{ t('可选日期从 {date}（UTC）起。', { date: utcToday }) }}
          </p>
        </template>
        <div class="preview" v-if="preview">
          <div class="line"><ChannelIcon :channel="preview.channel"/>{{ t('{channel}预览', { channel: channels[preview.channel].name }) }}
            <span class="template-version">V{{ preview.version }}</span>
          </div>
          <p>{{ displayPreview }}</p>
          <div v-if="variable && dateValue && !dateProblem" class="delivery-policy">
            <span v-if="expiredDate">{{ t('原稿日期已过，更新日期后才能提交初审。') }}</span>
            <span v-else class="valid-until">{{ t('正文有效至 {date} 23:59:59 UTC', { date: dateValue }) }}</span>
          </div>
        </div>
        <label for="recipients">{{ t('虚拟收件人') }}
          <button type="button" class="text-btn" :disabled="!!recipients.trim()" @click="recipients = 'demo-001, demo-002, demo-010, demo-013, demo-025'">{{ t('填入示例') }}</button>
        </label>
        <textarea id="recipients" v-model="recipients" placeholder="demo-001, demo-002" rows="4" required spellcheck="false"></textarea>
        <p class="hint">{{ t('可用编号 demo-001 至 demo-999，用逗号、空格或换行分隔。每次最多 100 项，自动去重。') }}</p>
        <p v-if="problem" class="invalid" role="alert">{{ problem }}</p>
        <p v-else-if="entries.length" class="summary">
          {{ t('共 {n} 位收件人', { n: unique }) }}<span v-if="unique < entries.length">{{ t('，已合并 {n} 项重复编号', { n: entries.length - unique }) }}</span><span v-if="blocked">{{ t('，其中 {n} 位将被拦截', { n: blocked }) }}</span>
        </p>
      </fieldset>
      <div v-if="recoveryKey" class="notice legacy-request">
        <span>{{ variable
          ? t('发现相同内容的待确认请求。请先核对原任务，修改日期等内容会另建任务。')
          : t('发现相同内容的待确认请求。请先核对原任务，修改内容会另建任务。') }}</span>
        <button type="button" class="text-btn" :disabled="busy || managingGroup" @click="submit(true)">{{ t('核对旧请求') }}</button>
      </div>
    </form>
    <RecipientGroups v-if="canCreate(actor)" v-show="!review" :actor="actor" :entries="entries" :disabled="busy || stale" @lock="managingGroup = $event"
      @append="recipients = $event.join(', '); setError()"/>
    <template #footer>
      <p v-if="original && storageUnavailable && (busy || stale)" class="hint">{{ t('浏览器无法暂存待核对状态，请勿刷新页面。') }}</p>
      <div v-if="error" class="notice error" role="alert"><CircleAlert/>{{ error }}</div>
      <template v-if="stale && loadError">
        <div class="notice error" role="alert"><CircleAlert/>{{ t(loadError) }}</div>
        <button type="button" class="btn" :disabled="loading" @click="emit('conflict')">{{ t('重试刷新') }}</button>
      </template>
      <template v-else-if="review">
        <button type="button" class="btn primary open-reviewed" :disabled="busy" @click="openReviewedTask">{{ t('确认打开已存任务') }}</button>
        <button type="button" class="btn" :disabled="busy" @click="review = undefined; setError()">{{ t('返回表单') }}</button>
      </template>
      <button v-else type="button" class="btn" :disabled="busy || managingGroup || (stale && loading)" @click="emit('close')">
        {{ stale ? t('返回核对最新任务') : t('取消') }}
      </button>
      <button v-if="!review" type="submit" form="new-task" class="btn primary" :disabled="busy || managingGroup || stale || !!problem || !!dateProblem">
        <RefreshCw v-if="busy" class="spin"/><Save v-else-if="original"/><FilePlus2 v-else/>
        {{ original ? t('保存修改') : t('创建草稿') }}
      </button>
    </template>
  </Panel>
</template>

<style scoped>
.draft-review { overflow-wrap: anywhere; font-size: 13px; color: #47546b }
.draft-review article { border: 1px solid var(--line); padding: 14px; border-radius: 10px; margin-top: 12px }
.draft-review article:first-of-type { background: #f8f9fc }
.draft-review h3 { font-size: 13px; margin-bottom: 8px; color: var(--ink) }
.draft-review article p { white-space: pre-wrap; margin-top: 6px }
.draft-review .changed, .draft-review summary { color: var(--accent) }
.draft-review summary { cursor: pointer; margin-top: 8px }
.draft-review .added-recipients { color: #087958 }
.draft-review .removed-recipients { color: #b83c50 }
.open-reviewed { margin-right: auto }
.legacy-request button { flex-shrink: 0 }
.legacy-request:lang(en) { flex-wrap: wrap }
.legacy-request:lang(en) span { flex-basis: 100% }
</style>
