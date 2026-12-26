<script setup lang="ts">
import { computed, ref } from 'vue'
import { ChevronRight, CircleCheck, Inbox, Info } from '@lucide/vue'
import ChannelIcon from './ChannelIcon.vue'
import { deliveryReport } from './deliveryReport'
import { channels, type Channel, type Task } from './relay'

const props = defineProps<{ tasks: Task[] }>()
const emit = defineEmits<{ open: [id: string] }>()
const selected = ref<Channel | 'ALL'>('ALL')
const report = computed(() => deliveryReport(props.tasks, selected.value))
const total = computed(() => report.value.total)
const scope = computed(() => selected.value === 'ALL' ? '全部通道' : channels[selected.value].name)
function rate(count: number, attempted: number) {
  return attempted ? (100 * count / attempted).toFixed(1) + '%' : '—'
}
function share(count: number, attempted: number) {
  return (attempted ? 100 * count / attempted : 0) + '%'
}
const portions = computed(() => {
  const { delivered, recovered, remaining } = total.value
  return [
    { id: 'delivered', name: '首次送达', count: delivered },
    { id: 'recovered', name: '重试恢复', count: recovered },
    { id: 'remaining', name: '仍未送达', count: remaining },
  ] as const
})
const emptyTitle = computed(() => {
  if (!total.value.tasks) return '暂无已完成的首发任务'
  if (!total.value.attempted) return '暂无实际投递记录'
  return '已全部送达'
})
</script>

<template>
  <div class="delivery-insights">
    <div class="overview">
      <section class="summary board" aria-label="送达概览" aria-live="polite">
        <div class="section-title">
          <h2>送达概览</h2>
          <span>{{ scope }} · <b data-metric="tasks">{{ total.tasks }}</b> 个首发任务</span>
        </div>
        <div class="breakdown">
          <div class="ring" :class="{ blank: !total.attempted }" :style="{
            '--first': share(total.delivered, total.attempted),
            '--sent': share(total.delivered + total.recovered, total.attempted),
          }">
            <div>
              <span>送达率</span>
              <strong data-metric="rate">{{ rate(total.delivered + total.recovered, total.attempted) }}</strong>
            </div>
          </div>
          <dl class="legend">
            <div v-for="part in portions" :key="part.id" :class="part.id">
              <dt>{{ part.name }}</dt>
              <dd>
                <strong :data-metric="part.id">{{ part.count }}</strong>
                <span :data-metric="part.id === 'delivered' ? 'firstRate' : undefined">{{ rate(part.count, total.attempted) }}</span>
              </dd>
            </div>
          </dl>
        </div>
        <dl class="totals">
          <div><dt>首发尝试</dt><dd><strong data-metric="attempted">{{ total.attempted }}</strong> 人次</dd></div>
          <div><dt>首发失败</dt><dd><strong data-metric="failed">{{ total.failed }}</strong> 人次</dd></div>
          <div><dt>已拦截</dt><dd><strong data-metric="blocked">{{ total.blocked }}</strong> 人次</dd></div>
        </dl>
      </section>

      <section class="comparison board" aria-label="通道对比">
        <div class="section-title">
          <h2>通道对比</h2>
          <button type="button" class="reset" :aria-pressed="selected === 'ALL'" @click="selected = 'ALL'">全部通道</button>
        </div>
        <div class="channel-list">
          <button v-for="item in report.channels" :key="item.channel" type="button"
            :aria-label="'筛选' + channels[item.channel].name" :aria-pressed="selected === item.channel"
            :aria-describedby="'delivery-' + item.channel" @click="selected = item.channel">
            <ChannelIcon :channel="item.channel"/>
            <span class="channel-summary" :id="'delivery-' + item.channel">
              <strong>{{ channels[item.channel].name }}</strong>
              <span>{{ item.attempted }} 人次</span>
              <b>{{ rate(item.delivered + item.recovered, item.attempted) }}</b>
              <span class="track" aria-hidden="true">
                <i class="delivered" :style="{ width: share(item.delivered, item.attempted) }"></i>
                <i class="recovered" :style="{ width: share(item.recovered, item.attempted) }"></i>
                <i class="remaining" :style="{ width: share(item.remaining, item.attempted) }"></i>
              </span>
            </span>
          </button>
        </div>
      </section>
    </div>

    <p class="method">
      <Info :size="15" aria-hidden="true"/>
      <span>按已完成的首发任务统计人次，同一收件人在不同任务中分别计数。送达率为首次送达与重试恢复之和除以首发尝试，拦截不计入分母。</span>
    </p>

    <section class="unresolved board" aria-label="仍未送达的任务">
      <div class="section-title">
        <h2>仍未送达的任务</h2>
        <span>{{ report.unresolved.length }} 个任务 · {{ total.remaining }} 人次</span>
      </div>
      <template v-if="report.unresolved.length">
        <div class="row-layout columns" aria-hidden="true">
          <span>首发任务</span><span>首发失败</span><span>重试恢复</span><span>仍未送达</span><span>操作</span>
        </div>
        <ul>
          <li v-for="entry in report.unresolved" :key="entry.task.id" class="row-layout unresolved-row" :data-task-id="entry.task.id">
            <div class="task">
              <ChannelIcon :channel="entry.task.channel"/>
              <div>
                <strong :title="entry.task.title">{{ entry.task.title }}</strong>
                <small>{{ channels[entry.task.channel].name }} · {{ entry.task.id }}</small>
              </div>
            </div>
            <span><small>首发失败</small>{{ entry.failed }}</span>
            <span><small>重试恢复</small>{{ entry.recovered }}</span>
            <span class="outstanding"><small>仍未送达</small>{{ entry.remaining }}</span>
            <button type="button" class="text-btn" :aria-label="'查看原任务 ' + entry.task.title" @click="emit('open', entry.task.id)">
              查看原任务 <ChevronRight :size="15"/>
            </button>
          </li>
        </ul>
      </template>
      <div v-else class="state" role="status">
        <CircleCheck v-if="total.attempted" class="complete" :size="31"/>
        <Inbox v-else :size="31"/>
        <strong>{{ emptyTitle }}</strong>
        <p v-if="total.attempted">当前范围内的 {{ total.attempted }} 人次均已送达。</p>
        <p v-else-if="selected !== 'ALL'">可切换到其他通道查看投递结果。</p>
        <p v-else>完成模拟发送后，可在这里查看投递结果。</p>
      </div>
    </section>
  </div>
</template>

<style scoped>
.delivery-insights {
  --first-color: #595fe7;
  --recovery-color: #15b89b;
  --failure-color: #f27b76;
  --pad: clamp(18px, 1.9vw, 26px);
  font-size: 13px;
  color: var(--sub);
}
.overview { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(325px, 1fr); gap: 20px }
.summary, .comparison { display: flex; flex-direction: column; padding: 18px var(--pad) 20px }
.section-title { display: flex; justify-content: space-between; align-items: center; gap: 8px; min-height: 31px }
.section-title span { font-size: 12px }
.section-title b { font-weight: 600 }
.breakdown { display: flex; align-items: center; gap: clamp(20px, 3.2vw, 52px); padding: 21px 0 24px; flex: 1 }
.ring {
  width: clamp(125px, 11vw, 158px);
  aspect-ratio: 1;
  border-radius: 50%;
  flex-shrink: 0;
  display: grid;
  padding: 13px;
  background: conic-gradient(var(--first-color) 0 var(--first), var(--recovery-color) var(--first) var(--sent), var(--failure-color) var(--sent) 100%);
}
.ring.blank { background: #e9edf6 }
.ring > div {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-direction: column;
  gap: 3px;
  border-radius: 50%;
  background: white;
  font-size: 12px;
}
.ring strong { font-size: clamp(20px, 1.9vw, 27px); color: var(--ink); letter-spacing: -.7px; font-weight: 660 }
dl, dd, ul { margin: 0; padding: 0 }
.legend { flex: 1; min-width: 0 }
.legend > div, .legend dt, .legend dd { display: flex; align-items: center }
.legend > div { justify-content: space-between; gap: 8px; padding: 11px 0 }
.legend > div + div { border-top: 1px solid #eff1f7 }
.legend dt { gap: 9px; color: #485671; white-space: nowrap }
.delivered { --tone: var(--first-color) }
.recovered { --tone: var(--recovery-color) }
.remaining { --tone: var(--failure-color) }
.legend dt::before { content: ''; width: 9px; height: 9px; background: var(--tone); border-radius: 3px }
.legend dd { gap: clamp(10px, 1.5vw, 23px); text-align: right }
.legend dd strong { font-size: 16px; font-weight: 630; color: #26324a }
.legend dd span { width: 53px; font-size: 12px }
.totals { display: grid; grid-template-columns: repeat(3, 1fr); padding-top: 16px; border-top: 1px solid var(--line); font-size: 12px }
.totals > div { text-align: center }
.totals > div + div { border-left: 1px solid var(--line) }
.totals dd { margin-top: 4px }
.totals strong { font-size: 19px; color: var(--ink); font-weight: 630 }
.reset { font-weight: 540; font-size: 12px; color: var(--accent); padding: 7px 11px; border-radius: 7px }
.reset:hover, .reset[aria-pressed=true] { background: var(--soft) }
.channel-list { display: grid; gap: 9px; flex: 1; margin-top: 17px }
.channel-list button {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--line);
  text-align: left;
}
.channel-list button:hover { border-color: #c2c7fa; background: #fafaff }
.channel-list button[aria-pressed=true] { border-color: #989ff4; background: #f6f7ff; box-shadow: inset 0 0 0 1px #e6e8ff }
.channel-summary {
  flex: 1;
  display: grid;
  grid-template-columns: auto 1fr auto;
  align-items: baseline;
  gap: 10px 8px;
  font-size: 12px;
}
.channel-summary strong { font-size: 13px; font-weight: 580; color: #3a4760 }
.channel-summary b { color: var(--ink); font-weight: 620; font-size: 15px }
.track { grid-column: 1/-1; display: flex; height: 6px; background: #edf0f7; border-radius: 5px; overflow: hidden }
.track i { background: var(--tone) }
.method { display: flex; align-items: flex-start; gap: 7px; font-size: 12px; padding: 14px 2px 18px }
.method svg { margin-top: 3px }
.unresolved .section-title { padding: 19px var(--pad) }
.row-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) repeat(3, minmax(80px, 13%)) 108px;
  align-items: center;
  padding: 0 var(--pad);
  gap: 12px;
  text-align: right;
}
.columns { background: #f8f9fc; border-top: 1px solid #eef0f6; font-size: 12px; min-height: 42px }
.columns :first-child { text-align: left }
.unresolved-row { border-top: 1px solid #edf0f5; color: #45516a; min-height: 70px; position: relative; font-size: 14px }
.unresolved-row:hover { background: #fafbff }
.task { display: flex; align-items: center; gap: 12px; text-align: left; min-width: 0 }
.task > div { min-width: 0 }
.task strong, .task small { display: block; overflow: hidden; white-space: nowrap; text-overflow: ellipsis }
.task strong { font-size: 14px; font-weight: 580; color: #26324a }
.task small { color: #7e8ba2; font-size: 11px; margin-top: 4px }
.unresolved-row > span small { display: none }
.outstanding { color: var(--red); font-weight: 630 }
.unresolved-row .text-btn { justify-self: end; min-height: 38px }
.unresolved-row .text-btn::after { position: absolute; inset: 0; content: '' }
.state { padding: 32px 16px 42px; text-align: center; border-top: 1px solid var(--line) }
.state svg { color: #8c99b4 }
.state .complete { color: #119d7d }
.state strong { display: block; margin: 10px 0 4px; color: #384663; font-weight: 590; font-size: 15px }
@media (max-width: 810px) {
  .overview { grid-template-columns: minmax(0, 1fr); gap: 14px }
  .breakdown { justify-content: space-evenly; gap: 16px }
  .legend { max-width: 330px }
  .channel-list { margin-top: 12px; gap: 7px }
  .channel-list button { padding: 10px 12px }
  .row-layout { grid-template-columns: minmax(0, 1fr) repeat(3, 72px) 96px; gap: 8px }
}
@media (max-width: 620px) {
  .delivery-insights { --pad: 15px }
  .summary, .comparison { padding-block: 12px 15px }
  .section-title h2 { font-size: 16px }
  .unresolved .section-title { padding-block: 16px }
  .columns { display: none }
  .unresolved-row { grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px 6px; padding-block: 13px }
  .task { grid-column: 1/3; gap: 8px }
  .unresolved-row .text-btn { grid-column: 3; grid-row: 1; font-size: 12px }
  .unresolved-row > span { display: flex; flex-direction: column; align-items: center; gap: 4px }
  .unresolved-row > span small { display: block; font-size: 11px; color: var(--sub); font-weight: 400 }
  .method { padding-block: 11px 14px }
}
@media (max-width: 440px) {
  .breakdown { gap: 13px; padding-block: 15px 19px }
  .ring { width: 106px; padding: 10px }
  .ring strong { font-size: 19px }
  .legend dt { gap: 6px; font-size: 12px }
  .legend dd { gap: 4px }
  .legend dd span { width: 46px; font-size: 11px }
  .legend dd strong { font-size: 14px }
  .legend > div { padding: 9px 0; gap: 4px }
  .totals strong { font-size: 17px }
  .channel-list button { gap: 9px }
}
@media (max-width: 350px) {
  .ring { width: 90px; padding: 8px }
  .ring strong { font-size: 17px }
  .legend dd { flex-direction: column; align-items: end; gap: 0 }
}
</style>
