import { fireEvent, render, screen, within } from '@testing-library/react';
import { expect, it } from 'vitest';
import { MonthlyTimetable } from './MonthlyTimetable';

const term = { startDate: '2027-01-11', endDate: '2027-06-25' };
// Weeks 1-3 and 7-12: the class pauses for Tết between 1 and 21 February.
const weeksMask = '111000111111' + '0'.repeat(12);

it('shows classes on their real dates and moves between the months of the term', () => {
  render(<MonthlyTimetable term={term} title="Xem thử" entries={[
    { id: '2', courseCode: 'PM', courseName: 'Quản trị dự án', sectionCode: 'PM-01',
      slots: [{ dayOfWeek: 1, startPeriod: 4, periodCount: 3, weeksMask, roomCode: 'A2' }] },
    { id: '1', courseCode: 'PY', courseName: 'Lập trình Python', sectionCode: 'PY-01',
      slots: [{ dayOfWeek: 1, startPeriod: 1, periodCount: 3, weeksMask, roomCode: 'A1' }] },
  ]} />);
  const day = (label: string) => within(screen.getByLabelText(label).closest('td')!);

  expect(screen.getByLabelText('Chọn tháng')).toHaveValue('2027-01');
  expect(screen.getByText('Tháng này có 6 buổi học.')).toBeInTheDocument();
  expect(day('11/01/2027').getAllByText(/^Tiết/).map((node) => node.textContent)).toEqual(['Tiết 1–3', 'Tiết 4–6']);
  expect(day('11/01/2027').getByText('PY-01 · A1')).toBeInTheDocument();
  expect(day('12/01/2027').queryByText(/^Tiết/)).toBeNull();
  expect(screen.getByRole('button', { name: 'Tháng trước' })).toBeDisabled();

  fireEvent.click(screen.getByRole('button', { name: 'Tháng sau' }));
  expect(day('15/02/2027').queryByText(/^Tiết/)).toBeNull();
  expect(day('22/02/2027').getAllByText(/^Tiết/)).toHaveLength(2);

  fireEvent.change(screen.getByLabelText('Chọn tháng'), { target: { value: '2027-06' } });
  expect(screen.getByText('Tháng này không có buổi học.')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Tháng sau' })).toBeDisabled();
});
