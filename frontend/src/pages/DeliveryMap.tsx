import { CSSProperties, useEffect, useMemo, useRef, useState } from 'react';
import { shallowEqual, useSelector } from 'react-redux';
import { Navigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { GlobalError } from '../components/GlobalError';
import { RootState } from '../store/store';
import { InfoHolder, PaletteColor } from '../types';
import { DeliveryHall, deliveryHalls, DeliveryTable, selectDelivered } from '../util/deliveryMap';
import { seatSpacing } from '../util/seatSpacing';
import './deliveryMap.css';

function Dot({ hex }: { hex: string | null }) {
  return <span aria-hidden="true" className={hex ? 'delivery-dot' : 'delivery-dot unknown'} style={{ backgroundColor: hex ?? undefined }} />;
}

function TableDetails({ table, close }: { table: DeliveryTable, close: () => void }) {
  const { t } = useTranslation();
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    ref.current?.showModal();
  }, []);
  return (
    <dialog
      className="delivery-details"
      ref={ref}
      aria-labelledby="table-title"
      onClose={close}
      onClick={(event) => { if (event.target === event.currentTarget) ref.current?.close(); }}
    >
      <div className="dialog-body">
        <h2 id="table-title">{t('batch.table', { place: table.place })}</h2>
        <button className="dialog-close" aria-label={t('common.close')} onClick={() => ref.current?.close()}>×</button>
        <div>
          {table.teams.join(' · ')}
          <p>{t('deliveryMap.total', { n: table.total })}</p>
          <ul>
            {[...table.colors.values()].map(color => (
              <li key={color.hex}>
                <Dot hex={color.hex} />
                <span>{color.label || t('deliveryMap.unknown')}</span>
                <small>{color.problems.join(', ')}</small>
                <strong>{`×${color.problems.length}`}</strong>
              </li>
            ))}
          </ul>
        </div>
      </div>
    </dialog>
  );
}

function TableButton({ table, select, style }: { table: DeliveryTable, select: () => void, style?: CSSProperties }) {
  const { t } = useTranslation();
  const title = t('batch.table', { place: table.place });
  const counts = [...table.colors.values()];
  const description = counts.map(c => `${c.label || t('deliveryMap.unknown')} ×${c.problems.length}`);
  const label = [title, t('deliveryMap.total', { n: table.total }), ...description].join(', ');
  // Fit one dot per balloon below the table number, even late in the contest.
  const rows = Math.max(1, Math.round(Math.sqrt(table.total * 0.56)));
  const columns = Math.max(1, Math.ceil(table.total / rows));
  const size = Math.min(0.24, 0.84 / columns, 0.52 / rows);
  return (
    <button
      className={table.total ? 'delivery-table filled' : 'delivery-table'}
      style={style}
      title={label}
      aria-label={label}
      aria-haspopup="dialog"
      onClick={select}
    >
      <span className="delivery-table-head">
        <span>{table.place}</span>
        <strong>{table.total}</strong>
      </span>
      {!!table.total && (
        <span className="delivery-dots" style={{ fontSize: `${size}em` }}>
          {counts.flatMap(color => color.problems.map((_, i) => <Dot key={`${color.hex}-${i}`} hex={color.hex} />))}
        </span>
      )}
    </button>
  );
}

function HallMap({ hall }: { hall: DeliveryHall }) {
  const { t } = useTranslation();
  const [zoomed, setZoomed] = useState(false);
  const [place, setPlace] = useState<string>();
  const selected = place !== undefined ? hall.tables.get(place) : undefined;
  const tables = [...hall.tables.values()];
  const seats = tables.flatMap(table => table.seat ?? []);
  const unmapped = tables.filter(table => !table.seat && table.total);
  const { xs, ys, dx, dy } = seatSpacing(seats);
  const left = Math.min(...xs);
  const top = Math.max(...ys);
  const columns = (Math.max(...xs) - left) / dx + 1;
  const rows = (top - Math.min(...ys)) / dy + 1;

  return (
    <section className="delivery-hall">
      <div className="delivery-heading">
        <h2>{hall.hall ? `${t('halls.hall')} ${hall.hall}` : t('batch.map')}</h2>
        <span>{t('deliveryMap.total', { n: hall.total })}</span>
        {!!seats.length && (
          <button className="batch-map-reset" onClick={() => setZoomed(!zoomed)}>
            {t(zoomed ? 'batch.overview' : 'batch.zoom')}
          </button>
        )}
      </div>
      {seats.length
        ? (
            <div className="delivery-scroll">
              <div
                className="delivery-floor"
                style={{
                  fontSize: zoomed ? '5.5rem' : `clamp(2.9rem, ${100 / columns}cqw, 5.5rem)`,
                  width: `${columns}em`,
                  height: `${rows}em`,
                }}
              >
                {seats.map(seat => (
                  <TableButton
                    key={seat.place}
                    table={hall.tables.get(seat.place)!}
                    select={() => setPlace(seat.place)}
                    style={{ left: `${(seat.x - left) / dx}em`, top: `${(top - seat.y) / dy}em` }}
                  />
                ))}
              </div>
            </div>
          )
        : <p>{t('deliveryMap.noSeats')}</p>}
      {!!unmapped.length && (
        <>
          <h3>{t('deliveryMap.unmapped')}</h3>
          <div className="delivery-unmapped">
            {unmapped.map(table => <TableButton key={table.place} table={table} select={() => setPlace(table.place)} />)}
          </div>
        </>
      )}
      {selected && <TableDetails table={selected} close={() => setPlace(undefined)} />}
    </section>
  );
}

function MapView({ palette }: { palette: PaletteColor[] }) {
  const { t, i18n } = useTranslation();
  const contest = useSelector((state: RootState) => state.contest);
  const selectedHall = useSelector((state: RootState) => state.hall.selectedHall);
  const delivered = useSelector(selectDelivered, shallowEqual);
  const halls = useMemo(
    () => deliveryHalls(contest, delivered, palette, i18n.language === 'ru' ? 'ru' : 'en'),
    [contest, delivered, palette, i18n.language],
  );
  if (!contest.seats && !contest.teams.length) return <main>{t('common.loading')}</main>;
  const shown = halls.filter(h => selectedHall === null || h.hall === selectedHall);

  return (
    <main className="delivery-map">
      <h1>{t('deliveryMap.title')}</h1>
      <p>{t('deliveryMap.hint')}</p>
      {shown.map(hall => <HallMap key={JSON.stringify(hall.hall)} hall={hall} />)}
      {!shown.length && <p>{t('deliveryMap.noSeats')}</p>}
    </main>
  );
}

export default function DeliveryMap({ infoHolder }: { infoHolder: InfoHolder }) {
  const { t } = useTranslation();
  const { token, info } = infoHolder;
  if (!token || !info.login) return <Navigate to="/login" replace state={{ returnTo: '/delivery-map' }} />;
  if (!info.canAccess || !info.canManage) return <GlobalError title={t('errors.noAccess')} message={t('errors.contactAdmin')} />;
  return <MapView palette={info.deliveryPalette ?? []} />;
}
