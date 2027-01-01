<script setup lang="ts">
import { en, toggleLanguage } from './i18n'

defineProps<{ expanded?: boolean }>()
</script>

<template>
  <div v-if="expanded" class="language-switch choices" role="group" :aria-label="en ? 'Interface language' : '界面语言'">
    <button type="button" lang="zh-CN" :aria-pressed="!en" :aria-label="en ? '切换到中文' : '简体中文'"
      @click="en && toggleLanguage()"><span>简体</span>中文</button>
    <button type="button" lang="en" :aria-pressed="en" :aria-label="en ? 'English' : 'Switch to English'"
      @click="!en && toggleLanguage()">English</button>
  </div>
  <button v-else type="button" class="language-switch" :lang="en ? 'zh-CN' : 'en'"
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
button.language-switch:hover { background: #eff1ff }
.choices {
  display: inline-flex;
  padding: 2px;
  background: #f5f6fc;
  border-color: #e1e4f2;
  white-space: nowrap;
}
.choices button { min-height: 28px; padding: 0 11px; border-radius: 6px; color: #53617c }
.choices button:hover { color: #3639b5 }
.choices button[aria-pressed=true] {
  background: white;
  color: #4147bf;
  box-shadow: 0 1px 3px #20245c26;
  cursor: default;
}
@media (max-width: 485px) {
  .language-switch { font-size: 12px }
  button.language-switch { padding: 4px 6px }
  .choices button { padding: 0 6px }
  .choices span { display: none }
}
</style>
