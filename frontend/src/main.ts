import { createApp } from 'vue'
import { i18n } from './i18n'
import './style.css'

// 未确认后端模式前禁止写入，避免 V1 断网时误操作内存场景。
async function boot() {
  const root = document.querySelector('#app')!
  root.textContent = i18n.global.t('board.loading')
  try {
    const response = await fetch('/api/v1/dashboard-mode', { cache: 'no-store', signal: AbortSignal.timeout(4000) })
    const mode = await response.text()
    if (!response.ok || !['memory', 'mysql', 'mqtt'].includes(mode)) throw Error()
    const app = mode === 'memory'
      ? createApp((await import('./App.vue')).default)
      : createApp((await import('./DispatchBoard.vue')).default, { mqtt: mode === 'mqtt' })
    app.use(i18n).mount(root)
  } catch {
    root.textContent = i18n.global.t('notice.lost')
    window.setTimeout(boot, 2000)
  }
}
void boot()
