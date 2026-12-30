import { i18n } from './i18n'
import { actions, type FleetEvent } from './model'

const { t } = i18n.global

// V0 sends several fields as Chinese text. Keep the wire format separate
// from the editable locale files and preserve unknown reports verbatim.
const robotKeys = new Map([
  ['离线', 'robot.offline'], ['静止', 'robot.stopped'],
  ['已占用', 'robot.assigned'], ['空闲', 'robot.idle'], ['核对中', 'robot.checking'],
  ['前往 A', actions.A1], ['装货', actions.A2], ['前往 B', actions.A3], ['卸货', actions.A4],
])
const reasonKeys = new Map([
  ['失联，保留绑定和进度', 'reason.offline'], ['快照冲突 · 请重新核对', 'reason.conflict'],
  ['已暂停新派单', 'reason.paused'], ['两车均忙', 'reason.busy'], ['无可用车辆', 'reason.unavailable'],
])

export function robotText(value: string) {
  const key = robotKeys.get(value)
  return key ? t(key) : value
}

function exclusion(value: string) {
  const match = /^(R\d+)( 离线)?(?: 占用 (T\d+))?$/.exec(value)
  if (!match) return value
  const [, id, offline, task] = match
  const robot = offline ? t('event.offline', { robot: id }) : id
  return task ? t('reason.assigned', { robot, task }) : robot
}

export function reasonText(reason: string) {
  const direct = reasonKeys.get(reason)
  if (direct) return t(direct)
  const [summary, robots] = reason.split(' · ')
  const key = reasonKeys.get(summary)
  if (!key || !robots) return reason
  return t(key) + ' · ' + robots.split('，').map(exclusion).join(t('reason.separator'))
}

export function eventText({ type, message, robot, action }: FleetEvent) {
  switch (type) {
    case 'RESET': return t('event.reset')
    case 'CREATE': return t('event.create')
    case 'DISPATCH': return t(message === '暂停新派单' ? 'dashboard.pause' : 'dashboard.resume')
    case 'FAULT': return t(message === '下次装货后断联' ? 'robot.arm' : 'event.disarm')
    case 'WAIT': return reasonText(message)
    case 'ASSIGN': return t('event.assign', { robot })
    case 'START':
    case 'ACK':
      return action && actions[action]
        ? t(type === 'START' ? 'event.start' : 'event.ack', { action: t(actions[action]) })
        : message
    case 'DONE': return t('event.done', { robot })
    case 'OFFLINE': return t('event.offline', { robot })
    case 'ONLINE': return t('event.online', { robot })
    case 'CONFLICT': return t('event.conflict', { report: message.replace(/^保持绑定 · /, '') })
    case 'MATCH': {
      const match = /^核对一致 · 已完成 (\d+) 步 · (载货|空载) · (下一动作未开始|接续原命令)$/.exec(message)
      if (!match) return message
      return t('event.match', {
        count: match[1],
        load: t(match[2] === '载货' ? 'robot.loaded' : 'robot.empty'),
        next: t(match[3] === '下一动作未开始' ? 'event.pending' : 'event.resume'),
      })
    }
    default: return message
  }
}
