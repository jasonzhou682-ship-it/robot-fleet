import { watchEffect } from 'vue'
import { createI18n } from 'vue-i18n'
import zhCN from './locales/zh-CN.json'
import en from './locales/en.json'

const key = 'robotFleet.language'
type Language = 'zh-CN' | 'en'
const defaultLanguage: Language = 'zh-CN'

function preference(): Language {
  try {
    const saved = localStorage.getItem(key)
    if (saved === 'zh-CN' || saved === 'en') return saved
  } catch { /* Browser storage is optional. */ }
  return defaultLanguage
}

const clock = { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' } as const
export const i18n = createI18n({
  legacy: false,
  locale: preference(),
  fallbackLocale: defaultLanguage,
  messages: { 'zh-CN': zhCN, en },
  datetimeFormats: { 'zh-CN': { clock }, en: { clock } },
})

export function setLanguage(lang: Language) {
  i18n.global.locale.value = lang
  try { localStorage.setItem(key, lang) } catch { /* Session only. */ }
}

watchEffect(() => {
  document.documentElement.lang = i18n.global.locale.value
  document.title = i18n.global.t('dashboard.title') + ' · Robot Fleet'
})
