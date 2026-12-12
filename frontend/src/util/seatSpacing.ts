import type { Seat } from '../types';

function minGap(values: number[]) {
  const sorted = Array.from(new Set(values)).sort((a, b) => a - b);
  return sorted.length > 1 ? Math.min(...sorted.slice(1).map((v, i) => v - sorted[i])) : undefined;
}

export function seatSpacing(seats: Seat[]) {
  const xs = seats.map(s => s.x);
  const ys = seats.map(s => s.y);
  const dx = minGap(xs) ?? minGap(ys) ?? 1;
  const dy = minGap(ys) ?? dx;
  return { xs, ys, dx, dy };
}
