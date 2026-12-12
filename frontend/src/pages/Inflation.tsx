import { useEffect, useRef, useState } from 'react';
import { Navigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { InfoHolder } from '../types';
import { GlobalError } from '../components/GlobalError';
import { newOperationId, useInflationStation } from '../hooks/useInflationStation';
import InflationSettings, { ColorLabel } from './InflationSettings';
import './inflation.css';
import Preparation, { PreparationStatus } from './Preparation';

function Station({ token }: { token: string }) {
  const { t, i18n } = useTranslation();
  const { view, send, busy, offline, error } = useInflationStation(token);
  const [screen, setScreen] = useState<'board' | 'queue' | 'settings' | 'prep'>('board');
  const [partialId, setPartialId] = useState<string>();
  const [quantity, setQuantity] = useState('');
  const main = useRef<HTMLElement>(null);
  const partialInput = useRef<HTMLInputElement>(null);
  const rightShift = useRef(false);
  const mine = view?.active.find(b => b.station === view.number);
  const partial = !!mine && partialId === mine.id;
  const disabled = busy || offline;
  const focusBoard = () => main.current?.focus({ preventScroll: true });

  useEffect(() => {
    main.current?.focus({ preventScroll: true });
    const release = () => {
      rightShift.current = false;
    };
    const keyup = (e: KeyboardEvent) => {
      if (e.code === 'ShiftRight') release();
    };
    window.addEventListener('keyup', keyup);
    window.addEventListener('blur', release);
    return () => {
      window.removeEventListener('keyup', keyup);
      window.removeEventListener('blur', release);
    };
  }, []);
  useEffect(() => {
    if (partial) partialInput.current?.focus();
  }, [partial]);

  function switchScreen(next: typeof screen) {
    setScreen(next);
    setPartialId(undefined);
    focusBoard();
  }

  function finish(count?: number) {
    if (!mine || disabled) return;
    void send({ type: 'finish', batchId: mine.id, quantity: count }).then((ok) => {
      if (ok) {
        setPartialId(undefined);
        focusBoard();
      }
    });
  }

  function act(command: Parameters<typeof send>[0]) {
    void send(command);
    focusBoard();
  }

  function skip() {
    if (mine && !disabled) {
      act({ type: 'skip', batchId: mine.id });
    }
  }

  const colors = new Map(view?.colors.map(item => [item.color, item]));
  const inventory = view?.colors.filter(c => c.free !== 0 || c.lost > 0) ?? [];
  const activeColor = mine && colors.get(mine.color);
  const label = (color: string) => {
    const item = colors.get(color);
    return (i18n.language === 'ru' ? item?.ru : item?.en) ?? color;
  };
  const deferred = view?.colors.filter(c => c.remaining > 0 && c.deferredFor > 0) ?? [];
  const handoff = mine?.preparation && !view?.preparing;
  const unfinished = view?.active.filter(b => b.preparation && b.station !== view.number) ?? [];
  const liveWaiting = view?.colors.reduce((n, c) => n + c.liveRemaining, 0) ?? 0;
  function idleMessage() {
    if (view?.paused) return t('inflation.paused');
    if (deferred.length) return t('inflation.deferredOnly');
    if (view?.preparing && view.colors.every(c => c.planReady >= c.target)) return t('inflation.prepDone');
    if (!view?.preparing && !view?.contestLoaded && !view?.contestStarted) return t('inflation.prepWaiting');
    return t(view?.preparing ? 'inflation.prepOther' : 'inflation.waiting');
  }

  return (
    <main
      ref={main}
      tabIndex={-1}
      aria-label={t('inflation.heading')}
      className={`infl-station ${screen === 'board' ? 'infl-dark' : 'infl-light'}`}
      onKeyDown={(e) => {
        if (screen === 'settings' || screen === 'prep' || partial || document.hidden || e.nativeEvent.isComposing || e.ctrlKey || e.altKey || e.metaKey) return;
        if ((e.target as Element).closest('input, textarea, select, [contenteditable="true"], [role="dialog"]')) return;
        if (e.code === 'ShiftRight') rightShift.current = true;
        if (!mine || disabled) return;
        const isSkip = (e.code === 'Minus' || e.code === 'NumpadSubtract') && e.shiftKey && rightShift.current;
        const isDone = e.code === 'Space' && !e.shiftKey && !(e.target as Element).closest('button, a');
        if (!isSkip && !isDone) return;
        e.preventDefault();
        if (!e.repeat) {
          if (isSkip) skip();
          else finish();
        }
      }}
    >
      <header className="infl-head">
        <h1>
          {t('inflation.heading')}
          {view && <span>{t('inflation.station', { n: view.number })}</span>}
        </h1>
        <div className="infl-tools">
          <button className="prep-open" disabled={!view} aria-pressed={screen === 'prep'} onClick={() => switchScreen(screen === 'prep' ? 'board' : 'prep')}>
            {t(screen === 'prep' ? 'inflation.board' : 'inflation.prep')}
          </button>
          <button aria-pressed={screen === 'queue'} onClick={() => switchScreen(screen === 'queue' ? 'board' : 'queue')}>{t(screen === 'queue' ? 'inflation.board' : 'inflation.queue')}</button>
          <button aria-pressed={screen === 'settings'} onClick={() => switchScreen(screen === 'settings' ? 'board' : 'settings')}>{t(screen === 'settings' ? 'common.close' : 'inflation.settings')}</button>
        </div>
      </header>
      {(error || offline) && <p role="alert" className="infl-error">{t(offline ? 'inflation.offline' : `inflation.${error}`)}</p>}
      {!view && <p role="status">{t('common.loading')}</p>}
      {view && screen === 'prep' && <Preparation view={view} send={send} disabled={disabled} close={() => switchScreen('board')} />}
      {view && screen !== 'prep' && (screen === 'settings'
        ? <InflationSettings view={view} send={send} disabled={disabled} close={() => switchScreen('board')} />
        : (
            <>
              {view.preparing && <PreparationStatus view={view} />}
              {view.preparing && mine && (
                <div className="prep-assignment" role="status">
                  <strong>{t(mine.preparation ? 'inflation.prepBatch' : 'inflation.teamBatch')}</strong>
                  {mine.preparation && activeColor && activeColor.liveNeeded > 0 && (
                    <span>{t('inflation.prepSameColor')}</span>
                  )}
                  {liveWaiting > 0 && <span>{t('inflation.teamWaiting', { n: liveWaiting })}</span>}
                </div>
              )}
              {handoff && <p className="prep-alert" role="status">{t('inflation.prepHandoff')}</p>}
              {!view.preparing && !handoff && unfinished.length > 0 && (
                <p className="prep-alert" role="status">
                  {t('inflation.prepUnfinished', { stations: unfinished.map(b => t('inflation.station', { n: b.station })).join(', ') })}
                </p>
              )}
              {mine && activeColor
                ? (
                    <section className="infl-task" aria-live="polite" aria-atomic="true">
                      <strong className="infl-quantity">{mine.planned}</strong>
                      <h2><ColorLabel item={activeColor} /></h2>
                    </section>
                  )
                : <h2 className="infl-idle">{idleMessage()}</h2>}
              {mine && !partial && (
                <div className="infl-actions">
                  <button className="infl-done" disabled={disabled} onClick={() => finish()}>
                    {t('inflation.done')}
                    {' '}
                    <kbd>{t('inflation.space')}</kbd>
                  </button>
                  <button disabled={disabled} onClick={skip}>
                    {t(handoff ? 'inflation.prepRelease' : 'inflation.skip')}
                    {' '}
                    <kbd>
                      {t('inflation.rightShift')}
                      {' '}
                      + −
                    </kbd>
                  </button>
                  <button
                    disabled={disabled}
                    onClick={() => {
                      setPartialId(mine.id);
                      setQuantity('');
                    }}
                  >
                    {t('inflation.partial')}
                  </button>
                </div>
              )}
              {partial && mine && (
                <form
                  className="infl-partial"
                  onSubmit={(e) => {
                    e.preventDefault();
                    finish(Number(quantity));
                  }}
                >
                  <label>
                    {t('inflation.actual', { n: mine.planned })}
                    <input ref={partialInput} required type="number" min="1" max={mine.planned} value={quantity} onChange={e => setQuantity(e.target.value)} />
                  </label>
                  <button disabled={disabled}>{t('inflation.count')}</button>
                  <button
                    type="button"
                    onClick={() => {
                      setPartialId(undefined);
                      focusBoard();
                    }}
                  >
                    {t('inflation.cancel')}
                  </button>
                </form>
              )}
              {deferred.length > 0 && (!mine || screen === 'queue') && (
                <ul className="infl-deferred">
                  {deferred.map(c => (
                    <li key={c.color}>
                      <ColorLabel item={c} />
                      {' '}
                      <span>{t('inflation.deferred', { n: c.deferredFor })}</span>
                      <button disabled={disabled} onClick={() => act({ type: 'restore', color: c.color })}>{t('inflation.restore')}</button>
                    </li>
                  ))}
                </ul>
              )}
              {screen === 'queue' && (
                <div className="infl-lists">
                  <section>
                    <h2>{t('inflation.remaining')}</h2>
                    <ul>
                      {view.colors.filter(c => c.remaining > 0).map(c => (
                        <li key={c.color}>
                          <ColorLabel item={c} />
                          {view.preparing && c.liveRemaining > 0 && <small>{t('inflation.teamUnits', { n: c.liveRemaining })}</small>}
                          <strong>{c.remaining}</strong>
                        </li>
                      ))}
                    </ul>
                    {!view.colors.some(c => c.remaining > 0) && <p>{t('inflation.empty')}</p>}
                    <p>{t('inflation.unassigned', { n: view.unassigned })}</p>
                  </section>
                  <section>
                    <h2>{t('inflation.assigned')}</h2>
                    <ul>
                      {view.active.map(b => (
                        <li key={b.id}>
                          <span>{t('inflation.station', { n: b.station })}</span>
                          <ColorLabel item={colors.get(b.color)!} />
                          <strong>{b.planned}</strong>
                        </li>
                      ))}
                    </ul>
                    {!view.active.length && <p>{t('inflation.noActive')}</p>}
                  </section>
                  <section className="infl-ready">
                    <h2>{t('inflation.ready')}</h2>
                    <p>{t('inflation.readyHint')}</p>
                    <ul>
                      {inventory.map(c => (
                        <li key={c.color}>
                          <ColorLabel item={c} />
                          <strong>{c.free}</strong>
                          {c.lost > 0 && <small>{t('inflation.lost', { n: c.lost })}</small>}
                          <button
                            disabled={disabled || c.free < 1}
                            onClick={() => {
                              if (window.confirm(t('inflation.confirmLoss', { color: label(c.color) }))) {
                                act({ type: 'loss', color: c.color, expected: c.lost, quantity: 1, operationId: newOperationId() });
                              }
                            }}
                          >
                            {t('inflation.loss')}
                          </button>
                        </li>
                      ))}
                    </ul>
                    {!inventory.length && <p>{t('inflation.noReady')}</p>}
                  </section>
                </div>
              )}
              <div className="infl-bottom">
                <button disabled={disabled} onClick={() => act({ type: view.paused ? 'resume' : 'pause' })}>
                  {t(view.paused ? 'inflation.resume' : 'inflation.pause')}
                </button>
                {view.preparing && view.paused && !mine && <span>{t('inflation.prepPaused')}</span>}
                {view.paused && mine && <span>{t('inflation.pauseAfter')}</span>}
                {view.undo && (
                  <span className="infl-receipt" role="status">
                    {t('inflation.receipt', { n: view.undo.confirmed, color: label(view.undo.color) })}
                    <button disabled={disabled} onClick={() => act({ type: 'undo', batchId: view.undo!.id })}>{t('inflation.undo')}</button>
                  </span>
                )}
              </div>
            </>
          ))}
    </main>
  );
}

export default function Inflation({ infoHolder }: { infoHolder: InfoHolder }) {
  const { t } = useTranslation();
  if (!infoHolder.token || !infoHolder.info.login) return <Navigate to="/login" replace state={{ returnTo: '/inflation' }} />;
  if (!infoHolder.info.canInflate) return <GlobalError title={t('errors.noAccess')} message={t('errors.contactAdmin')} />;
  return <Station key={infoHolder.token} token={infoHolder.token} />;
}
