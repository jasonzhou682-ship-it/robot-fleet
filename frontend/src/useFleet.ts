import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import type { Operation, Snapshot } from './model'
import { useI18n } from 'vue-i18n'

export function useFleet() {
  const { t } = useI18n()
  const snapshot = shallowRef<Snapshot>()
  const selected = ref<string>()
  const busy = ref(false)
  const stale = ref(true)
  const updated = ref(0)
  const notice = ref('')
  const locked = computed(() => busy.value || stale.value)
  let generation = 0
  let polling = false
  let timer: number
  let noticeTimer: number

  function accept(next: Snapshot) {
    if (next.run !== snapshot.value?.run) selected.value = undefined
    snapshot.value = next
    updated.value = Date.now()
    if (notice.value === 'notice.lost') notice.value = ''
    stale.value = false
  }

  async function poll() {
    if (busy.value || polling) return
    polling = true
    const token = generation
    try {
      const response = await fetch('/api/v1/snapshot', { signal: AbortSignal.timeout(3000) })
      if (!response.ok) throw Error()
      const next: Snapshot = await response.json()
      if (token === generation) accept(next)
    } catch {
      if (token !== generation) return
      stale.value = true
      notice.value = 'notice.lost'
    } finally {
      polling = false
    }
  }

  async function operate(operation: Operation, robot?: string) {
    const current = snapshot.value
    if (locked.value || !current) return
    if (operation === 'reset' && !confirm(t('notice.confirmReset'))) return
    busy.value = true
    generation++ // Ignore a snapshot requested before this write.
    clearTimeout(noticeTimer)
    notice.value = ''
    try {
      const path = operation === 'create' ? 'tasks' : 'simulation/runs'
      const response = await fetch('/api/v1/' + path, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        signal: AbortSignal.timeout(5000),
        body: JSON.stringify({
          operation, robot, run: current.run, version: current.version, requestId: crypto.randomUUID(),
        }),
      })
      if (!response.ok) {
        notice.value = response.status === 409 ? 'notice.changed' : 'notice.failed'
        return
      }
      const next: Snapshot = await response.json()
      accept(next)
      if (operation === 'create') selected.value = next.tasks.at(-1)?.id
    } catch {
      notice.value = 'notice.unknown'
      stale.value = true
    } finally {
      if (notice.value) noticeTimer = window.setTimeout(() => {
        if (!stale.value) notice.value = ''
      }, 4000)
      busy.value = false
      poll()
    }
  }

  function exportEvents() {
    if (!snapshot.value) return
    const a = document.createElement('a')
    const blob = new Blob([JSON.stringify(snapshot.value, null, 2)], { type: 'application/json' })
    a.href = URL.createObjectURL(blob)
    a.download = 'fleet-' + snapshot.value.run + '.json'
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1000)
  }

  onMounted(() => {
    poll()
    timer = window.setInterval(poll, 600)
  })
  onUnmounted(() => {
    generation++
    clearInterval(timer)
    clearTimeout(noticeTimer)
  })
  return { snapshot, selected, locked, stale, updated, notice, operate, exportEvents }
}
