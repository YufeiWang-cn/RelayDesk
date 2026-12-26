<script setup lang="ts">
import { channels, type Channel } from './relay'
defineProps<{ channel: Channel }>()
</script>
<template>
  <span class="channel-icon" :class="channel" aria-hidden="true">
    <component :is="channels[channel].icon" :size="17"/>
  </span>
</template>
