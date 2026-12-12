import { useCallback, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

interface ReplayStatus {
  generation: string
  elapsedMs: number
  durationMs: number
  released: number
  total: number
}

function clock(ms: number) {
  const seconds = Math.floor(ms / 1000);
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}

export default function DemoReplayBar({ token }: { token: string }) {
  const { t } = useTranslation();
  const [status, setStatus] = useState<ReplayStatus>();
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);
  const pendingReset = useRef(false);
  const sequence = useRef(0);
  const request = useCallback(async (generation?: string) => {
    const serial = ++sequence.current;
    const suffix = generation ? `/${encodeURIComponent(generation)}/restart` : '';
    try {
      const response = await fetch(`/api/demo-replay${suffix}`, {
        method: generation ? 'POST' : 'GET',
        headers: { Authorization: `Bearer ${token}` }, cache: 'no-store', signal: AbortSignal.timeout(6000),
      });
      if (generation && response.status === 409) return;
      if (!response.ok) throw Error();
      const result = await response.json() as ReplayStatus;
      if (serial === sequence.current) {
        setStatus(result);
        setFailed(false);
      }
    } catch {
      if (serial === sequence.current) setFailed(true);
    }
  }, [token]);
  useEffect(() => {
    let mounted = true;
    let timer: number;
    async function poll() {
      if (!document.hidden && !pendingReset.current) await request();
      if (mounted) timer = window.setTimeout(() => void poll(), 1000);
    }
    void poll();
    return () => {
      mounted = false;
      window.clearTimeout(timer);
    };
  }, [request]);

  async function restart() {
    if (!status || pendingReset.current) return;
    pendingReset.current = true;
    setBusy(true);
    try {
      await request(status.generation);
    } finally {
      pendingReset.current = false;
      setBusy(false);
    }
  }

  return (
    <aside className="demo-replay" aria-label={t('demo.title')}>
      <strong>{t('demo.title')}</strong>
      {status && (
        <>
          <span>{`${clock(status.elapsedMs)} / ${clock(status.durationMs)}`}</span>
          <span>{t('demo.released', { n: status.released, total: status.total })}</span>
        </>
      )}
      <button disabled={!status || busy} onClick={() => void restart()}>{t('demo.restart')}</button>
      {failed && <small role="status">{t('demo.retry')}</small>}
    </aside>
  );
}
