import { displayDate, termCalendar, type TermDates } from '@/shared/lib/termCalendar';
import { useMemo, useState } from 'react';
import {
  getDayLabelVi,
  weekRanges,
  isSlotActiveInWeek,
  SCHEDULE_DAYS_PER_WEEK,
  SCHEDULE_PERIODS_PER_DAY,
  SCHEDULE_WEEKS,
  type ScheduleSlotLike,
} from '@/shared/lib/scheduleBitmask';

export interface TimetableEntry {
  id: string;
  courseCode: string;
  courseName: string;
  sectionCode: string;
  status?: string;
  lecturerDisplayName?: string | null;
  slots: readonly ScheduleSlotLike[];
}

export interface WeeklyTimetableGridProps {
  entries: readonly TimetableEntry[];
  term?: TermDates | null;
  selectedWeek?: number | 'ALL';
  onWeekChange?: (week: number | 'ALL') => void;
  title?: string;
  emptyMessage?: string;
}

interface PlacedSlot {
  entry: TimetableEntry;
  slot: ScheduleSlotLike;
  conflict: boolean;
}

/** One table cell: classes whose periods touch, each listed once even when they meet in different weeks. */
interface Block {
  start: number;
  end: number;
  items: PlacedSlot[];
}

const DAYS = Array.from({ length: SCHEDULE_DAYS_PER_WEEK }, (_, idx) => idx + 1);
const PERIODS = Array.from({ length: SCHEDULE_PERIODS_PER_DAY }, (_, idx) => idx + 1);
const WEEKS = Array.from({ length: SCHEDULE_WEEKS }, (_, idx) => idx + 1);

function slotActiveForFilter(weeksMask: string, weekFilter: number | 'ALL'): boolean {
  if (weekFilter === 'ALL') {
    return weeksMask.includes('1');
  }
  return isSlotActiveInWeek(weeksMask, weekFilter);
}

function slotsOverlapForFilter(
  a: ScheduleSlotLike,
  b: ScheduleSlotLike,
  weekFilter: number | 'ALL',
): boolean {
  if (a.dayOfWeek !== b.dayOfWeek) {
    return false;
  }
  const endA = a.startPeriod + a.periodCount - 1;
  const endB = b.startPeriod + b.periodCount - 1;
  if (a.startPeriod > endB || b.startPeriod > endA) {
    return false;
  }
  if (weekFilter !== 'ALL') {
    return isSlotActiveInWeek(a.weeksMask, weekFilter) && isSlotActiveInWeek(b.weeksMask, weekFilter);
  }
  for (let w = 1; w <= SCHEDULE_WEEKS; w += 1) {
    if (isSlotActiveInWeek(a.weeksMask, w) && isSlotActiveInWeek(b.weeksMask, w)) {
      return true;
    }
  }
  return false;
}

export function WeeklyTimetableGrid({
  entries,
  term,
  selectedWeek,
  onWeekChange,
  title = 'Ma trận thời khóa biểu theo tuần',
  emptyMessage = 'Chưa có lịch học nào phù hợp với tuần đang chọn.',
}: WeeklyTimetableGridProps) {
  const [internalWeek, setInternalWeek] = useState<number | 'ALL'>('ALL');
  const activeWeek = selectedWeek !== undefined ? selectedWeek : internalWeek;

  const calendar = term?.startDate && term.endDate ? termCalendar(term) : null;

  const handleWeekSelect = (raw: string) => {
    const next: number | 'ALL' = raw === 'ALL' ? 'ALL' : Number.parseInt(raw, 10);
    if (onWeekChange) {
      onWeekChange(next);
    } else {
      setInternalWeek(next);
    }
  };

  const { blocks, skipCells, hasAnySlot, conflictCount } = useMemo(() => {
    const activeItems: Array<{ entry: TimetableEntry; slot: ScheduleSlotLike }> = [];
    for (const entry of entries) {
      for (const slot of entry.slots) {
        if (slotActiveForFilter(slot.weeksMask, activeWeek)) {
          activeItems.push({ entry, slot });
        }
      }
    }

    const conflictFlags = activeItems.map((item, idx) =>
      activeItems.some(
        (other, otherIdx) =>
          idx !== otherIdx &&
          item.entry.id !== other.entry.id &&
          slotsOverlapForFilter(item.slot, other.slot, activeWeek),
      ),
    );

    const placed = activeItems
      .map((item, idx) => ({ ...item, conflict: conflictFlags[idx] }))
      .sort(({ slot: a }, { slot: b }) =>
        a.startPeriod - b.startPeriod || a.weeksMask.indexOf('1') - b.weeksMask.indexOf('1'));
    const blockMap = new Map<string, Block>();
    const skips = new Set<string>();
    for (const day of DAYS) {
      let block: Block | undefined;
      for (const item of placed) {
        const { dayOfWeek, startPeriod: start, periodCount } = item.slot;
        if (dayOfWeek !== day) continue;
        const end = start + periodCount - 1;
        if (block && start <= block.end) {
          block.items.push(item);
          block.end = Math.max(block.end, end);
        } else {
          block = { start, end, items: [item] };
          blockMap.set(`${day}-${start}`, block);
        }
        for (let period = block.start + 1; period <= block.end; period += 1) skips.add(`${day}-${period}`);
      }
    }

    const conflicts = conflictFlags.filter(Boolean).length;
    return {
      blocks: blockMap,
      skipCells: skips,
      hasAnySlot: activeItems.length > 0,
      conflictCount: conflicts,
    };
  }, [entries, activeWeek]);

  return (
    <div className="timetable-wrapper">
      <div className="timetable-controls">
        <div>
          <h2 style={{ margin: 0 }}>{title}</h2>
          <p className="page-subtitle">
            Chọn tuần để xem lịch học theo ngày và tiết.
          </p>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem', flexWrap: 'wrap' }}>
          {conflictCount > 0 ? (
            <span className="badge badge-danger">Phát hiện {conflictCount} khung giờ trùng tiết</span>
          ) : null}
          <label className="field-group" style={{ flexDirection: 'row', alignItems: 'center', gap: '0.5rem' }}>
            <span className="field-label">Lọc theo tuần:</span>
            <select
              className="select tabular-nums"
              value={String(activeWeek)}
              onChange={(e) => handleWeekSelect(e.target.value)}
              aria-label="Lọc thời khóa biểu theo tuần học"
            >
              <option value="ALL">Tất cả {SCHEDULE_WEEKS} tuần</option>
              {WEEKS.map((w) => (
                <option key={w} value={String(w)}>
                  Tuần {w}{calendar && ' · ' + displayDate(calendar.dateAt(w, 1)) + ' – ' + displayDate(calendar.dateAt(w, 7))}
                </option>
              ))}
            </select>
          </label>
        </div>
      </div>

      {!hasAnySlot ? (
        <div className="notice-banner text-muted">
          {activeWeek !== 'ALL' && entries.some((entry) => entry.slots.length > 0)
            ? `Tuần ${activeWeek} không có buổi học nào.`
            : emptyMessage}
        </div>
      ) : (
        <div className="timetable-scroll">
          <table className="timetable-grid">
            <thead>
              <tr>
                <th>Tiết</th>
                {DAYS.map((day) => (
                  <th key={day}>{getDayLabelVi(day)}
                    {calendar && activeWeek !== 'ALL' && <div>{displayDate(calendar.dateAt(activeWeek, day))}</div>}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {PERIODS.map((period) => (
                <tr key={period}>
                  <td className="timetable-period-cell tabular-nums">Tiết {period}</td>
                  {DAYS.map((day) => {
                    const key = `${day}-${period}`;
                    if (skipCells.has(key)) {
                      return null;
                    }
                    const block = blocks.get(key);
                    if (!block) {
                      return <td key={key} />;
                    }

                    return (
                      <td key={key} rowSpan={block.end - block.start + 1}>
                        <div style={{ display: 'flex', flexDirection: 'column', gap: '0.25rem', height: '100%' }}>
                          {block.items.map(({ entry, slot, conflict }, itemIdx) => {
                            const statusClass = conflict
                              ? 'slot-conflict'
                              : entry.status === 'RESERVED'
                                ? 'slot-reserved'
                                : '';
                            const endPeriod = slot.startPeriod + slot.periodCount - 1;
                            return (
                              <div
                                key={`${entry.id}-${slot.dayOfWeek}-${slot.startPeriod}-${slot.roomCode ?? ''}-${itemIdx}`}
                                className={`timetable-slot ${statusClass}`}
                              >
                                <span className="timetable-slot-code mono">
                                  {entry.sectionCode}
                                </span>
                                <span>{entry.courseName}</span>
                                {entry.lecturerDisplayName && <span>{entry.lecturerDisplayName}</span>}
                                <span className="timetable-slot-meta tabular-nums">
                                  Tiết {slot.startPeriod}–{endPeriod}
                                  {slot.roomCode ? `, phòng ${slot.roomCode}` : ''}
                                </span>
                                {activeWeek === 'ALL' && <span className="timetable-slot-meta">
                                  {calendar && slot.weeksMask.indexOf('1') === slot.weeksMask.lastIndexOf('1')
                                    ? displayDate(calendar.dateAt(slot.weeksMask.indexOf('1') + 1, slot.dayOfWeek))
                                    : 'Tuần ' + weekRanges(slot.weeksMask)}
                                </span>}
                                {conflict ? (
                                  <span className="badge badge-danger">Trùng lịch</span>
                                ) : entry.status === 'RESERVED' ? (
                                  <span className="badge badge-reserved">Đang giữ chỗ</span>
                                ) : null}
                              </div>
                            );
                          })}
                        </div>
                      </td>
                    );
                  })}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
