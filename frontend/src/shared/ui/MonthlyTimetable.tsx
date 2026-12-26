import { useState } from 'react';
import { ChevronLeft, ChevronRight } from 'lucide-react';
import { getDayLabelVi } from '@/shared/lib/scheduleBitmask';
import { displayDate, shiftDate, termCalendar, weekday, type TermDates } from '@/shared/lib/termCalendar';
import type { TimetableEntry } from './WeeklyTimetableGrid';

interface Props {
  entries: readonly TimetableEntry[];
  term: TermDates;
  title: string;
}

const DAYS = [1, 2, 3, 4, 5, 6, 7];

/** Read-only month calendar: every date lists the classes that really meet on it. */
export function MonthlyTimetable({ entries, term, title }: Props) {
  const calendar = termCalendar(term);
  const lessonsOn = (date: string) => {
    if (date < calendar.start || date > calendar.end) return [];
    const week = calendar.weekIndex(date);
    return entries
      .flatMap((entry) => entry.slots
        .filter((slot) => slot.dayOfWeek === weekday(date) && slot.weeksMask[week] === '1')
        .map((slot) => ({ entry, slot })))
      .sort((a, b) => a.slot.startPeriod - b.slot.startPeriod);
  };
  const months = [...new Set(calendar.dates.map((date) => date.slice(0, 7)))];
  const [chosen, setChosen] = useState<string>();
  const month = chosen ?? calendar.dates.find((date) => lessonsOn(date).length)?.slice(0, 7) ?? months[0];
  const index = months.indexOf(month);

  const first = month + '-01';
  const weeks: string[][] = [];
  for (let monday = shiftDate(first, 1 - weekday(first)); monday.slice(0, 7) <= month; monday = shiftDate(monday, 7)) {
    weeks.push(DAYS.map((day) => shiftDate(monday, day - 1)));
  }
  const total = calendar.dates.filter((date) => date.startsWith(month))
    .reduce((count, date) => count + lessonsOn(date).length, 0);

  return (
    <div className="timetable-wrapper">
      <div className="timetable-controls">
        <div>
          <h2 style={{ margin: 0 }}>{title}</h2>
          <p className="page-subtitle" aria-live="polite">
            {total ? `Tháng này có ${total} buổi học.` : 'Tháng này không có buổi học.'}
          </p>
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
          <button type="button" className="btn btn-sm" aria-label="Tháng trước" disabled={index <= 0}
            onClick={() => setChosen(months[index - 1])}><ChevronLeft size={16} aria-hidden /></button>
          <select className="select tabular-nums" aria-label="Chọn tháng" value={month}
            onChange={(event) => setChosen(event.target.value)}>
            {months.map((value) => (
              <option key={value} value={value}>Tháng {Number(value.slice(5))}/{value.slice(0, 4)}</option>
            ))}
          </select>
          <button type="button" className="btn btn-sm" aria-label="Tháng sau" disabled={index >= months.length - 1}
            onClick={() => setChosen(months[index + 1])}><ChevronRight size={16} aria-hidden /></button>
        </div>
      </div>
      <div className="timetable-scroll">
        <table className="timetable-grid timetable-month">
          <thead>
            <tr>{DAYS.map((day) => <th key={day} scope="col">{getDayLabelVi(day)}</th>)}</tr>
          </thead>
          <tbody>
            {weeks.map((week) => (
              <tr key={week[0]}>
                {week.map((date) => {
                  if (!date.startsWith(month)) return <td key={date} className="timetable-month-off" />;
                  const inTerm = date >= calendar.start && date <= calendar.end;
                  return (
                    <td key={date} className={inTerm ? undefined : 'timetable-month-off'}>
                      <time dateTime={date} aria-label={displayDate(date)}>{Number(date.slice(-2))}</time>
                      {lessonsOn(date).map(({ entry, slot }) => (
                        <div key={`${entry.id}-${slot.startPeriod}-${slot.roomCode ?? ''}`} className="timetable-slot">
                          <span className="timetable-slot-code tabular-nums">
                            Tiết {slot.startPeriod}–{slot.startPeriod + slot.periodCount - 1}
                          </span>
                          <span>{entry.courseName}</span>
                          <span className="timetable-slot-meta">
                            {entry.sectionCode}{slot.roomCode ? ` · ${slot.roomCode}` : ''}
                          </span>
                        </div>
                      ))}
                    </td>
                  );
                })}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}
