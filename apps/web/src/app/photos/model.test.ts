import { describe, expect, it } from 'vitest';
import type { DriveItem } from '../drive/api';
import { formatDuration, groupByMonthDay, shotCount } from './model';

function item(id: string, taken: string | null, modified: string, mime = 'image/jpeg'): DriveItem {
  return {
    id,
    parent_id: null,
    kind: 'file',
    name: `${id}.jpg`,
    size: 1024,
    mime,
    starred: false,
    modified_at: modified,
    created_at: modified,
    trashed_at: null,
    shared: false,
    preview: 'ready',
    large: false,
    light: 'none',
    width: 1600,
    height: 1200,
    duration_ms: null,
    taken_at: taken,
  };
}

describe('photos model', () => {
  it('groups items by month and day using taken_at before modified_at', () => {
    const now = new Date('2026-12-30T12:00:00Z');
    const groups = groupByMonthDay(
      [
        item('a', '2026-12-30T09:00:00Z', '2026-12-01T00:00:00Z'),
        item('b', null, '2026-12-29T18:00:00Z'),
        item('c', '2026-12-29T10:00:00Z', '2026-12-30T00:00:00Z'),
        item('d', '2025-07-14T15:00:00Z', '2026-12-01T00:00:00Z'),
      ],
      now,
    );
    expect(groups).toHaveLength(2);
    expect(groups[0]!.label).toBe('Декабрь');
    expect(groups[0]!.days.map((d) => [d.label, d.items.map((x) => x.id)])).toEqual([
      ['Сегодня', ['a']],
      ['Вчера', ['b', 'c']],
    ]);
    expect(groups[1]!.label).toBe('Июль 2025');
    expect(groups[1]!.days[0]!.label).toBe('14 июля 2025');
  });

  it('formats video duration cleanly', () => {
    expect(formatDuration(null)).toBeNull();
    expect(formatDuration(5_000)).toBe('0:05');
    expect(formatDuration(125_000)).toBe('2:05');
    expect(formatDuration(3_723_000)).toBe('1:02:03');
  });

  it('formats Russian shot counts', () => {
    expect(shotCount(0)).toBe('0 снимков');
    expect(shotCount(1)).toBe('1 снимок');
    expect(shotCount(3)).toBe('3 снимка');
    expect(shotCount(11)).toBe('11 снимков');
    expect(shotCount(21)).toBe('21 снимок');
  });
});
