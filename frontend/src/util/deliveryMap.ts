import type { Balloon, Contest, PaletteColor, Seat } from '../types';
import type { RootState } from '../store/store';

interface DeliveryColor {
  hex: string | null
  label: string
  problems: string[]
}

export interface DeliveryTable {
  place: string
  seat?: Seat
  teams: string[]
  total: number
  colors: Map<string | null, DeliveryColor>
}

export interface DeliveryHall {
  hall: string | null
  tables: Map<string, DeliveryTable>
  total: number
}

export function selectDelivered(state: RootState) {
  return state.balloons.items.filter(balloon => balloon.delivered);
}

export function deliveryHalls(contest: Contest, delivered: Balloon[], palette: PaletteColor[], language: 'ru' | 'en') {
  const halls = new Map<string | null, DeliveryHall>();
  function getHall(hall: string | null) {
    if (!halls.has(hall)) halls.set(hall, { hall, tables: new Map(), total: 0 });
    return halls.get(hall)!;
  }
  function getTable(hall: DeliveryHall, place: string) {
    if (!hall.tables.has(place)) hall.tables.set(place, { place, teams: [], total: 0, colors: new Map() });
    return hall.tables.get(place)!;
  }

  for (const seat of contest.seats ?? []) {
    getTable(getHall(seat.hall), seat.place).seat = seat;
  }
  const teams = new Map(contest.teams.map(team => [team.id, team]));
  for (const team of contest.teams) {
    getTable(getHall(team.hall), team.displayName).teams.push(team.fullName);
  }

  // Contest colors may include an alpha channel. Stock and deliveries use physical RGB colors.
  const colors = new Map<string, PaletteColor>();
  for (const color of palette) {
    for (const hex of [color.hex, ...color.aliases]) colors.set(hex.slice(0, 7).toLowerCase(), color);
  }
  const problems = new Map(contest.problems.map(problem => [problem.id, problem]));
  for (const balloon of delivered) {
    const team = teams.get(balloon.teamId);
    const hall = getHall(team?.hall ?? null);
    const table = getTable(hall, team?.displayName ?? balloon.teamId);
    const problem = problems.get(balloon.problemId);
    const rgb = problem?.color?.slice(0, 7).toLowerCase();
    const color = rgb ? colors.get(rgb) : undefined;
    const hex = color?.hex ?? rgb ?? null;
    const label = color?.[language] ?? rgb ?? '';
    if (!table.colors.has(hex)) table.colors.set(hex, { hex, label, problems: [] });
    table.colors.get(hex)!.problems.push(problem?.alias ?? balloon.problemId);
    table.total++;
    hall.total++;
  }
  return [...halls.values()];
}
