import { fireEvent, render, screen, within } from '@testing-library/react';
import { expect, it } from 'vitest';
import { WeeklyTimetableGrid, type TimetableEntry } from './WeeklyTimetableGrid';

const EARLY = '1'.repeat(12) + '0'.repeat(12);
const LATE = '0'.repeat(14) + '1'.repeat(10);

function entry(code: string, dayOfWeek: number, startPeriod: number, periodCount: number, weeksMask: string): TimetableEntry {
  return {
    id: code, courseCode: code, courseName: 'Môn ' + code, sectionCode: code + '-01',
    slots: [{ dayOfWeek, startPeriod, periodCount, weeksMask, roomCode: 'A1' }],
  };
}

it('lists each class once in a shared cell when classes meet at the same time in different weeks', () => {
  render(<WeeklyTimetableGrid entries={[
    entry('ML', 1, 1, 3, LATE), entry('PY', 1, 1, 3, EARLY),
    entry('LAB', 4, 1, 6, '0'.repeat(14) + '11' + '0'.repeat(8)), entry('OPS', 4, 1, 3, '0'.repeat(16) + '1'.repeat(8)),
    entry('DATA', 4, 4, 3, '0'.repeat(16) + '1'.repeat(8)),
  ]} />);
  for (const code of ['ML', 'PY', 'LAB', 'OPS', 'DATA']) expect(screen.getAllByText(code + '-01')).toHaveLength(1);

  const monday = screen.getByText('PY-01').closest('td')!;
  expect(monday).toHaveAttribute('rowspan', '3');
  expect(within(monday).getAllByText(/-01$/).map((node) => node.textContent)).toEqual(['PY-01', 'ML-01']);
  // The six-period lab bridges the two shorter classes, so all three share one cell.
  const thursday = screen.getByText('LAB-01').closest('td')!;
  expect(thursday).toHaveAttribute('rowspan', '6');
  expect(thursday).toContainElement(screen.getByText('DATA-01'));
  expect(screen.queryByText('Trùng lịch')).not.toBeInTheDocument();

  // Every row still covers all seven days: rows 2-3 lose Monday and Thursday, rows 4-6 lose Thursday.
  const cells = screen.getAllByRole('row').slice(1).map((row) => row.querySelectorAll('td').length);
  expect(cells).toEqual([8, 6, 6, 7, 7, 7, ...Array(10).fill(8)]);

  fireEvent.change(screen.getByLabelText('Lọc thời khóa biểu theo tuần học'), { target: { value: '20' } });
  expect(screen.queryByText('PY-01')).not.toBeInTheDocument();
  expect(screen.getByText('DATA-01').closest('td')).toHaveAttribute('rowspan', '3');
});

it('keeps separate cells for back-to-back classes and still flags a real clash', () => {
  render(<WeeklyTimetableGrid entries={[
    entry('A', 1, 1, 3, EARLY), entry('B', 1, 4, 3, EARLY), entry('C', 2, 1, 3, EARLY), entry('D', 2, 2, 3, EARLY),
  ]} />);
  expect(screen.getByText('A-01').closest('td')).not.toContainElement(screen.getByText('B-01'));
  expect(screen.getAllByText('Trùng lịch')).toHaveLength(2);
  expect(screen.getByText('C-01').closest('td')).toHaveAttribute('rowspan', '4');
});

it('tells an empty week apart from an empty timetable', () => {
  const { rerender } = render(<WeeklyTimetableGrid entries={[entry('A', 1, 1, 3, EARLY)]} selectedWeek={13} emptyMessage="Chọn một lớp" />);
  expect(screen.getByText('Tuần 13 không có buổi học nào.')).toBeInTheDocument();
  rerender(<WeeklyTimetableGrid entries={[]} selectedWeek={13} emptyMessage="Chọn một lớp" />);
  expect(screen.getByText('Chọn một lớp')).toBeInTheDocument();
});
