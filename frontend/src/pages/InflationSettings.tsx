import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ColorQueue, StationView, useInflationStation } from '../hooks/useInflationStation';

type Send = ReturnType<typeof useInflationStation>['send'];

export function ColorLabel({ item }: { item: ColorQueue }) {
  const { i18n } = useTranslation();
  return (
    <span className="infl-color">
      <span aria-hidden="true" className="infl-dot" style={{ backgroundColor: item.color }} />
      {i18n.language === 'ru' ? item.ru : item.en}
    </span>
  );
}

function StockEditor({ item, send, disabled }: { item: ColorQueue, send: Send, disabled: boolean }) {
  const { t } = useTranslation();
  const [value, setValue] = useState(String(item.stock));
  return (
    <form onSubmit={(e) => {
      e.preventDefault();
      void send({ type: 'stock', color: item.color, quantity: Number(value), expected: item.stock });
    }}
    >
      <label>
        {t('inflation.openingStock')}
        <input required type="number" min="0" max="2147483647" value={value} onChange={e => setValue(e.target.value)} />
      </label>
      <button disabled={disabled || Number(value) === item.stock}>{t('common.save')}</button>
    </form>
  );
}

export default function InflationSettings({ view, send, disabled, close }: { view: StationView, send: Send, disabled: boolean, close: () => void }) {
  const { t, i18n } = useTranslation();
  const [size, setSize] = useState(String(view.batchSize));
  const [skip, setSkip] = useState(String(view.skipLength));
  const label = (c: ColorQueue) => i18n.language === 'ru' ? c.ru : c.en;
  const sorted = [...view.colors].sort((a, b) => label(a).localeCompare(label(b), i18n.language));
  const [selected, setSelected] = useState(sorted[0]?.color);
  const item = sorted.find(c => c.color === selected) ?? sorted[0];
  return (
    <section className="infl-settings">
      <h2>{t('inflation.stationSettings')}</h2>
      <form onSubmit={(e) => {
        e.preventDefault();
        void send({ type: 'settings', batchSize: Number(size), skipLength: Number(skip) }).then((ok) => {
          if (ok) close();
        });
      }}
      >
        <label>
          {t('inflation.batchSize')}
          <input required type="number" min="1" max="2147483647" value={size} onChange={e => setSize(e.target.value)} />
        </label>
        <div className="infl-presets">
          {[10, 15, 20].map(n => <button type="button" aria-pressed={Number(size) === n} key={n} onClick={() => setSize(String(n))}>{n}</button>)}
        </div>
        <label>
          {t('inflation.skipLength')}
          <input required type="number" min="1" max="2147483647" value={skip} onChange={e => setSkip(e.target.value)} />
        </label>
        <button disabled={disabled}>{t('common.save')}</button>
      </form>
      <h2>{t('inflation.contestStock')}</h2>
      <p>{t('inflation.stockHint')}</p>
      {item && (
        <>
          <label>
            {t('inflation.color')}
            <select value={item.color} onChange={e => setSelected(e.target.value)}>
              {sorted.map(c => (
                <option key={c.color} value={c.color}>
                  {label(c)}
                  {' '}
                  ·
                  {' '}
                  {c.stock}
                </option>
              ))}
            </select>
          </label>
          <StockEditor key={`${item.color}/${item.stock}`} item={item} send={send} disabled={disabled} />
        </>
      )}
    </section>
  );
}
