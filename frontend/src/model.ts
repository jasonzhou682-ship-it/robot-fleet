export const actions = { A1: 'action.A1', A2: 'action.A2', A3: 'action.A3', A4: 'action.A4' }
export const states = { QUEUED: 'state.QUEUED', RUNNING: 'state.RUNNING', RECONCILING: 'state.RECONCILING', SUCCEEDED: 'state.SUCCEEDED' }
export type RobotOp = 'arm' | 'disarm' | 'offline' | 'online' | 'conflict'
export type Operation = RobotOp | 'create' | 'reset' | 'pause' | 'resume'

interface Command {
  id: string
  task: string
  action: keyof typeof actions
}

export interface Robot {
  id: string
  battery: number
  online: boolean
  cutAfterLoad: boolean
  task: string | null
  occupancy: string
  motion: string
  report: {
    running: Command | null
    position: 'P1' | 'P2' | 'A' | 'B'
    elapsed: number
    loaded: boolean
  }
}

export interface Ticket {
  id: string
  state: keyof typeof states
  robot: string | null
  reason: string | null
  completed: number
  current: Command | null
}

export interface FleetEvent {
  seq: number
  time: string
  task: string | null
  robot: string | null
  assignment: string | null
  action: keyof typeof actions | null
  command: string | null
  type: string
  message: string
}

export interface Snapshot {
  run: string
  version: number
  paused: boolean
  robots: Robot[]
  tasks: Ticket[]
  events: FleetEvent[]
}
