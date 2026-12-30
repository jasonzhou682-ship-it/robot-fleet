<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { eventText } from './fleetText'
import type { FleetEvent } from './model'

const { t, d } = useI18n()
const props = defineProps<{ events: FleetEvent[], run: string, selected?: string }>()
const emit = defineEmits<{ clear: [] }>()
const timeline = ref<HTMLElement>()
const visible = computed(() => props.events.filter(e => !props.selected || e.task === props.selected).reverse())
watch(() => props.selected, () => timeline.value?.scrollTo(0, 0))
</script>

<template>
  <section>
    <div class="line">
      <h2>{{ t('timeline.title') }}</h2>
      <button id="all" @click="emit('clear')">{{ t('timeline.all') }}</button>
      <b id="selected">{{ selected }}</b>
      <small id="run">{{ t('timeline.run') }} {{ run.slice(0, 8) }}</small>
    </div>
    <div id="events" ref="timeline">
      <div v-for="event in visible" :key="event.seq" class="row">
        <small>{{ d(new Date(event.time), 'clock') }}</small>
        <b>{{ event.task || t('timeline.system') }}</b> {{ event.robot }}
        <code>{{ [event.assignment, event.action, event.command].filter(Boolean).join(' / ') }}</code>
        {{ eventText(event) }}
      </div>
    </div>
  </section>
</template>
