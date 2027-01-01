<script setup lang="ts">
import { t } from './i18n'
import { failureReason, receiptLabels, type Task } from './relay'

defineProps<{ receipt: Task['receipts'][number] }>()
</script>

<template>
  <div class="receipt">
    <div>
      <code>{{ receipt.recipient }}</code>
      <small v-if="receipt.status === 'FAILED'" class="failure-reason">
        {{ receipt.failureReason ? failureReason(receipt.failureReason) : t('历史回执未记录失败原因') }}
      </small>
    </div>
    <span :class="['badge', receipt.status]">{{ receiptLabels[receipt.status] }}</span>
  </div>
</template>

<style scoped>
.failure-reason { display: block; margin-top: 4px; color: var(--sub); font-size: 12px; overflow-wrap: anywhere }
.badge { flex-shrink: 0 }
</style>
