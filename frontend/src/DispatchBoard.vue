<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { setLanguage } from './i18n'
import { actions, retries, useDispatch } from './useDispatch'
import './dispatch.css'
import ReviewPanel from './ReviewPanel.vue'

defineProps<{ mqtt: boolean }>()
const { t, d, locale } = useI18n()
const { data, selected, stale, live, busy, updated, filter, error, requestId, fleetLog, show, submit, refresh } = useDispatch()
const options = [['ALL','all'],['RUNNING','running'],['QUEUED','queued'],['SUCCEEDED','done']]
const online = computed(() => data.value?.robots.filter(r => r.connection === 'ONLINE').length ?? 0)
const entries = computed(() => (fleetLog.value ? data.value?.history : data.value?.events) ?? [])
const short = (id: string) => id.slice(0,8).toUpperCase()
function time(value: number) {
  return new Date(value).toLocaleString(locale.value, {
    month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hourCycle:'h23'
  })
}
const steps = computed(() => actions.map((action, i) => {
  const step = data.value?.steps.find(s => s.actionId === action)
  const done = step?.status === 'SUCCEEDED'
  const label = !step ? 'waiting' : done ? 'received' : step.transport === 'MANUAL' ? 'manual'
    : step.attempts >= 4 ? 'review' : step.attempts ? 'awaiting' : 'pending'
  return { action, label, index: i+1, done, step, count: retries(step?.attempts ?? 0) }
}))
</script>

<template>
  <div class="v1">
    <header>
      <nav>
        <b><i>⇄</i> Robot Fleet</b>
        <strong>{{ t('dashboard.overview') }}</strong>
        <span>V1 · MySQL {{ mqtt ? '+ MQTT' : '· ' + t('board.manual') }}</span>
        <small id="sync" :class="{ stale }" aria-live="polite">
          <em />{{ stale ? t(updated ? 'board.stale' : 'sync.connecting') : t(live ? 'board.live' : 'board.polling') }}
          {{ updated ? d(updated,'clock') : '' }}
        </small>
        <div class="languages">
          <button lang="zh-CN" :aria-pressed="locale === 'zh-CN'" @click="setLanguage('zh-CN')">中文</button>
          <button lang="en" :aria-pressed="locale === 'en'" @click="setLanguage('en')">English</button>
        </div>
      </nav>
    </header>
    <main>
      <div class="line heading">
        <h1>{{ t('board.title') }}</h1>
        <small v-if="data">{{ t('board.strategy.' + data.strategy) }} · {{ t('board.route') }}</small>
        <button class="primary" data-op="create" :disabled="busy || stale" @click="submit()">
          ＋ {{ t(busy && requestId ? 'board.creating' : requestId ? 'board.resend' : 'board.submit') }}
        </button>
      </div>
      <p v-if="error || stale" class="warning" role="status">{{ t(error || (updated ? 'notice.lost' : 'board.loading')) }}</p>
      <template v-if="data">
        <div class="stats">
          <div><small>{{ t('board.online') }}</small><b>{{ mqtt ? online + '/' + data.robots.length : '—' }}</b></div>
          <div><small>{{ t('board.running') }}</small><b>{{ data.counts.running }}</b></div>
          <div><small>{{ t('board.queued') }}</small><b>{{ data.counts.queued }}</b></div>
          <div><small>{{ t('board.done') }}</small><b>{{ data.counts.succeeded }}</b></div>
        </div>
        <div class="vehicles" :aria-label="t('board.fleet')">
          <section v-for="r in data.robots" :key="r.robotId" class="vehicle" :data-robot="r.robotId">
            <svg viewBox="0 0 84 72" aria-hidden="true" :class="{ inactive: r.connection !== 'ONLINE' }">
              <ellipse cx="42" cy="59" rx="34" ry="7" fill="#dbe7f2"/>
              <rect x="16" y="44" width="13" height="16" rx="5" fill="#203955"/>
              <rect x="56" y="44" width="13" height="16" rx="5" fill="#203955"/>
              <path d="M9 37 17 17Q18 13 23 13H60Q66 13 67 17L75 37Z" fill="#86baff"/>
              <rect x="8" y="30" width="68" height="24" rx="8" fill="currentColor"/>
              <path d="M16 27 21 17H63L68 27" fill="#e2efff"/>
              <rect x="14" y="35" width="56" height="12" rx="5" fill="#203955"/>
              <path d="M20 41h10m24 0h10" stroke="#70f1db" stroke-width="4" stroke-linecap="round"/>
              <g v-if="r.loaded"><rect x="25" y="3" width="34" height="25" rx="3" fill="#eca640"/><path d="M42 3v12" stroke="#ffde99" stroke-width="6"/></g>
            </svg>
            <div class="vehicle-info">
              <div class="line"><b>{{ r.robotId }}</b><span class="pill" :class="r.connection"><em />{{ t('board.status.' + r.connection) }}</span>
                <small>{{ t('board.battery',{value:r.battery}) }} · {{ t(r.loaded ? 'robot.loaded' : 'robot.empty') }}</small>
              </div>
              <div v-if="r.taskId" class="line job">
                <button class="link" @click="show(r.taskId)">{{ short(r.taskId) }}</button>
                <span v-if="r.actionId">{{ t('action.' + r.actionId) }}</span>
                <span>{{ r.completed }}/4</span>
                <span :class="{ warn: retries(r.attempts) }">{{ t('board.retry',{ n:retries(r.attempts) }) }}</span>
              </div>
              <div v-else class="job">{{ t('robot.idle') }}</div>
              <small v-if="mqtt">{{ r.lastSeen ? t('board.seen',{time:d(r.lastSeen,'clock')}) : t('board.unknown') }}
                <template v-if="r.stateSeq"> · {{ t('board.heartbeat',{seq:r.stateSeq}) }}</template>
              </small>
            </div>
          </section>
        </div>
        <div class="workspace">
          <section class="jobs">
            <h2>{{ t('board.tasks') }}</h2>
            <div class="tabs">
              <button v-for="[key, label] in options" :key="key" :aria-pressed="filter===key"
                @click="show('',1,key)">{{ t('board.'+label) }}</button>
            </div>
            <div v-if="!data.tasks.length" class="empty">{{ t('board.noTask') }}</div>
            <div class="job-list">
              <button v-for="job in data.tasks" :key="job.taskId" class="job-row"
                :aria-pressed="job.taskId===selected?.taskId" :title="job.taskId" @click="show(job.taskId)">
                <span><code>{{ short(job.taskId) }}</code><small>{{ time(job.created) }}</small></span>
                <span><b>{{ job.robotId || '—' }}</b><small :class="{warn:job.retries}">{{ t('board.retry',{n:job.retries}) }}</small></span>
                <span class="pill" :class="job.status">{{ t('state.'+job.status) }} · {{ job.completed }}/4</span>
              </button>
            </div>
            <div class="paging">
              <button :disabled="data.page<=1" @click="show('',data.page-1)">{{ t('board.prev') }}</button>
              <small>{{ t('board.pages',{page:data.page,pages:data.pages}) }}</small>
              <button :disabled="data.page>=data.pages" @click="show('',data.page+1)">{{ t('board.next') }}</button>
            </div>
          </section>
          <section class="detail">
            <template v-if="selected">
              <div class="line"><h2>{{ t('board.action') }} · {{ selected.completed }}/4</h2>
                <b>{{ selected.robotId || t('order.unassigned') }}</b>
                <span class="pill" :class="selected.status">{{ t('state.'+selected.status) }}</span>
              </div>
              <code class="full-id">{{ selected.taskId }}</code>
              <p v-if="selected.status==='QUEUED'" class="warn">{{ t(data.robots.every(r=>r.taskId) ? 'board.waitingBusy' : 'board.waitingFree') }}</p>
              <div class="steps">
                <div v-for="s in steps" :key="s.action" :title="s.step?.commandId" :class="{ok:s.done,now:s.step&&!s.done}">
                  <b><span>{{ s.done ? '✓' : s.index }}</span>{{ t('action.'+s.action) }}</b>
                  <small>{{ t('board.'+s.label) }}</small>
                  <small :class="{warn:s.count}">{{ t('board.retry',{n:s.count}) }}</small>
                </div>
              </div>
              <ReviewPanel v-if="mqtt && data.review"
                :key="[data.review.commandId,data.review.sessionId,data.review.attempts].join('/')"
                :proof="data.review" :task-id="selected.taskId" :stale="stale" @refresh="refresh"/>
              <button v-if="!mqtt && selected.status==='RUNNING' && data.steps.at(-1)?.transport==='MANUAL'"
                class="primary" :disabled="busy || stale"
                @click="submit(true)">{{ t('board.confirm',{action:t('action.'+actions[selected.completed])}) }}</button>
            </template>
            <div v-else class="empty">{{ t('board.noJob') }}</div>
            <div class="tabs log-tabs">
              <button :aria-pressed="!fleetLog" @click="fleetLog=false">{{ t('board.events') }}</button>
              <button :aria-pressed="fleetLog" @click="fleetLog=true">{{ t('board.history') }}</button>
              <small v-if="fleetLog">{{ t('board.recent') }}</small>
            </div>
            <div v-if="!entries.length" class="empty">{{ t(fleetLog ? 'board.noIssues':'board.noData') }}</div>
            <div class="records" :key="fleetLog ? 'fleet' : selected?.taskId">
              <div v-for="(event,i) in entries" :key="i" class="entry" :class="event.type">
                <small>{{ time(event.time) }}</small>
                <span>{{ event.robotId || '—' }}</span>
                <div><em />{{ t('board.log.'+event.type) }}
                  <span v-if="event.actionId && event.type!=='DONE'"> · {{ t('action.'+event.actionId) }}</span>
                  <span v-if="event.attempt"> · {{ t('board.retryN',{n:event.attempt-1}) }}</span>
                  <button v-if="fleetLog && event.taskId" class="link" @click="show(event.taskId)">{{ short(event.taskId) }}</button>
                  <small v-if="event.operatorName" class="audit">{{ t('review.audit',{operator:event.operatorName,reason:event.reason}) }}
                    · {{ event.position }} · {{ t(event.loaded ? 'robot.loaded':'robot.empty') }} · {{ t('board.heartbeat',{seq:event.stateSeq}) }}
                  </small>
                </div>
              </div>
            </div>
          </section>
        </div>
        <footer>{{ t('board.retryNote') }} {{ t('board.historyNote') }}</footer>
      </template>
    </main>
  </div>
</template>
