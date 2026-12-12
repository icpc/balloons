export interface InfoHolder {
  token: string | null
  setToken: (token: string | null) => void
  info: Info
  fetchInfo: () => Promise<void>
};

export interface Info {
  demoReplay?: boolean
  canRegister?: boolean
  login?: string
  canAccess?: boolean
  canInflate?: boolean
  canManage?: boolean
  deliveryPalette?: PaletteColor[] | null
  status: string
  language: 'RU' | 'EN'
};

export interface PaletteColor {
  hex: string
  aliases: string[]
  en: string
  ru: string
}

export interface Volunteer {
  id: number
  login: string
  role: Role
};

export type Role = 'PENDING' | 'VOLUNTEER' | 'MANAGER';

export interface Problem {
  id: string
  alias: string
  name: string
  color: string | null
}

export interface Team {
  id: string
  displayName: string
  fullName: string
  hall: string | null
}

export interface BalloonColor {
  hex: string
  ru: string
  en: string
  problems: string[]
}

export interface DuplicateReport {
  id: number
  teamId: string
  color: string
  reportedBy: string
}

export interface Balloon {
  runId: string
  isFTS: boolean
  teamId: string
  problemId: string
  time: number
  takenBy: string | null
  batchId?: string | null
  pickupId?: string | null
  delivered: boolean
}

export interface Seat {
  place: string
  x: number
  y: number
  hall: string | null
  row: number
}

export interface Contest {
  seats?: Seat[]
  rowPriorities?: Record<number, Record<number, number>>
  name: string
  teams: Team[]
  problems: Problem[]
  balloonColors: BalloonColor[]
}

export interface State {
  contest: Contest
  balloons: Record<string, Balloon>
  duplicates: DuplicateReport[]
}

export type Event
  = | { type: 'contestUpdated', contest: Contest }
    | { type: 'duplicatesUpdated', duplicates: DuplicateReport[] }
    | { type: 'balloonUpdated', balloon: Balloon }
    | { type: 'balloonDeleted', runId: string };

export type WebSocketMessage = Event | State | { error: string };

export type Command
  = | { type: 'takeBalloon', runId: string }
    | { type: 'dropBalloon', runId: string }
    | { type: 'deliverBalloon', runId: string, onBehalfOf?: string };
