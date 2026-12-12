import assert from 'node:assert/strict';
import test from 'node:test';
import { deliveryHalls, selectDelivered } from '../src/util/deliveryMap.ts';

const contest = {
  seats: [
    { hall: 'A', place: '10', x: 0, y: 0 },
    { hall: 'A', place: '11', x: 1, y: 0 },
    { hall: 'B', place: '10', x: 0, y: 0 },
  ],
  teams: [
    { id: 'a', hall: 'A', displayName: '10', fullName: 'First team' },
    { id: 'b', hall: 'B', displayName: '10', fullName: 'Second team' },
    { id: 'c', hall: 'A', displayName: '12', fullName: 'Third team' },
  ],
  problems: [
    { id: '1', alias: 'X', color: '#0000FFFF' },
    { id: '2', alias: 'Y', color: '#1f51c6' },
    { id: '3', alias: 'Z', color: null },
  ],
};
const palette = [{ hex: '#1f51c6', aliases: ['#0000ff'], ru: 'Синие', en: 'Blue' }];

function summary(items) {
  const delivered = selectDelivered({ balloons: { items } });
  return deliveryHalls(contest, delivered, palette, 'ru');
}

test('counts confirmed deliveries from any carrier, including FTS, grouped by physical color', () => {
  const [hall] = summary([
    { teamId: 'a', problemId: '1', takenBy: 'alice', isFTS: true, delivered: true },
    { teamId: 'a', problemId: '2', takenBy: 'bob', batchId: 'batch', delivered: true },
    { teamId: 'a', problemId: '3', takenBy: 'bob', delivered: false },
    { teamId: 'c', problemId: '3', takenBy: null, delivered: false },
  ]);
  assert.equal(hall.total, 2);
  assert.equal(hall.tables.get('10').total, 2);
  assert.deepEqual([...hall.tables.get('10').colors.values()], [
    { hex: '#1f51c6', label: 'Синие', problems: ['X', 'Y'] },
  ]);
  assert.equal(hall.tables.get('11').total, 0);
});

test('keeps duplicate table labels in separate halls and preserves uncolored and unmapped deliveries', () => {
  const [a, b] = summary([
    { teamId: 'b', problemId: '3', delivered: true },
    { teamId: 'c', problemId: '1', delivered: true },
  ]);
  assert.equal(a.tables.get('10').total, 0);
  assert.equal(a.tables.get('12').seat, undefined);
  assert.equal(a.tables.get('12').total, 1);
  assert.deepEqual(b.tables.get('10').colors.get(null).problems, ['Z']);
  assert.equal(b.total, 1);
  assert.equal(summary([])[1].total, 0);
});
