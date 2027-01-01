<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import type { Evidence } from './useDispatch'

const props = defineProps<{ proof: Evidence; taskId: string; stale: boolean }>()
const emit = defineEmits<{ refresh: [] }>()
const { t, d } = useI18n()
const operator = ref('')
const reason = ref('')
const checked = ref(false)
const pending = ref(false)
const error = ref('')
const allowed = computed(() => !props.stale && props.proof.eligible && !pending.value)
watch(allowed, value => { if (!value) checked.value = false })

async function retry() {
  if (!allowed.value || !checked.value || !operator.value.trim() || !reason.value.trim()) return
  const { commandId, sessionId, attempts } = props.proof
  pending.value = true
  error.value = ''
  try {
    const res = await fetch('/api/v1/dispatch/tasks/' + props.taskId + '/retry', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ commandId, sessionId, attempts, operator: operator.value.trim(), reason: reason.value.trim() }),
      signal: AbortSignal.timeout(6000)
    })
    if (!res.ok) error.value = res.status === 409 ? 'review.conflict' : 'review.error'
  } catch {
    error.value = 'review.error'
  } finally {
    checked.value = false
    pending.value = false
    emit('refresh')
  }
}
</script>

<template>
  <form class="manual-review" @submit.prevent="retry">
    <div class="line">
      <h3>{{ t('review.title') }} · {{ proof.robotId }}</h3>
      <span>{{ t('review.attempts', {n:proof.attempts}) }}</span>
    </div>
    <p>{{ t(proof.eligible && !stale ? 'review.ready' : 'review.waiting') }}</p>
    <small>{{ t('review.command') }} · {{ proof.commandId }}</small>
    <small v-if="proof.checkedAt && proof.position">
      {{ t('review.snapshot') }} · {{ d(proof.checkedAt, 'clock') }} · {{ proof.position }} ·
      {{ t(proof.loaded ? 'robot.loaded' : 'robot.empty') }} · {{ t('board.heartbeat',{seq:proof.stateSeq}) }}
    </small>
    <template v-if="proof.eligible && !stale">
      <div class="review-inputs">
        <label>{{ t('review.operator') }}<input v-model="operator" required maxlength="40" autocomplete="off"></label>
        <label>{{ t('review.reason') }}<input v-model="reason" required maxlength="240" autocomplete="off"></label>
      </div>
      <label><input v-model="checked" type="checkbox"> {{ t('review.ack') }}</label>
      <button :disabled="!allowed || !checked || !operator.trim() || !reason.trim()" class="primary">{{ t('review.retry') }}</button>
    </template>
    <p v-if="error" role="status">{{ t(error) }}</p>
  </form>
</template>

<style scoped>
.manual-review{border:1px solid #edd197;border-radius:10px;background:#fff9ed;padding:14px;color:#704111;font-size:13px;overflow-wrap:anywhere}
h3{margin:0 auto 0 0;font-size:15px}
p{margin:6px 0}
small{display:block}
.review-inputs{display:grid;grid-template-columns:1fr 2fr;gap:12px;margin:10px 0}
.review-inputs input{display:block;width:100%;min-width:0;margin-top:4px;border:1px solid #ccbda7;border-radius:5px;padding:7px;font:inherit}
label{min-width:0}
button{display:block;margin-top:10px}
@media(max-width:600px){.review-inputs{grid-template-columns:1fr}}
</style>
