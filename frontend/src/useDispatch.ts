import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue'

export const actions = ['A1','A2','A3','A4'] as const
type Action = typeof actions[number]
type State = 'QUEUED' | 'RUNNING' | 'SUCCEEDED'
type Robot = {
  battery: number
  robotId: string; connection: 'ONLINE' | 'OFFLINE' | 'UNKNOWN' | 'CONFLICT' | 'MANUAL'
  loaded: boolean; taskId: string | null; completed: number; actionId: Action | null
  attempts: number | null; stateSeq: number | null; lastSeen: number | null
}
type Job = {
  taskId: string; status: State; completed: number; created: number; robotId: string | null; retries: number
}
type Step = {
  actionId: Action; commandId: string; status: 'PENDING' | 'SUCCEEDED'; transport: 'MQTT' | 'MANUAL'; attempts: number
}
type Entry = {
  operatorName: string | null; reason: string | null; position: string | null; loaded: boolean | null; stateSeq: number | null
  time: number; type: string; robotId: string | null; taskId: string | null; actionId: Action | null; attempt: number | null
}
export type Evidence = {
  commandId: string; robotId: string; attempts: number; sessionId: string | null; stateSeq: number | null
  position: string | null; loaded: boolean | null; checkedAt: number | null; eligible: boolean
}
type Snapshot = {
  strategy: 'ID' | 'BATTERY'
  review: Evidence | null
  cursor: object; counts: { queued: number; running: number; succeeded: number }; robots: Robot[]
  page: number; pages: number; tasks: Job[]; selected: Job | null; steps: Step[]; events: Entry[]; history: Entry[]
}
const base = '/api/v1/dispatch'
export const retries = (n: number | null) => Math.max(0, (n ?? 0) - 1)

export function useDispatch() {
  const data = shallowRef<Snapshot>()
  const selected = computed(() => data.value?.selected)
  const filter = ref('ALL')
  const live = ref(false)
  const stale = ref(true)
  const updated = ref(0)
  const error = ref('')
  const busy = ref(false)
  const requestId = ref('')
  const fleetLog = ref(false)
  let task = ''
  let page = 1
  let revision = 0
  let active = true
  let reading = false
  let again = false
  let socket: WebSocket | undefined
  let timer: number
  let reconnect: number

  async function refresh() {
    if (!active) return
    if (reading) { again = true; return }
    reading = true
    const token = revision
    const query = new URLSearchParams({ filter: filter.value, page: String(page) })
    if (task) query.set('task', task)
    try {
      const response = await fetch(base + '/dashboard?' + query, { signal: AbortSignal.timeout(4000) })
      if (!response.ok) throw Error()
      const next: Snapshot = await response.json()
      if (revision !== token || !active) return
      data.value = next
      page = next.page
      task = next.selected?.taskId ?? ''
      stale.value = false
      updated.value = Date.now()
    } catch {
      stale.value = true
    } finally {
      reading = false
      if (again) { again = false; void refresh() }
    }
  }

  function connect() {
    if (!active) return
    const url = new URL('/ws/events', location.href)
    url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
    socket = new WebSocket(url)
    socket.onopen = () => { live.value = true; void refresh() }
    socket.onmessage = e => {
      if (e.data !== JSON.stringify(data.value?.cursor)) void refresh()
    }
    socket.onclose = () => {
      live.value = false
      if (active) { void refresh(); reconnect = window.setTimeout(connect, 2500) }
    }
  }

  function show(id = '', nextPage = page, state = filter.value) {
    task = id
    page = nextPage
    filter.value = state
    fleetLog.value = false
    revision++
    void refresh()
  }

  async function submit(confirm = false) {
    if (busy.value || stale.value) return
    busy.value = true
    error.value = ''
    try {
      let response
      if (confirm) {
        const id = selected.value!.taskId
        const commandId = data.value!.steps.at(-1)?.commandId
        const detail = await fetch(base + '/tasks/' + id, { signal: AbortSignal.timeout(4000) })
        const current = (await detail.json()).current
        if (!detail.ok || !current || current.commandId !== commandId) throw Error()
        response = await fetch(base + '/simulation/confirm', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(current), signal: AbortSignal.timeout(5000)
        })
      } else {
        requestId.value ||= crypto.randomUUID()
        response = await fetch(base + '/tasks', {
          method: 'POST', headers: { 'Idempotency-Key': requestId.value }, signal: AbortSignal.timeout(5000)
        })
      }
      if (!response.ok) throw Error()
      const result = await response.json()
      if (!confirm) { requestId.value = ''; show(result.task.taskId, 1, 'ALL') }
      else await refresh()
    } catch {
      error.value = confirm ? 'board.failedConfirm' : 'board.failed'
      void refresh()
    } finally { busy.value = false }
  }

  onMounted(() => {
    void refresh()
    connect()
    // WebSocket 中断时改用轮询，连接正常也定期校准，覆盖漏通知。
    timer = window.setInterval(() => {
      if (!live.value || stale.value || Date.now() - updated.value > 2500) void refresh()
    }, 1000)
  })
  onUnmounted(() => {
    active = false
    clearInterval(timer)
    clearTimeout(reconnect)
    socket?.close()
  })
  return { data, selected, stale, live, busy, updated, filter, error, requestId, fleetLog, show, submit, refresh }
}
