<script setup lang="ts">
import { t } from './i18n'
import { demoActors, type Actor } from './actors'

defineProps<{ disabled: boolean }>()
const actor = defineModel<Actor>({ required: true })
</script>

<template>
  <div class="actor-picker" :title="t('仅用于本地演示，无需登录')">
    <span>{{ t('演示身份') }}</span>
    <select :aria-label="t('演示身份')" v-model="actor" :disabled="disabled">
      <option v-for="(label, value) in demoActors" :key="value" :value="value">{{ label }}</option>
    </select>
  </div>
</template>

<style scoped>
.actor-picker { display: flex; align-items: center; gap: 8px; white-space: nowrap; color: var(--sub); font-size: 12px }
.actor-picker select {
  min-height: 34px;
  width: auto;
  color: #4147bf;
  padding: 0 32px 0 11px;
  border-color: #dbdffb;
  background-color: #f7f8ff;
  font-weight: 580;
  font-size: 13px;
}
.actor-picker select:hover:enabled { border-color: #acb1f8 }
@media (max-width: 485px) {
  .actor-picker { gap: 5px; font-size: 11px }
  .actor-picker select { padding: 0 24px 0 8px; background-position: right 5px center; font-size: 12px }
}
</style>
