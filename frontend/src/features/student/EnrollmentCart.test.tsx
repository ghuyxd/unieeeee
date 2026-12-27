import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import StudentEnrollmentPage from '@/features/student/StudentEnrollmentPage';
import { TrialSchedule } from '@/features/student/components/TrialSchedule';
import { cartStorageKey, readCart, writeCart } from '@/features/student/enrollmentCart';
import { AuthProvider, SESSION_STORAGE_KEY } from '@/shared/auth/AuthContext';
import type { CourseSectionSummaryResponse } from '@/shared/lib/types';

const section = (id: number, code: string): CourseSectionSummaryResponse => ({
  id,
  termId: 'term-open',
  courseId: 'c-' + id,
  courseCode: code,
  courseName: 'Môn ' + code,
  credits: 3,
  lecturerId: 'lec-1',
  sectionCode: code + '-01',
  minCapacity: 10,
  maxCapacity: 50,
  enrolledCount: 0,
  availableSeats: 50,
  status: 'OPEN',
});

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

const problem = (status: number, errorCode: string) =>
  new Response(
    JSON.stringify({ type: 'urn:unieee:error:' + errorCode, title: 'Error', status, detail: errorCode, instance: '/x', errorCode }),
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );

const CART_KEY = cartStorageKey('sub-sv-1', 'term-open');

describe('Enrollment cart', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('persists the cart, registers sections in order and stops when told to', async () => {
    const user = userEvent.setup();
    const sections = [section(1, 'A'), section(2, 'B'), section(3, 'C'), section(4, 'D')];
    writeCart('k', [1, 2, 3, 4]);
    const onRegister = vi.fn(async (s: CourseSectionSummaryResponse) => {
      if (s.id === 2) return { message: 'Lớp đã hết chỗ.', stop: false };
      if (s.id === 3) return { message: 'Cổng đăng ký đang đóng.', stop: true };
      return null;
    });

    render(<TrialSchedule sections={sections} enrolledIds={[]} cartKey="k" canRegister onRegister={onRegister} />);

    await user.click(screen.getByRole('button', { name: 'Đăng ký tất cả (4 lớp)' }));
    const failed = await screen.findByRole('list', { name: 'Lớp trong giỏ chưa đăng ký được' });
    await waitFor(() => expect(within(failed).getByText(/Cổng đăng ký đang đóng/)).toBeInTheDocument());
    expect(within(failed).getByText(/Lớp đã hết chỗ/)).toBeInTheDocument();
    // Section 4 is never sent because section 3 asked to stop; nothing is retried.
    expect(onRegister.mock.calls.map(([s]) => s.id)).toEqual([1, 2, 3]);

    await user.click(screen.getByRole('button', { name: 'Bỏ D-01 khỏi lịch thử' }));
    expect(readCart('k')).toEqual([1, 2, 3]);
  });

  it('disables register-all while the gate is closed', () => {
    writeCart('k', [1]);
    render(<TrialSchedule sections={[section(1, 'A')]} enrolledIds={[]} cartKey="k" canRegister={false} onRegister={vi.fn()} />);
    expect(screen.getByRole('button', { name: 'Đăng ký tất cả (1 lớp)' })).toBeDisabled();
  });

  function renderPage(hotPath: 'ready' | 'term-not-loaded') {
    sessionStorage.setItem(SESSION_STORAGE_KEY, JSON.stringify({
      accessToken: 'student-jwt-token',
      refreshToken: null,
      idToken: null,
      expiresAtMs: Date.now() + 600_000,
      user: { subject: 'sub-sv-1', username: 'sv.demo01', email: 'sv@example.edu', roles: ['STUDENT'], studentId: 'stu-1', lecturerId: null },
    }));
    const registered: number[] = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/v1/students/me') {
        return json({
          id: 'stu-1', studentCode: '20240001', keycloakSub: 'sub-sv-1', fullName: 'Nguyễn Văn An', email: 'sv@example.edu',
          cohortCode: 'K2024', facultyCode: 'FIT', majorCode: 'SE', academicStatus: 'ACTIVE', tuitionDebt: 0, tuitionExempt: false,
          enrollmentBlocked: false, cumulativeGpa: 3.45, earnedCredits: 60, eligibleForRegistration: true,
        });
      }
      if (url === '/api/v1/academic/terms') {
        return json([{ id: 'term-open', code: '2026-1', name: 'Học kỳ 1', startDate: '2026-09-01', endDate: '2026-12-31', status: 'REGISTRATION_OPEN' }]);
      }
      if (url === '/api/v1/students/me/results') return json([]);
      if (url === '/api/v1/policies/terms/term-open/active') {
        return json({
          id: 'pol-1', termId: 'term-open', policyCode: 'POL-2026-1', name: 'Quy chế 2026', minCredits: 12, maxCredits: 24,
          gpaBonusThreshold: null, maxCreditsWithBonus: null, enforceCreditLimit: true, enforcePrerequisite: true,
          allowImprovePassedCourse: false, maxImproveAttempts: 0,
        });
      }
      if (url === '/api/v1/students/me/eligible-sections?termId=term-open') {
        return json([{ sectionId: 1, action: 'REGISTER' }, { sectionId: 2, action: 'REGISTER' }]);
      }
      if (url === '/api/v1/sections?termId=term-open') return json([section(1, 'A'), section(2, 'B')]);
      if (url === '/api/v1/students/me/timetable?termId=term-open') return json([]);
      if (url.startsWith('/api/v1/enrollments/seats') || url.startsWith('/api/v1/enrollments/me')) {
        if (hotPath === 'term-not-loaded') return problem(404, 'TERM_NOT_FOUND');
        return url.includes('/seats')
          ? json([{ sectionId: 1, availableSeats: 50, maxCapacity: 50, status: 'OPEN' }, { sectionId: 2, availableSeats: 50, maxCapacity: 50, status: 'OPEN' }])
          : json({ termId: 'term-open', studentId: 'stu-1', currentCredits: 0, items: [] });
      }
      if (url.startsWith('/api/v1/sse/')) {
        return new Response(new ReadableStream<Uint8Array>(), { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
      }
      if (url.startsWith('/api/v1/sections/')) {
        return json({ ...section(Number(url.split('/').pop()), 'A'), scheduleBitmaskHex: '0'.repeat(768), cancelReason: null, schedules: [] });
      }
      if (url === '/api/v1/enrollments/register' && init?.method === 'POST') {
        const sectionId = (JSON.parse(String(init.body)) as { sectionId: number }).sectionId;
        registered.push(sectionId);
        if (sectionId === 2) return problem(409, 'SECTION_FULL');
        return json({
          eventId: 'ev-' + sectionId, termId: 'term-open', studentId: 'stu-1', sectionId, courseId: 'c-' + sectionId,
          action: 'REGISTER', status: 'RESERVED', availableSeats: 49, maxCapacity: 50, engineEpoch: 1, acceptedAt: '2026-09-01T08:05:00Z',
        }, 202);
      }
      return problem(404, 'RESOURCE_NOT_FOUND');
    });
    vi.stubGlobal('fetch', fetchMock);
    render(
      <MemoryRouter initialEntries={['/student?term=term-open']}>
        <AuthProvider>
          <StudentEnrollmentPage />
        </AuthProvider>
      </MemoryRouter>,
    );
    return registered;
  }

  it('StudentEnrollmentPage sends cart sections through the register API and keeps rejected ones in the cart', async () => {
    const user = userEvent.setup();
    writeCart(CART_KEY, [1, 2]);
    const registered = renderPage('ready');

    await user.click(await screen.findByRole('button', { name: 'Đăng ký tất cả (2 lớp)' }));

    const failed = await screen.findByRole('list', { name: 'Lớp trong giỏ chưa đăng ký được' });
    expect(within(failed).getByText('B-01')).toBeInTheDocument();
    expect(registered).toEqual([1, 2]);
    // A is reserved and leaves the cart; B stays for the student to decide.
    expect(await screen.findByRole('button', { name: 'Đăng ký tất cả (1 lớp)' })).toBeInTheDocument();
    const enrolled = screen.getByRole('region', { name: 'Danh sách lớp đang giữ chỗ và đã xác nhận' });
    expect(within(enrolled).getByText('A-01')).toBeInTheDocument();
  });

  it('StudentEnrollmentPage keeps sections and the cart usable when the engine has not loaded the term', async () => {
    writeCart(CART_KEY, [1]);
    renderPage('term-not-loaded');

    expect(await screen.findByText('Học kỳ này chưa được nạp vào cụm xử lý đăng ký.')).toBeInTheDocument();
    expect(screen.queryByText('TERM_NOT_FOUND')).not.toBeInTheDocument();
    expect(screen.queryByText('Đang mở cổng đăng ký')).not.toBeInTheDocument();
    expect(await screen.findByRole('button', { name: 'Đăng ký tất cả (1 lớp)' })).toBeDisabled();
  });
});
