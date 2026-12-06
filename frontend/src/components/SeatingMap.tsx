import { useTranslation } from 'react-i18next';
import { Seat } from '../types';

interface Props {
  seats: Seat[]
  stops: { place: string, number: number, colors: string[] }[]
  focus: string | null
}

function minGap(values: number[]) {
  const sorted = Array.from(new Set(values)).sort((a, b) => a - b);
  return sorted.length > 1 ? Math.min(...sorted.slice(1).map((v, i) => v - sorted[i])) : undefined;
}

export default function SeatingMap({ seats, stops, focus }: Props) {
  const { t } = useTranslation();
  if (!seats.length) return null;
  const xs = seats.map(s => s.x);
  const ys = seats.map(s => s.y);
  const dx = minGap(xs) ?? minGap(ys) ?? 1;
  const dy = minGap(ys) ?? dx;
  const w = dx * 0.92;
  const h = Math.min(dy * 0.90, dx * 0.85);
  const left = Math.min(...xs) - dx;
  const top = -Math.max(...ys) - dy;
  const width = Math.max(...xs) + dx - left;
  const height = -Math.min(...ys) + dy - top;
  const selected = seats.find(s => s.place === focus);
  const viewWidth = selected ? Math.min(7 * dx, width) : width;
  const viewHeight = selected ? Math.min(5 * dy, height) : height;
  const viewLeft = selected ? Math.min(left + width - viewWidth, Math.max(left, selected.x - viewWidth / 2)) : left;
  const viewTop = selected ? Math.min(top + height - viewHeight, Math.max(top, -selected.y - viewHeight / 2)) : top;
  const markers = new Map(stops.map(stop => [stop.place, stop]));
  const route = stops.flatMap((stop) => {
    const seat = seats.find(s => s.place === stop.place);
    return seat ? [{ ...seat, number: stop.number }] : [];
  });
  return (
    <svg className="seating-map" viewBox={[viewLeft, viewTop, viewWidth, viewHeight].join(' ')} role="img" aria-label={t('batch.map')}>
      {seats.map((seat) => {
        const swatches = markers.get(seat.place)?.colors ?? [];
        const active = swatches.length > 0;
        return (
          <g key={seat.place} transform={`translate(${seat.x} ${-seat.y})`}>
            <rect
              x={-w / 2}
              y={-h / 2}
              width={w}
              height={h}
              rx={Math.min(w, h) * 0.15}
              fill={active ? '#126552' : '#fff'}
              stroke={active ? '#126552' : '#bfcfc8'}
              strokeWidth={Math.min(w, h) * 0.045}
            />
            <text
              textAnchor="middle"
              dominantBaseline="central"
              fontSize={Math.min(w / (seat.place.length * 0.68), h * 0.65)}
              fontWeight={active ? 750 : 500}
              fill={active ? '#fff' : '#51675f'}
            >
              {seat.place}
            </text>
            {swatches.map((color, i) => (
              <rect
                key={i}
                fill={color}
                x={w * (i / swatches.length - 0.5)}
                y={h * 0.30}
                width={w / swatches.length}
                height={h * 0.18}
              />
            ))}
          </g>
        );
      })}
      {route.length > 1 && (
        <polyline
          points={route.map(s => `${s.x - w * 0.38},${-s.y - h * 0.4}`).join(' ')}
          fill="none"
          stroke="#cc7627"
          strokeDasharray={`${w * 0.1} ${w * 0.09}`}
          strokeWidth={w * 0.055}
        />
      )}
      {route.map(seat => (
        <g key={seat.place} transform={`translate(${seat.x - w * 0.38} ${-seat.y - h * 0.4})`}>
          <circle r={h * 0.29} fill="#924514" />
          <text textAnchor="middle" dominantBaseline="central" fontSize={h * 0.36} fontWeight="bold" fill="#fff">{seat.number}</text>
        </g>
      ))}
    </svg>
  );
}
