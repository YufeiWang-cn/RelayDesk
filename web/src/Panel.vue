<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref } from 'vue'
import LanguageSwitch from './LanguageSwitch.vue'
import { t } from './i18n'
import { X } from '@lucide/vue'
const props = defineProps<{ title: string, busy?: boolean, compact?: boolean }>()
const emit = defineEmits<{ close: [] }>()
const dialog = ref<HTMLDialogElement>()
const onBackdrop = ref(false)
function close() {
  if (!props.busy) emit('close')
}
onMounted(() => dialog.value?.showModal())
onBeforeUnmount(() => dialog.value?.close())
</script>

<template>
  <dialog ref="dialog" :class="{ compact }" :aria-label="title" @cancel.prevent="close"
    @pointerdown="onBackdrop = $event.target === dialog"
    @click="onBackdrop && $event.target === dialog && close()">
    <div class="panel">
      <header class="panel-head">
        <h2>{{ title }}</h2>
        <LanguageSwitch/>
        <slot name="toolbar"/>
        <button class="icon-btn" type="button" :aria-label="t('关闭')" :disabled="busy" @click="close"><X :size="20"/></button>
      </header>
      <section class="panel-content"><slot/></section>
      <footer v-if="$slots.footer" class="panel-foot"><slot name="footer"/></footer>
    </div>
  </dialog>
</template>
