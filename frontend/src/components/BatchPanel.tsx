import { useRef, useState } from 'react';
import { useSelector } from 'react-redux';
import { useTranslation } from 'react-i18next';
import { Balloon, Contest, InfoHolder, Seat, Team } from '../types';
import { RootState } from '../store/store';
import { useContestMaps } from '../hooks/useContestMaps';
import { useBatchAvailability } from '../hooks/useBatchAvailability';
import { useWebSocket } from '../contexts/WebSocketContext';
import ProblemBox from './ProblemBox';
import SeatingMap from './SeatingMap';
import './batch.css';

interface Stop {
  place: string
  hall: string | null
  teamNames: Set<string>
  seat?: Seat
  balloons: Balloon[]
}

function orderedStops(stops: Stop[], rowPriorities: Contest['rowPriorities']) {
  const remaining = [...stops]; // The store keeps balloons in submission order.
  const route: Stop[] = [];
  while (remaining.length) {
    const last = route[route.length - 1]?.seat;
    const rank = (stop: Stop) => {
      if (!last) return 0;
      if (!stop.seat || last.hall !== stop.hall) return Infinity;
      return rowPriorities?.[last.row]?.[stop.seat.row] ?? 0;
    };
    const distance = (stop: Stop) => last && stop.seat && last.hall === stop.hall
      ? Math.hypot(last.x - stop.seat.x, last.y - stop.seat.y)
      : Infinity;
    let nearest = 0;
    for (let i = 1; i < remaining.length; i++) {
      const candidate = remaining[i];
      const best = remaining[nearest];
      if (rank(candidate) < rank(best) || (rank(candidate) === rank(best) && distance(candidate) < distance(best))) nearest = i;
    }
    route.push(...remaining.splice(nearest, 1));
  }
  return route;
}

export default function BatchPanel({ contest, infoHolder }: { contest: Contest, infoHolder: InfoHolder }) {
  const { t } = useTranslation();
  const ws = useWebSocket();
  const balloons = useSelector((s: RootState) => s.balloons.items);
  const hall = useSelector((s: RootState) => s.hall.selectedHall);
  const { teamMap, problemsMap } = useContestMaps(contest);
  const [quantity, setQuantity] = useState('5');
  const [focus, setFocus] = useState<string | null>(null);
  const [zoomedHall, setZoomedHall] = useState<string | null>();
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const [message, setMessage] = useState('');
  const active = balloons.filter(b => !b.isFTS && b.batchId && !b.delivered && b.takenBy === infoHolder.info.login);
  const batchId = active[0]?.batchId;
  const mine = active.filter(b => b.batchId === batchId);
  const seats = contest.seats ?? [];

  const byHall = new Map<string | null, Map<string, Seat>>();
  for (const seat of seats) {
    if (!byHall.has(seat.hall)) byHall.set(seat.hall, new Map());
    byHall.get(seat.hall)!.set(seat.place, seat);
  }
  const hasSeating = hall === null ? byHall.size > 0 : byHall.has(hall);
  const { availability, refresh } = useBatchAvailability(batchId || hasSeating ? infoHolder.token : null, hall);
  if (!batchId && !hasSeating) return null;

  const seatFor = (team?: Team) => team && byHall.get(team.hall)?.get(team.displayName);
  const available = availability?.count ?? 0;
  const availabilityLabel = availability === undefined
    ? t('common.loading')
    : availability === null
      ? t('batch.availabilityFailed')
      : available === 0 ? t('batch.noneReady') : t('batch.available', { n: available });
  const count = Math.min(Number(quantity), available);
  const groups = new Map<string, Stop>();
  for (const balloon of mine) {
    const team = teamMap[balloon.teamId] ?? { id: balloon.teamId, displayName: balloon.teamId, hall: null, fullName: '' };
    const key = JSON.stringify([team.hall, team.displayName]);
    const stop: Stop = groups.get(key) ?? {
      place: team.displayName, hall: team.hall, teamNames: new Set<string>(), seat: seatFor(team), balloons: [],
    };
    stop.teamNames.add(team.fullName);
    stop.balloons.push(balloon);
    groups.set(key, stop);
  }
  const stops = orderedStops([...groups.values()], contest.rowPriorities);
  const keyFor = (stop: Stop) => JSON.stringify([stop.hall, stop.place]);
  const selected = stops.find(s => s.seat && keyFor(s) === focus);
  const routeHalls = stops.length ? [...new Set(stops.map(s => s.hall))] : availability ? [availability.hall] : [];
  const online = ws?.readyState === WebSocket.OPEN;

  async function submit(action: 'take' | 'deliver' | 'return' | Stop) {
    if (lock.current || !online || (action !== 'take' && !batchId)) return;
    lock.current = true;
    setBusy(true);
    setMessage('');
    try {
      const operation = typeof action === 'object' ? 'deliver-stop' : action;
      const path = batchId && action !== 'take' ? `/api/batches/${encodeURIComponent(batchId)}/${operation}` : '/api/batches';
      let body: string | undefined;
      if (action === 'take') body = JSON.stringify({ count, hall, batchId, expectedSize: mine.length });
      if (typeof action === 'object') body = JSON.stringify({ place: action.place, hall: action.hall });
      const response = await fetch(path, {
        method: 'POST',
        headers: { 'Authorization': `Bearer ${infoHolder.token}`, 'Content-Type': 'application/json' },
        body,
      });
      if (response.ok || response.status === 409) refresh();
      if (!response.ok) throw Error();
      if (typeof action === 'object') {
        setFocus(current => current === keyFor(action) ? null : current);
        setMessage(t('batch.stopDelivered', { place: action.place }));
      } else {
        setFocus(null);
      }
      if (action === 'deliver') setMessage(t('batch.finished'));
      if (action === 'return') setMessage(t('batch.returned'));
    } catch {
      setMessage(t('batch.failed'));
    } finally {
      lock.current = false;
      setBusy(false);
    }
  }

  const picker = (
    <div className="batch-picker">
      <label htmlFor="batch-count">{t('batch.quantity')}</label>
      <div className="batch-controls">
        <div className="batch-stepper">
          <button aria-label={t('batch.less')} disabled={count <= 1} onClick={() => setQuantity(String(count - 1))}>−</button>
          <input
            id="batch-count"
            type="number"
            min="1"
            max={available}
            disabled={available === 0}
            step="1"
            inputMode="numeric"
            value={quantity === '' ? '' : count}
            onChange={e => setQuantity(e.target.value)}
          />
          <button aria-label={t('batch.more')} disabled={count >= available} onClick={() => setQuantity(String(count + 1))}>+</button>
        </div>
        <button className="batch-primary" disabled={busy || !online || !Number.isInteger(count) || count < 1} onClick={() => void submit('take')}>
          {t(batchId ? 'batch.add' : 'batch.take')}
        </button>
      </div>
    </div>
  );

  return (
    <section className="batch-panel" aria-labelledby="batch-heading">
      <div className="batch-head">
        <h2 id="batch-heading">{t(batchId ? 'batch.route' : 'batch.takeTitle')}</h2>
        <span className="batch-total">{batchId ? t('batch.inHand', { n: mine.length }) : availabilityLabel}</span>
      </div>
      {!batchId && picker}
      {routeHalls.map((mapHall) => {
        const shownSeats = byHall.get(mapHall);
        if (!shownSeats?.size) return null;
        const focusedPlace = selected?.hall === mapHall ? selected.place : null;
        const zoomed = zoomedHall === mapHall;
        const markers = stops.flatMap((stop, index) => stop.hall === mapHall && stop.seat
          ? [{
              place: stop.place,
              number: index + 1,
              colors: stop.balloons.map(b => problemsMap[b.problemId]?.color ?? '#aaa'),
            }]
          : []);
        return (
          <div key={JSON.stringify(mapHall)}>
            <div className="batch-map-head">
              <h3>
                {t('batch.map')}
                {mapHall && ` · ${mapHall}`}
              </h3>
              <button
                className="batch-map-reset"
                onClick={() => {
                  if (focusedPlace) setFocus(null);
                  setZoomedHall(zoomed || focusedPlace ? undefined : mapHall);
                }}
              >
                {t(focusedPlace || zoomed ? 'batch.overview' : 'batch.zoom')}
              </button>
            </div>
            <div className={zoomed && !focusedPlace ? 'batch-map-scroll zoomed' : 'batch-map-scroll'}>
              <SeatingMap seats={[...shownSeats.values()]} stops={markers} focus={focusedPlace} />
            </div>
          </div>
        );
      })}
      {batchId && (
        <>
          <ol className="batch-stops">
            {stops.map((stop, i) => (
              <li key={keyFor(stop)}>
                <button
                  className="batch-stop"
                  disabled={!stop.seat}
                  aria-pressed={selected === stop}
                  onClick={() => setFocus(selected === stop ? null : keyFor(stop))}
                >
                  <span className="batch-stop-index">{i + 1}</span>
                  <span className="batch-destination">
                    <strong>
                      {t('batch.table', { place: stop.place })}
                      {routeHalls.length > 1 && stop.hall && ` · ${stop.hall}`}
                    </strong>
                    <small>
                      {[...stop.teamNames].join(' · ')}
                      {!stop.seat && ` · ${t('batch.unmapped')}`}
                    </small>
                  </span>
                  <span className="batch-colors">
                    {stop.balloons.map(b => <ProblemBox key={b.runId} problem={problemsMap[b.problemId] ?? { id: b.problemId, name: b.problemId, alias: b.problemId, color: null }} />)}
                  </span>
                </button>
                {stops.length > 1 && (
                  <button
                    className="batch-stop-done"
                    disabled={!online || busy}
                    aria-label={t('batch.doneAt', { place: stop.place })}
                    onClick={() => void submit(stop)}
                  >
                    {t('balloons.actions.done')}
                  </button>
                )}
              </li>
            ))}
          </ol>
          <button className="batch-primary batch-finish" disabled={!online || busy} onClick={() => void submit('deliver')}>{t('batch.finish', { n: mine.length })}</button>
          <button className="batch-return" disabled={!online || busy} onClick={() => void submit('return')}>{t('batch.return')}</button>
          {available > 0
            ? (
                <details className="batch-add" key={batchId}>
                  <summary>{t('batch.addMore')}</summary>
                  {picker}
                </details>
              )
            : <p className="batch-message">{availabilityLabel}</p>}
        </>
      )}
      {message && <p className="batch-message" role="status">{message}</p>}
    </section>
  );
}
