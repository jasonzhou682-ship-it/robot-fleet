<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import { robotText } from './fleetText'
import type { Robot, RobotOp } from './model'

const { t } = useI18n()
defineProps<{ robots: Robot[], locked: boolean }>()
const emit = defineEmits<{ operate: [operation: RobotOp, robot: string] }>()

function position(report: Robot['report']) {
  let x = { P1: 0, P2: 0, A: 50, B: 100 }[report.position]
  if (report.running?.action === 'A1') x += (50 - x) * report.elapsed / 6
  if (report.running?.action === 'A3') x += 50 * report.elapsed / 8
  return x + '%'
}

function controls(r: Robot) {
  const list: [RobotOp, string][] = [
    r.online ? ['offline', 'robot.disconnect'] : ['online', 'robot.reconnect'],
  ]
  if (r.online && r.occupancy === '核对中') list.push(['online', 'robot.recheck'])
  if (!r.online && r.task) list.push(['conflict', 'robot.conflict'])
  list.push([r.cutAfterLoad ? 'disarm' : 'arm', 'robot.arm'])
  return list
}
</script>

<template>
  <section>
    <div class="line">
      <h2>{{ t('robot.title') }}</h2><small>{{ t('robot.policy') }}</small>
    </div>
    <div id="map">
      <div class="stations">
        <span>{{ t('robot.parking') }}</span><span>{{ t('robot.pickup') }}</span><span>{{ t('robot.delivery') }}</span>
      </div>
      <div v-for="r in robots" :id="r.id" :key="r.id" class="track">
        <em></em>
        <b :class="{ off: !r.online }" :style="{ left: position(r.report) }">{{ r.id }}{{ r.report.loaded ? ' ▣' : '' }}</b>
      </div>
    </div>
    <div id="cars">
      <template v-for="r in robots" :key="r.id">
        <div class="car">
          <b>{{ r.id }}</b>
          <span :class="r.online ? 'good' : 'warn'">● {{ t(r.online ? 'robot.online' : 'robot.offline') }}</span>
          <span>{{ t('robot.battery') }} {{ r.battery }}%</span>
          <span>{{ r.report.position }} · {{ robotText(r.motion) }}</span>
          <span>{{ t(r.report.loaded ? 'robot.loaded' : 'robot.empty') }}</span>
          <strong>{{ robotText(r.occupancy) }} {{ r.task }}</strong>
        </div>
        <div class="controls">
          <button v-for="[op, label] in controls(r)" :key="op" :data-op="op" :data-robot="r.id"
                  :disabled="locked" :class="{ active: op === 'disarm' }" @click="emit('operate', op, r.id)">
            {{ op === 'disarm' ? '✓ ' : '' }}{{ t(label) }}
          </button>
        </div>
      </template>
    </div>
  </section>
</template>
