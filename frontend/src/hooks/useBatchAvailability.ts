import { useEffect, useRef, useState } from 'react';
import { useWebSocket } from '../contexts/WebSocketContext';

interface Availability {
  hall: string
  count: number
}

export function useBatchAvailability(token: string | null, hall: string | null) {
  const ws = useWebSocket();
  const [result, setResult] = useState<{ token: string, filter: string, value: Availability | null }>();
  const requestRefresh = useRef<() => void>(undefined);

  useEffect(() => {
    setResult(undefined);
    if (!token || !hall) return;
    const filter = { token, filter: hall };
    const url = `/api/batches/availability?hall=${encodeURIComponent(hall)}`;
    let closed = false;
    let activeRequest: AbortController | undefined;
    let timer: number | undefined;
    let discardResponse = false;
    let refreshAgain = false;

    function schedule() {
      if (document.hidden || closed || timer !== undefined) return;
      if (activeRequest) {
        refreshAgain = true;
        return;
      }
      // A single batch can produce many balloon updates in quick succession.
      timer = window.setTimeout(() => void load(), 75);
    }

    async function load() {
      timer = undefined;
      if (document.hidden || closed) return;
      const controller = new AbortController();
      activeRequest = controller;
      const timeout = window.setTimeout(() => controller.abort(), 10000);
      discardResponse = false;
      let value: Availability | null = null;
      try {
        const response = await fetch(url, {
          headers: { Authorization: `Bearer ${token}` }, cache: 'no-store',
          signal: controller.signal,
        });
        if (response.ok) {
          const data = await response.json() as Availability;
          if (data.hall === hall) value = data;
        }
      } catch {
        // Retry on the next poll or delivery update.
      } finally {
        window.clearTimeout(timeout);
        activeRequest = undefined;
      }
      if (closed) return;
      if (!discardResponse) setResult({ ...filter, value });
      if (refreshAgain) {
        refreshAgain = false;
        schedule();
      }
    }

    requestRefresh.current = () => {
      discardResponse = true;
      setResult(undefined);
      schedule();
    };
    schedule();
    ws?.addEventListener('message', schedule);
    document.addEventListener('visibilitychange', schedule);
    const interval = window.setInterval(() => {
      if (!activeRequest) schedule();
    }, 2500);
    return () => {
      closed = true;
      activeRequest?.abort();
      requestRefresh.current = undefined;
      window.clearTimeout(timer);
      window.clearInterval(interval);
      ws?.removeEventListener('message', schedule);
      document.removeEventListener('visibilitychange', schedule);
    };
  }, [hall, token, ws]);

  const availability = result?.filter === hall && result.token === token ? result.value : undefined;
  return { availability, refresh: () => requestRefresh.current?.() };
}
