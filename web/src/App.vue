<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  ArrowRight, ChartColumn, Check, ChevronLeft, ChevronRight, CircleAlert, CircleCheck, CircleHelp, ClipboardCheck,
  FileText, Inbox, Layers, ListChecks, Menu, Plus, RefreshCw, Search, Send, ShieldCheck, X,
} from '@lucide/vue'
import { t, en } from './i18n'
import LanguageSwitch from './LanguageSwitch.vue'
import ChannelIcon from './ChannelIcon.vue'
import ActorPicker from './ActorPicker.vue'
import { canCreate, type Actor } from './actors'
import DeliveryInsights from './DeliveryInsights.vue'
import SchedulerHealth from './SchedulerHealth.vue'
import IsolationNotice from './IsolationNotice.vue'
import Panel from './Panel.vue'
import TaskForm from './TaskForm.vue'
import TaskDetails from './TaskDetails.vue'
import { channelIds, channels, localTime, request, stages, taskTitle, templateName, templateContent, variableLabel, type Template } from './relay'
import { useTaskDesk } from './taskDesk'

const pages = {
  tasks: { title: '群发任务', description: '管理任务审批、模拟发送与投递回执。' },
  templates: { title: '消息模板', description: '选择预设内容，快速创建群发任务。' },
  insights: { title: '投递分析', description: '核对首发、重试恢复和过期未投递记录。' },
}
const actor = ref<Actor>('AUTHOR')
const templates = ref<Template[]>([])
const templateError = ref('')
let catalogRead: Promise<void> | undefined
function refreshTemplates() {
  if (catalogRead) return catalogRead
  catalogRead = request<Template[]>('templates').then(result => {
    templates.value = result
    templateError.value = ''
  }).catch((failure: Error) => {
    templateError.value = failure.message
  }).finally(() => { catalogRead = undefined })
  return catalogRead
}

const { page, showMenu, isolation, modal, error, state, listing, updates, writes, reports, dialog, list,
  navigate, load, readFamily } = useTaskDesk(actor, refreshTemplates)
const { overview, catalogue, detail, ready, taskId } = state
const { channel, stage, query, currentPage, loading, pending: listPending } = listing
const { unverified, storageUnavailable, trackWrite, markUnverified } = writes
const { reportRevision, localReportRevision, pendingDeliveries, reported } = reports
const { templateId, sourceTask, previousVersion, revisionTask, retryTask, attempts, failedLink, detailPanel,
  openTask, newTask, closeForm, edited, createdDraft, applicationSaved, save, checkedApplication } = dialog
const { page: taskPage, numPages, changingFilter } = list
const title = computed(() => t(pages[page.value].title))
watch(title, name => { document.title = name + ' · RelayDesk' }, { immediate: true })
const counts = computed(() => [
  { label: '全部任务', id: 'ALL', count: taskPage.value.all, icon: Layers },
  { label: '待审核', id: 'AUDIT', count: taskPage.value.audit, icon: ClipboardCheck },
  { label: '待发送', id: 'APPROVED', count: taskPage.value.approved, icon: Send },
  { label: '已完成', id: 'COMPLETED', count: taskPage.value.completed, icon: CircleCheck },
] as const)
const keyword = computed(() => query.value.trim().toLowerCase())
const filteredTemplates = computed(() => templates.value.filter(t =>
  (channel.value === 'ALL' || channel.value === t.channel) &&
  ([t.name, t.content, templateName(t), templateContent(t)].join(' ')).toLowerCase().includes(keyword.value)))
const hasFilters = computed(() => !!query.value || stage.value !== 'ALL' || channel.value !== 'ALL')
</script>

<template>
  <div class="shell" @keydown.esc="showMenu = false">
    <button v-if="showMenu" class="menu-scrim" :aria-label="t('关闭导航')" @click="showMenu = false"></button>
    <aside :class="{ open: showMenu }">
      <div class="brand"><img src="/relay.svg" width="36" height="36" alt=""/>RelayDesk
        <button class="icon-btn mobile" :aria-label="t('关闭导航')" @click="showMenu = false"><X/></button>
      </div>
      <nav :aria-label="t('工作区')">
        <h3>{{ t('工作区') }}</h3>
        <button :class="{ chosen: page === 'tasks' && channel === 'ALL' }" @click="navigate('tasks')">
          <ListChecks/> {{ t('群发任务') }}
        </button>
        <button :class="{ chosen: page === 'templates' }" @click="navigate('templates')">
          <FileText/> {{ t('消息模板') }}
        </button>
        <button :class="{ chosen: page === 'insights' }" @click="navigate('insights')">
          <ChartColumn/> {{ t('投递分析') }}
        </button>
        <h3>{{ en ? 'Channels' : t('投递通道') }}</h3>
        <button v-for="c in channelIds" :key="c" :class="{ chosen: page === 'tasks' && channel === c }" @click="navigate('tasks', c)">
          <component :is="channels[c].icon"/> {{ channels[c].name }} <small v-if="!en">{{ c }}</small>
        </button>
      </nav>
      <div class="aside-base">
        <button class="guide" @click="modal = 'help'; showMenu = false">
          <ShieldCheck :size="22"/>
          <strong>{{ t('安全模拟环境') }}</strong>
          <span>{{ t('仅使用虚拟收件人，所有消息均在本地模拟投递。') }}</span>
          <b>{{ t('查看规则') }} <ArrowRight :size="14"/></b>
        </button>
      </div>
    </aside>
    <main>
      <header class="topbar">
        <button class="icon-btn mobile" :aria-label="t('显示导航')" @click="showMenu = true"><Menu/></button>
        <strong>{{ t('多渠道消息投递沙箱') }}</strong>
        <div class="tools">
          <LanguageSwitch expanded/>
          <span class="mode"><i></i>{{ t('本地模拟') }}</span>
          <ActorPicker v-model="actor" :disabled="loading || !!modal"/>
          <button class="icon-btn" :title="t('刷新数据')" :aria-label="t('刷新数据')" :disabled="loading" @click="load()">
            <RefreshCw :class="{ spin: loading }"/>
          </button>
          <button class="icon-btn" :title="t('模拟规则')" :aria-label="t('模拟规则')" @click="modal = 'help'"><CircleHelp/></button>
        </div>
      </header>
      <div class="workspace">
        <div class="heading">
          <div>
            <h1>{{ title }}</h1>
            <p>{{ t(pages[page].description) }}</p>
          </div>
          <button v-if="canCreate(actor)" class="btn primary" :disabled="!templates.length" @click="newTask()"><Plus/>{{ t('新建任务') }}</button>
        </div>
        <p v-if="!canCreate(actor) && page !== 'insights'" class="actor-hint">{{ t('如需新建任务或管理分组，请切换为「创建人」或「管理员」。') }}</p>
        <div v-if="templateError" class="notice error" role="alert">
          <CircleAlert :size="17"/> {{ t('模板未更新。') }} {{ t(templateError) }}
          <button class="text-btn" @click="refreshTemplates()">{{ t('重试加载模板') }}</button>
        </div>
        <div v-if="error" class="notice error" role="alert">
          <CircleAlert :size="17"/> {{ t(error) }} <button class="text-btn" @click="load()">{{ t('重试') }}</button>
        </div>
        <p v-if="overview?.pending" class="notice external-update" role="status">
          {{ t('正在核验历史任务，还剩 {n} 条。当前只列出已核验的任务，完成后会自动更新。', { n: overview.pending }) }}
        </p>
        <IsolationNotice v-if="isolation.count" :key="isolation.read" :count="isolation.count" :loading="loading" @refresh="load()"/>
        <div v-if="updates.pending.size && !modal" class="notice external-update" role="status">
          {{ t('其他标签页有任务更新。') }}<button class="text-btn" :disabled="loading" @click="load()">{{ t('刷新任务列表') }}</button>
        </div>
        <div v-if="page === 'tasks'" class="metrics">
          <button v-for="m in counts" :key="m.id" :class="['metric', m.id, { active: stage === m.id && channel === 'ALL' && !query }]"
            :aria-pressed="stage === m.id && channel === 'ALL' && !query" @click="navigate('tasks','ALL',m.id)">
            <span>{{ t(m.label) }}</span><strong>{{ ready ? m.count : '–' }}</strong>
            <i><component :is="m.icon" /></i>
          </button>
        </div>

        <template v-if="page === 'insights'">
          <DeliveryInsights v-if="ready" :tasks="catalogue" :remote="!!overview" :revision="reportRevision"
            @reported="reported"
            :local-revision="localReportRevision"
            :report-token="overview?.reportToken" :pending-deliveries="pendingDeliveries"
            :isolated="isolation.count" :verifying="!!overview?.pending" @open="openTask"/>
          <div v-else-if="loading" class="empty"><RefreshCw class="spin"/><strong>{{ t('正在加载') }}</strong></div>
          <SchedulerHealth/>
        </template>
        <section v-else :class="{ board: page === 'tasks' }">
          <header class="board-head">
            <h2 v-if="page === 'tasks'">{{ t('任务列表') }}</h2>
            <div class="filters">
              <label class="search">
                <Search :size="17"/>
                <input type="search" v-model="query" @input.capture="listing.onInput"
                  :placeholder="t(page === 'tasks' ? '搜索任务名称或编号' : '搜索模板名称或内容')" :aria-label="t('搜索')"/>
              </label>
              <select v-model="channel" :aria-label="t('投递通道')">
                <option value="ALL">{{ t('全部通道') }}</option>
                <option v-for="c in channelIds" :key="c" :value="c">{{ channels[c].name }}</option>
              </select>
              <select v-if="page === 'tasks'" v-model="stage" :aria-label="t('任务状态')">
                <option value="ALL">{{ t('全部状态') }}</option>
                <option value="AUDIT">{{ t('待审核') }}</option>
                <option v-for="(label, name) in stages" :key="name" :value="name">{{ label }}</option>
              </select>
            </div>
          </header>
          <div class="empty" v-if="!ready || (page === 'tasks' && changingFilter) || !(page === 'tasks' ? taskPage.rows : filteredTemplates).length">
            <RefreshCw class="spin" v-if="listPending"/><Inbox v-else/>
            <strong>{{ t(listPending ? '正在加载' : !ready || (page === 'tasks' && changingFilter) ? '数据暂不可用' : hasFilters ? '没有符合条件的结果' : page === 'tasks' ? '暂无群发任务' : '暂无可用模板') }}</strong>
            <button v-if="ready && hasFilters" class="text-btn" @click="navigate(page)">{{ t('清空筛选') }}</button>
            <button v-else-if="ready && page === 'tasks' && templates.length && canCreate(actor)" class="text-btn" @click="newTask()">{{ t('创建第一条任务') }}</button>
          </div>
          <template v-else-if="page === 'tasks'">
            <table>
              <thead>
                <tr><th>{{ t('任务名称') }}</th><th>{{ t('投递通道') }}</th><th>{{ t('收件人') }}</th><th>{{ t('任务状态') }}</th><th>{{ t('创建时间') }}</th><th>{{ t('操作') }}</th></tr>
              </thead>
              <tbody>
                <tr v-for="task in taskPage.rows" :key="task.id" @click="openTask(task.id)">
                  <td class="task-title">
                    <strong :title="taskTitle(task)">{{ taskTitle(task) }}</strong>
                    <small :title="task.id">{{ task.id }}</small>
                  </td>
                  <td class="task-channel"><ChannelIcon :channel="task.channel"/>{{ channels[task.channel].name }}</td>
                  <td class="task-count">{{ task.recipientCount }} <span v-if="!en">人</span></td>
                  <td class="task-stage">
                    <span v-if="unverified.has(task.id)" class="badge PENDING">{{ t('待核对') }}</span>
                    <span v-else :class="['badge',task.status]">{{ stages[task.status] }}</span>
                  </td>
                  <td class="task-time">
                    {{ localTime(task.createdAt) }}
                    <time v-if="!unverified.has(task.id) && task.status === 'SCHEDULED' && task.scheduledAt" :datetime="task.scheduledAt"
                      :title="t('计划发送时间（本机）{time}', { time: localTime(task.scheduledAt, true) })">
                      {{ t('定时 {time}', { time: localTime(task.scheduledAt, true).slice(5) }) }}
                    </time>
                  </td>
                  <td class="task-open"><button class="text-btn" :aria-label="t('查看 {title}', { title: taskTitle(task) })" @click.stop="openTask(task.id)">{{ t('详情') }} <ChevronRight :size="15"/></button></td>
                </tr>
              </tbody>
            </table>
            <footer class="paging">
              <span>{{ t('共 {n} 条', { n: taskPage.total }) }}</span>
              <button class="icon-btn" :disabled="currentPage === 1" :aria-label="t('上一页')" @click="currentPage--"><ChevronLeft/></button>
              <b>{{ currentPage }} / {{ numPages }}</b>
              <button class="icon-btn" :disabled="currentPage === numPages" :aria-label="t('下一页')" @click="currentPage++"><ChevronRight/></button>
            </footer>
          </template>
          <div v-else class="templates">
            <article v-for="item in filteredTemplates" :key="item.id">
              <div class="line"><ChannelIcon :channel="item.channel"/><span>{{ channels[item.channel].name }}<template v-if="!en"> · {{ item.channel }}</template></span>
                <span class="template-version">V{{ item.version }}</span>
              </div>
              <h2>{{ templateName(item) }}</h2>
              <small v-if="item.dateVariable" class="catalog-variable">{{ t('需填写{field}', { field: variableLabel(item) }) }}</small>
              <p>{{ templateContent(item) }}</p>
              <button v-if="canCreate(actor)" class="text-btn" @click="newTask(item.id)">{{ t('使用模板') }} <ArrowRight :size="16"/></button>
            </article>
          </div>
        </section>
      </div>
    </main>
    <TaskForm v-if="modal === 'new' || modal === 'edit'" :actor="actor" :templates="templates" :initial-id="templateId"
      :initial-channel="channel" :draft="modal === 'edit' ? detail : undefined" :loading="loading" :load-error="error"
      :previous-version="modal === 'edit' ? previousVersion : undefined"
      :external-update="modal === 'edit' && updates.pending.has(taskId)"
      :storage-unavailable="storageUnavailable" @writing="trackWrite"
      :read-family="readFamily"
      @close="closeForm" @created="createdDraft" @edited="edited" @conflict="load"/>
    <TaskDetails v-if="modal === 'details' && detail" ref="detailPanel" v-model:actor="actor" :key="detail.id" :task="detail" :templates="templates"
      :source-task="sourceTask" :retry-task="retryTask" :loading="loading" :load-error="error"
      :external-update="updates.pending.has(detail.id) || updates.affectsFamily(detail)"
      :remote="!!overview" :read-family="readFamily" @application-saved="applicationSaved"
      :link-error="failedLink?.message" @retry-link="failedLink && openTask(failedLink.id)"
      :previous-version="previousVersion" :revision-task="revisionTask" :attempts="attempts"
      :unverified="unverified.has(detail.id)" :pending-since="unverified.get(detail.id)?.since"
      :pending-application="unverified.get(detail.id)?.application" @checked-application="checkedApplication"
      :storage-unavailable="storageUnavailable" @writing="trackWrite" @uncertain="markUnverified"
      @close="modal = null" @edit="modal = 'edit'" @changed="save" @conflict="load" @open="openTask"
      @created="(task, family) => save(task, true, family)"/>
    <Panel v-if="modal === 'help'" compact :title="t('模拟投递规则')" @close="modal = null">
      <div class="rules">
        <h3>{{ t('演示身份') }}</h3>
        <p>{{ t('身份切换仅模拟操作分工，不作真实登录验证。创建人和管理员可建任务、维护分组。创建任务的身份负责提交和投递。管理员也能取消任务。') }}</p>
        <p>{{ t('请手动切换为初审员、复核员完成两级审核。管理员可参与其中一级，任何身份都不能审核自己创建的任务或包办两级审核。') }}</p>
        <h3>{{ t('从草稿到回执') }}</h3>
        <p>{{ t('保存草稿后，可继续编辑。确认提交初审后，分别确认初审与复核结果。两次审核都可以填写意见并驳回。复核通过后还需选择模拟发送或定时发送。') }}</p>
        <h3>{{ t('定时发送') }}</h3>
        <p>{{ t('复核通过后可选择本机未来时间。服务每轮检查后等待 2 秒，有积压时一轮最多处理 5 批，重启后同样按任务的延迟策略处理。延迟未超过上限时仍可自动投递，也可在投递前撤销定时。') }}</p>
        <h3>{{ t('超时与人工确认') }}</h3>
        <p>{{ t('超过最大延迟后不能撤销定时。系统按任务策略将其标记为「已过期」或「待人工确认」，并清除排期。只有创建该任务的身份能恢复待发送，之后还需手动模拟发送或重新排期。创建人和管理员也可取消待人工确认的任务。') }}</p>
        <h3>{{ t('正文有效期') }}</h3>
        <p>{{ t('调研截止日期和活动日期按 UTC 计算。次日 00:00 起，即使仍在允许延迟的时间内，未完成审核、待发送、已排期或待人工确认的任务也会过期，不再投递。普通草稿可编辑日期后再提交。') }}</p>
        <h3>{{ t('驳回后修订') }}</h3>
        <p>{{ t('普通任务被驳回后保留原件和意见，创建修订草稿并修改后重新审核。失败重试任务不支持修订。') }}</p>
        <p>{{ t('打开「修订对比」可核对标题、通道、模板版本、正文和收件人变化。调研修订稿需补齐截止日期后才能提交初审。') }}</p>
        <h3>{{ t('模板日期与版本') }}</h3>
        <p>{{ t('新建或改用调研、活动模板时，请选择今天（UTC）或之后的日期。旧版普通草稿只改名称或收件人会保留原文。填写或修改日期后，预览将采用当前版本的模板。') }}</p>
        <h3>{{ t('虚拟收件人') }}</h3>
        <p>{{ t('每次可输入 1 至 100 项，编号范围为 demo-001 至 demo-999。重复编号会自动合并。') }}</p>
        <h3>{{ t('模拟结果') }}</h3>
        <p>{{ t('demo-013 和 demo-099 会被拦截。尾号为 0 的编号首次投递失败。另有三个通道演练编号，其他编号首次送达。所有通道均不会向外部发送消息。') }}</p>
        <p>{{ t('用 demo-991、demo-992、demo-993 比较通道。短信依次为临时失败、送达、持续失败，邮件依次为持续失败、临时失败、送达，RCS 依次为送达、持续失败、临时失败。') }}</p>
        <h3>{{ t('投递分析与回执') }}</h3>
        <p>{{ t('投递分析分别统计已完成的首发与重试。过期任务单独列出，未投递和拦截人次均不进入送达率。打开已完成或已过期任务的「收件人与回执」，可按当前筛选导出 CSV。过期记录时间为系统处理时间（UTC）。') }}</p>
        <h3>{{ t('重试失败项') }}</h3>
        <p>{{ t('重试仅面向原任务发送失败的收件人。实际重试投递一次后不能再次重试。临时失败会恢复，持续失败和编号能被 20 整除的仍会失败。') }}</p>
        <h3>{{ t('重新申请') }}</h3>
        <p>{{ t('尚未投递的重试被驳回或取消后，创建人可重新申请，沿用原文和失败名单。模板日期已过时无法重新申请重试。') }}</p>
        <p>{{ t('已取消的修订可保留修改重新申请。已驳回的修订则从该版本继续修订。新草稿都要重新提交初审。原件会打开最新申请，可在详情中查看历次申请。') }}</p>
      </div>
      <template #footer><button class="btn primary" @click="modal = null"><Check/>{{ t('知道了') }}</button></template>
    </Panel>
  </div>
</template>
