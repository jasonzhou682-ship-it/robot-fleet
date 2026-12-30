<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { reasonText } from './fleetText'
import { actions, states, type Ticket } from './model'

const { t } = useI18n()
defineProps<{ tasks: Ticket[], selected?: string }>()
const emit = defineEmits<{ select: [id: string] }>()
const steps = Object.values(actions)

function summary(task: Ticket) {
  if (task.reason) return reasonText(task.reason)
  if (task.current) return task.current.id + ' · ' + t(actions[task.current.action])
  return t(task.completed === steps.length ? 'order.confirmed' : 'order.pending')
}
</script>

<template>
  <section>
    <div class="line">
      <h2>{{ t('order.title') }}</h2><small>{{ t('order.hint') }}</small>
    </div>
    <div id="orders">
      <div v-if="!tasks.length" class="empty">
        {{ t('order.empty') }}<br>{{ t('order.prompt') }}
      </div>
      <button v-for="task in tasks" :key="task.id" class="ticket" :class="{ active: selected === task.id }"
              :data-task="task.id" :aria-pressed="selected === task.id" @click="emit('select', task.id)">
        <span :class="task.reason ? 'warn' : 'good'">{{ t(states[task.state]) }}</span>
        <b>{{ task.id }}</b>　{{ task.robot || t('order.unassigned') }}
        <small>{{ summary(task) }}</small>
        <div class="progress">
          <div v-for="(step, i) in steps" :key="step"
               :class="{ done: i < task.completed, now: i === task.completed && task.current }">
            {{ t(step) }}
          </div>
        </div>
      </button>
    </div>
  </section>
</template>
