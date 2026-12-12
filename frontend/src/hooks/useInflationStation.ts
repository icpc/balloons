import { useCallback, useEffect, useRef, useState } from 'react';

export interface ColorQueue {
  color: string
  ru: string
  en: string
  target: number
  planReady: number
  liveRemaining: number
  liveNeeded: number
  stock: number
  free: number
  lost: number
  remaining: number
  deferredFor: number
}

export interface InflationBatch {
  id: string
  station: number
  color: string
  preparation: boolean
  planned: number
  confirmed: number
}

export interface StationView {
  number: number
  preparing: boolean
  contestStarted: boolean
  contestLoaded: boolean
  revision: number
  paused: boolean
  batchSize: number
  skipLength: number
  colors: ColorQueue[]
  unassigned: number
  active: InflationBatch[]
  undo: InflationBatch | null
}

type Command
  = | { type: 'sync' | 'pause' | 'resume' }
    | { type: 'prepare', targets: Record<string, number>, revision: number }
    | { type: 'endPreparation', revision: number }
    | { type: 'finish', batchId: string, quantity?: number }
    | { type: 'skip' | 'undo', batchId: string }
    | { type: 'restore', color: string }
    | { type: 'loss', color: string, quantity: number, expected: number, operationId: string }
    | { type: 'stock', color: string, quantity: number, expected: number }
    | { type: 'settings', batchSize: number, skipLength: number };

export function newOperationId() {
  // getRandomValues also works at a plain HTTP address on a contest LAN.
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}

function stationId() {
  const key = 'inflation.station';
  const existing = localStorage.getItem(key);
  if (existing) return existing;
  const id = newOperationId();
  localStorage.setItem(key, id);
  return id;
}

export function useInflationStation(token: string) {
  const [id] = useState(stationId);
  const [view, setView] = useState<StationView>();
  const [busy, setBusy] = useState(false);
  const [offline, setOffline] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(Promise.resolve());
  const acting = useRef(false);
  const polling = useRef(false);
  const generation = useRef(0);

  const send = useCallback(async (command: Command) => {
    const sync = command.type === 'sync';
    if (acting.current || (sync && polling.current)) return false;
    if (sync) polling.current = true;
    else {
      acting.current = true;
      setBusy(true);
      setError('');
    }
    const epoch = generation.current;
    let success = false;
    const job = pending.current.then(async () => {
      if (generation.current !== epoch) return;
      const response = await fetch(`/api/inflation/${id}`, {
        method: 'POST',
        headers: { 'Authorization': `Bearer ${token}`, 'Content-Type': 'application/json' },
        body: JSON.stringify(command),
        signal: AbortSignal.timeout(10000),
      });
      if (generation.current !== epoch) return;
      setOffline(false);
      if (!response.ok) {
        const conflict = command.type === 'undo' || command.type === 'loss' || command.type === 'stock';
        setError(response.status === 409 ? (conflict ? 'stockConflict' : 'conflict') : 'failed');
        return;
      }
      const result = await response.json() as StationView;
      if (generation.current === epoch) {
        setView(result);
        success = true;
      }
    }).catch(() => {
      if (generation.current === epoch) setOffline(true);
    });
    pending.current = job;
    try {
      await job;
      return success;
    } finally {
      if (generation.current === epoch) {
        if (sync) polling.current = false;
        else {
          acting.current = false;
          setBusy(false);
        }
      }
    }
  }, [id, token]);

  useEffect(() => {
    const epoch = generation.current;
    const refresh = () => {
      if (document.visibilityState === 'visible') void send({ type: 'sync' });
    };
    refresh();
    const timer = window.setInterval(refresh, 2500);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      generation.current = epoch + 1;
      polling.current = false;
      acting.current = false;
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [send]);

  return { view, send, busy, offline, error };
}
