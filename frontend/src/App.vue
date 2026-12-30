<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { setLanguage } from './i18n'
import { states } from './model'
import { useFleet } from './useFleet'
import RobotPanel from './RobotPanel.vue'
import OrderQueue from './OrderQueue.vue'
import EventTimeline from './EventTimeline.vue'

const { t, d, locale } = useI18n()
const { snapshot, selected, locked, stale, updated, notice, operate, exportEvents } = useFleet()
const syncStatus = computed(() => {
  if (stale.value) return t(notice.value ? 'sync.expired' : 'sync.connecting')
  return t('sync.updated') + ' ' + d(updated.value, 'clock')
})
const metrics = computed(() => {
  if (!snapshot.value) return []
  const { robots, tasks } = snapshot.value
  return [
    ['robot.online', robots.filter(r => r.online).length + '/' + robots.length],
    ...Object.entries(states).map(([key, name]) => [name, String(tasks.filter(t => t.state === key).length)]),
  ]
})
const dispatch = computed(() => snapshot.value?.paused ? 'resume' : 'pause')
</script>

<template>
  <header>
    <nav>
      <b><i>⇄</i> Robot Fleet</b>
      <strong>{{ t('dashboard.overview') }}</strong>
      <span>{{ t('dashboard.mode') }}</span>
      <small id="sync">{{ syncStatus }}</small>
      <div class="languages" role="group" aria-label="语言 / Language">
        <button lang="zh-CN" :aria-pressed="locale === 'zh-CN'" @click="setLanguage('zh-CN')">中文</button>
        <button lang="en" :aria-pressed="locale === 'en'" @click="setLanguage('en')">English</button>
      </div>
    </nav>
  </header>
  <main>
    <div class="line">
      <h1>{{ t('dashboard.title') }}</h1>
      <button id="export" :disabled="!snapshot" @click="exportEvents">{{ t('dashboard.export') }}</button>
      <button data-op="reset" :disabled="locked" @click="operate('reset')">{{ t('dashboard.reset') }}</button>
    </div>
    <div id="metrics">
      <div v-for="[label, count] in metrics" :key="label">{{ t(label) }}<b>{{ count }}</b></div>
    </div>
    <section class="line bar">
      <strong>{{ t('dashboard.newOrder') }}</strong>
      <span>{{ t('dashboard.route') }}</span>
      <button class="primary" data-op="create" :disabled="locked" @click="operate('create')">{{ t('dashboard.submit') }}</button>
      <button id="pause" :data-op="dispatch" :disabled="locked" @click="operate(dispatch)">
        {{ t(snapshot?.paused ? 'dashboard.resume' : 'dashboard.pause') }}
      </button>
    </section>
    <template v-if="snapshot">
      <div class="grid">
        <RobotPanel :robots="snapshot.robots" :locked="locked" @operate="operate" />
        <OrderQueue :tasks="snapshot.tasks" :selected="selected" @select="selected = $event" />
      </div>
      <EventTimeline :events="snapshot.events" :run="snapshot.run" :selected="selected" @clear="selected = undefined" />
    </template>
    <footer>{{ t('dashboard.footer') }}</footer>
  </main>
  <div v-if="notice" role="alert">{{ t(notice) }}</div>
</template>
