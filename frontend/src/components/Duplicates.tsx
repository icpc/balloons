import { FormEvent, useEffect, useState } from 'react';
import { useSelector } from 'react-redux';
import { useTranslation } from 'react-i18next';
import { RootState } from '../store/store';
import { BalloonColor, InfoHolder, Team } from '../types';
import Modal from './Modal';
import QueueSection from './QueueSection';
import './duplicates.css';

interface Props {
  infoHolder: InfoHolder
  online: boolean
}

function colorName(language: string, hex: string, color?: BalloonColor) {
  return color?.[language === 'ru' ? 'ru' : 'en'] ?? hex;
}

function ColorLabel({ hex, color }: { hex: string, color?: BalloonColor }) {
  const { i18n } = useTranslation();
  return (
    <span className="duplicate-color">
      <span className="duplicate-swatch" style={{ backgroundColor: hex }} />
      <span>{colorName(i18n.language, hex, color)}</span>
      {!!color?.problems.length && <strong>{color.problems.join(', ')}</strong>}
    </span>
  );
}

function teamLabel(team: Team) {
  return [team.hall, team.fullName].filter(Boolean).join(' · ');
}

function DuplicateForm({ infoHolder, online, onClose, onSent }: Props & {
  onClose: () => void
  onSent: (message: string) => void
}) {
  const { t } = useTranslation();
  const { teams, balloonColors } = useSelector((state: RootState) => state.contest);
  const hall = useSelector((state: RootState) => state.hall.selectedHall);
  const [number, setNumber] = useState('');
  const [choice, setChoice] = useState('');
  const [colors, setColors] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const visible = teams.filter(team => !hall || team.hall === hall);
  const place = number.trim();
  const matches = visible.filter(team => team.displayName === place);
  const unknown = place && !visible.some(team => team.displayName.startsWith(place));
  const team = matches.length === 1 ? matches[0] : matches.find(team => team.id === choice);
  const selected = colors.filter(hex => balloonColors.some(item => item.hex === hex));
  const canSubmit = online && !busy && team && selected.length > 0;

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!canSubmit) return;
    setBusy(true);
    setError('');
    try {
      const response = await fetch('/api/duplicates', {
        method: 'POST',
        headers: { 'Authorization': `Bearer ${infoHolder.token}`, 'Content-Type': 'application/json' },
        body: JSON.stringify({ teamId: team.id, colors: selected }),
      });
      if (response.status === 409) {
        setError(t('duplicates.alreadyOpen'));
        return;
      }
      if (!response.ok) throw Error();
      const { added, alreadyOpen } = await response.json() as { added: number, alreadyOpen: number };
      onSent(t(alreadyOpen ? 'duplicates.partlySent' : 'duplicates.sent', { place: team.displayName, added, alreadyOpen }));
    } catch {
      setError(t('duplicates.failed'));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={t('duplicates.title')} className="duplicate-dialog" onClose={onClose}>
      <form onSubmit={event => void submit(event)}>
        <label htmlFor="duplicate-team">{t('duplicates.number')}</label>
        <input
          id="duplicate-team"
          type="text"
          inputMode={visible.every(item => /^\d+$/.test(item.displayName)) ? 'numeric' : 'text'}
          autoComplete="off"
          required
          value={number}
          disabled={busy}
          onChange={(event) => {
            setNumber(event.target.value);
            setChoice('');
            setError('');
          }}
        />
        {matches.length > 1
          ? (
              <select
                required
                aria-label={t('duplicates.chooseTeam')}
                disabled={busy}
                value={choice}
                onChange={(event) => {
                  setChoice(event.target.value);
                  setError('');
                }}
              >
                <option value="">{t('duplicates.chooseTeam')}</option>
                {matches.map(item => <option key={item.id} value={item.id}>{teamLabel(item)}</option>)}
              </select>
            )
          : (
              <div className="duplicate-team-hint" role="status">
                {team ? teamLabel(team) : unknown && t('duplicates.unknownTeam')}
              </div>
            )}
        <fieldset disabled={busy}>
          <legend>{t('duplicates.colors')}</legend>
          <div className="duplicate-options">
            {balloonColors.map(item => (
              <label key={item.hex}>
                <input
                  type="checkbox"
                  name="color"
                  value={item.hex}
                  checked={colors.includes(item.hex)}
                  onChange={(event) => {
                    const checked = event.target.checked;
                    setColors(current => checked ? [...current, item.hex] : current.filter(hex => hex !== item.hex));
                    setError('');
                  }}
                />
                <ColorLabel color={item} hex={item.hex} />
              </label>
            ))}
          </div>
        </fieldset>
        {(!online || error) && <p role="alert" className="form-error">{online ? error : t('connection.lost')}</p>}
        <button className="batch-primary" disabled={!canSubmit}>
          {t('duplicates.send')}
          {selected.length > 0 && ` · ${selected.length}`}
        </button>
      </form>
    </Modal>
  );
}

export function DuplicateButton(props: Props) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [message, setMessage] = useState('');
  useEffect(() => {
    if (!message) return;
    const timer = window.setTimeout(() => setMessage(''), 4000);
    return () => window.clearTimeout(timer);
  }, [message]);

  return (
    <>
      <button
        type="button"
        className="duplicate-button"
        aria-haspopup="dialog"
        disabled={!props.online}
        onClick={() => {
          setMessage('');
          setOpen(true);
        }}
      >
        {t('duplicates.button')}
      </button>
      {message && <span role="status">{message}</span>}
      {open && (
        <DuplicateForm
          {...props}
          onClose={() => setOpen(false)}
          onSent={(text) => {
            setOpen(false);
            setMessage(text);
          }}
        />
      )}
    </>
  );
}

export function DuplicateList({ infoHolder, online, teamMap }: Props & { teamMap: Record<string, Team> }) {
  const { t, i18n } = useTranslation();
  const hall = useSelector((state: RootState) => state.hall.selectedHall);
  const colors = useSelector((state: RootState) => state.contest.balloonColors);
  const duplicates = useSelector((state: RootState) => state.balloons.duplicates);
  const reports = duplicates.filter(report => !hall || teamMap[report.teamId]?.hall === hall);
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);

  async function resolve(id: number) {
    setBusy(true);
    setFailed(false);
    try {
      const response = await fetch(`/api/duplicates/${id}/resolve`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${infoHolder.token}` },
      });
      if (!response.ok && response.status !== 404) setFailed(true);
    } catch {
      setFailed(true);
    } finally {
      setBusy(false);
    }
  }

  return (
    <QueueSection title={t('duplicates.list')} count={reports.length} collapsibleId="duplicate-reports">
      {() => (
        <>
          {reports.map((report) => {
            const team = teamMap[report.teamId];
            const place = team?.displayName ?? report.teamId;
            const color = colors.find(item => item.hex === report.color);
            return (
              <div className="duplicate-row" key={report.id}>
                <div>
                  <strong>{t('batch.table', { place })}</strong>
                  {team && <small>{teamLabel(team)}</small>}
                </div>
                <ColorLabel hex={report.color} color={color} />
                <small>{t('duplicates.reportedBy', { login: report.reportedBy })}</small>
                {infoHolder.info.canManage && (
                  <button
                    type="button"
                    className="duplicate-button"
                    aria-label={t('duplicates.resolveAt', { place, color: colorName(i18n.language, report.color, color) })}
                    disabled={!online || busy}
                    onClick={() => void resolve(report.id)}
                  >
                    {t('duplicates.resolve')}
                  </button>
                )}
              </div>
            );
          })}
          {failed && <p role="alert" className="form-error">{t('duplicates.resolveFailed')}</p>}
        </>
      )}
    </QueueSection>
  );
}
