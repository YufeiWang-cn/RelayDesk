<script setup lang="ts">
import { en, toggleLanguage } from './i18n'
</script>

<template>
  <button type="button" class="language-switch" :lang="en ? 'zh-CN' : 'en'"
    :aria-label="en ? '切换到中文' : 'Switch to English'" @click="toggleLanguage">
    {{ en ? '中文' : 'English' }}
  </button>
</template>

<style scoped>
.language-switch {
  flex: none;
  padding: 5px 9px;
  min-height: 32px;
  color: #4147bf;
  border: 1px solid #d6dcf8;
  border-radius: 8px;
  background: white;
  font-size: 13px;
  font-weight: 580;
}
.language-switch:hover { background: #eff1ff }
@media (max-width: 485px) {
  .language-switch { padding: 4px 6px; font-size: 12px }
}
</style>
