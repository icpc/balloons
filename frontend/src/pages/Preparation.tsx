import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { StationView, useInflationStation } from '../hooks/useInflationStation';
import { ColorLabel } from './InflationSettings';
import './preparation.css';

interface Props {
  view: StationView
  send: ReturnType<typeof useInflationStation>['send']
  disabled: boolean
  close: () => void
}

function rows(view: StationView, draft?: Record<string, string>) {
  return view.colors.map((item) => {
    const value = draft ? Number(draft[item.color] || 0) : item.target;
    const invalid = !Number.isInteger(value) || value < 0 || value > 2147483647;
    const target = invalid ? 0 : value;
    const batches = view.active.filter(b => b.color === item.color && (target > 0 || b.preparation));
    const assigned = batches.reduce((n, b) => n + b.planned, 0);
    const ready = Math.min(target, item.planReady);
    // A team batch can also cover part of a target. Only count the overlapping units.
    const making = Math.min(target - ready, assigned);
    const remaining = target - ready - making;
    const excess = batches.some(b => b.preparation) && ready + assigned > target;
    return { item, target, ready, making, batches, remaining, invalid, excess };
  });
}

function totals(plan: ReturnType<typeof rows>) {
  const total = plan.reduce((n, row) => n + row.target, 0);
  const ready = plan.reduce((n, row) => n + row.ready, 0);
  const queued = plan.reduce((n, row) => n + row.remaining, 0);
  const making = plan.reduce((n, row) => n + row.making, 0);
  return { total, ready, queued, making };
}

export function PreparationStatus({ view }: { view: StationView }) {
  const { t } = useTranslation();
  const { total, ready, making, queued } = totals(rows(view));
  return (
    <section className="prep-status">
      <div>
        <strong>{t(ready === total ? 'inflation.prepDone' : 'inflation.prepTitle')}</strong>
        <span>
          {t('inflation.prepReady')}
          {' '}
          {ready}
          {' '}
          /
          {' '}
          {total}
        </span>
        <span>
          {t('inflation.prepMaking')}
          {' '}
          {making}
        </span>
        <span>
          {t('inflation.prepUnassigned')}
          {' '}
          {queued}
        </span>
      </div>
      <progress aria-label={t('inflation.prepReady')} value={ready} max={total} />
    </section>
  );
}

export default function Preparation({ view, send, disabled, close }: Props) {
  const { t, i18n } = useTranslation();
  const readPlan = () => ({
    revision: view.revision,
    values: Object.fromEntries(view.colors.map(c => [c.color, c.target ? String(c.target) : ''])),
  });
  const [draft, setDraft] = useState(() => view.preparing ? null : readPlan());
  const [selected, setSelected] = useState<Set<string> | null>(null);
  const stale = draft && draft.revision !== view.revision;
  const plan = rows(view, draft?.values);
  const { total, ready, making, queued } = totals(plan);
  const label = (item: StationView['colors'][number]) => i18n.language === 'ru' ? item.ru : item.en;
  const visible = plan.filter(r => draft ? !selected || selected.has(r.item.color) : r.target > 0 || r.excess);
  visible.sort((a, b) => label(a.item).localeCompare(label(b.item), i18n.language));
  const exceeds = plan.some(r => r.excess);
  const invalid = plan.some(r => r.invalid);

  if (!draft && !view.preparing) {
    return (
      <div className="prep-ended">
        <p>{t('inflation.prepStopped')}</p>
        <button onClick={() => edit()}>{t('inflation.prepEdit')}</button>
        <button onClick={close}>{t('inflation.prepBoard')}</button>
      </div>
    );
  }

  function showSelected(checked: boolean) {
    const colors = plan.filter(r => r.target || r.excess || r.invalid).map(r => r.item.color);
    setSelected(checked ? new Set(colors) : null);
  }

  function edit(reload = false) {
    setSelected(null);
    setDraft(reload && view.preparing ? null : readPlan());
  }

  function hint() {
    if (draft) return t('inflation.prepJoin');
    return t(total === ready ? 'inflation.prepDoneHint' : 'inflation.prepCountHint');
  }

  async function save() {
    if (!draft || stale || disabled || invalid || !total) return;
    const targets = Object.fromEntries(plan.filter(r => r.target > 0).map(r => [r.item.color, r.target]));
    if (await send({ type: 'prepare', targets, revision: draft.revision })) close();
  }

  async function end() {
    if (window.confirm(t('inflation.prepConfirm')) && await send({ type: 'endPreparation', revision: view.revision })) close();
  }

  return (
    <section className="prep">
      <div className="prep-heading">
        <div>
          <h2>{t('inflation.prepTitle')}</h2>
          <p>{t(draft ? 'inflation.prepHelp' : 'inflation.prepActive')}</p>
          {draft && <p>{t('inflation.prepPriority')}</p>}
        </div>
        {!draft && <button disabled={disabled} onClick={() => edit()}>{t('inflation.prepEdit')}</button>}
      </div>
      {stale && (
        <div className="prep-alert" role="alert">
          {t('inflation.prepStale')}
          <button onClick={() => edit(true)}>{t('inflation.prepReload')}</button>
        </div>
      )}
      <div className="prep-stats">
        {[
          ['prepTotal', total],
          ['prepReady', ready],
          ['prepMaking', making],
          ['prepUnassigned', queued],
        ].map(([key, n]) => (
          <div key={key}>
            <span>{t(`inflation.${key}`)}</span>
            <strong>{n}</strong>
          </div>
        ))}
      </div>
      {draft && (
        <label className="prep-filter">
          <input type="checkbox" checked={!!selected} disabled={!selected && !total} onChange={e => showSelected(e.target.checked)} />
          {t('inflation.prepSelected')}
        </label>
      )}
      <table className="prep-table">
        <thead>
          <tr>
            <th>{t('inflation.color')}</th>
            <th>{t('inflation.prepGoal')}</th>
            <th>{t('inflation.prepReady')}</th>
            <th>{t('inflation.prepMaking')}</th>
            <th>{t('inflation.prepUnassigned')}</th>
          </tr>
        </thead>
        <tbody>
          {visible.map(({ item, target, making, remaining, batches, invalid: invalidValue }) => (
            <tr key={item.color} className={target && item.planReady >= target ? 'prep-complete' : ''}>
              <th scope="row">
                <ColorLabel item={item} />
                {batches.length > 0 && (
                  <small>{batches.map(b => t('inflation.station', { n: b.station })).join(', ')}</small>
                )}
              </th>
              <td>
                {draft
                  ? (
                      <input
                        type="number"
                        inputMode="numeric"
                        min="0"
                        max="2147483647"
                        step="1"
                        placeholder="0"
                        aria-invalid={invalidValue}
                        aria-label={t('inflation.prepGoal') + ' · ' + label(item)}
                        disabled={!!stale || disabled}
                        value={draft.values[item.color] ?? ''}
                        onChange={e => setDraft({ ...draft, values: { ...draft.values, [item.color]: e.target.value } })}
                      />
                    )
                  : target}
              </td>
              <td>{item.planReady}</td>
              <td>{making || '—'}</td>
              <td>{remaining || '—'}</td>
            </tr>
          ))}
        </tbody>
      </table>
      {exceeds && <p className="prep-alert">{t('inflation.prepExcess')}</p>}
      <div className="prep-footer">
        {invalid ? <p role="alert">{t('inflation.prepInvalid')}</p> : <p>{hint()}</p>}
        {draft
          ? (
              <>
                <button onClick={() => view.preparing ? setDraft(null) : close()}>{t('inflation.prepCancel')}</button>
                <button className="prep-primary" disabled={disabled || !!stale || !total || invalid} onClick={() => void save()}>
                  {t(view.preparing ? 'inflation.prepSave' : 'inflation.prepStart')}
                </button>
              </>
            )
          : (
              <>
                <button disabled={disabled} onClick={() => void end()}>{t('inflation.prepFinish')}</button>
                <button className="prep-primary" onClick={close}>{t('inflation.prepBoard')}</button>
              </>
            )}
      </div>
    </section>
  );
}
