import { useState } from 'react';
import type { AcademicTermResponse, CourseSectionSummaryResponse as Section } from '@/shared/lib/types';
import { slotsConflict } from '@/shared/lib/scheduleBitmask';
import { WeeklyTimetableGrid } from '@/shared/ui/WeeklyTimetableGrid';
import { readCart, writeCart } from '../enrollmentCart';
import '@/features/teaching/teaching.css';

/** `stop` ends the batch: the gate closed or the student hit the rate limit. */
export interface CartFailure {
  message: string;
  stop: boolean;
}

interface Props {
  sections: Section[];
  term?: AcademicTermResponse | null;
  enrolledIds: number[];
  cartKey: string;
  canRegister: boolean;
  onRegister: (section: Section) => Promise<CartFailure | null>;
}

export function TrialSchedule({ sections, enrolledIds, term, cartKey, canRegister, onRegister }: Props) {
  const [ids, setIdsState] = useState(() => readCart(cartKey));
  const [startsOpen] = useState(ids.length > 0);
  const [search, setSearch] = useState('');
  const [sending, setSending] = useState(false);
  const [failures, setFailures] = useState<Record<number, string>>({});
  const setIds = (next: number[]) => {
    setIdsState(next);
    writeCart(cartKey, next);
  };
  const fixed = sections.filter(s => enrolledIds.includes(s.id));
  const trial = sections.filter(s => !enrolledIds.includes(s.id) && ids.includes(s.id) && s.status === 'OPEN');
  const chosen = [...fixed, ...trial];
  const candidates = sections.filter(s => s.status === 'OPEN' && s.schedules?.length &&
    !chosen.some(c => c.courseId === s.courseId) &&
    [s.courseName, s.courseCode, s.sectionCode, s.lecturerDisplayName].join(' ').toLowerCase().includes(search.toLowerCase().trim()));
  const entries = chosen.map(s => ({ ...s, id: String(s.id), slots: s.schedules ?? [] }));

  // One request per section, in order, same as clicking each row. A rejected section is never retried.
  const registerAll = async () => {
    setSending(true);
    const next: Record<number, string> = {};
    for (const section of trial) {
      const failure = await onRegister(section);
      if (failure) next[section.id] = failure.message;
      setFailures({ ...next });
      if (failure?.stop) break;
    }
    setSending(false);
  };

  return <details className="ledger-panel" open={startsOpen}>
    <summary style={{ cursor: 'pointer', fontWeight: 600 }}>
      Xếp lịch thử và giỏ đăng ký · {chosen.reduce((n, s) => n + s.credits, 0)} tín chỉ
      {trial.length ? ' · ' + trial.length + ' lớp chờ đăng ký' : ''}
    </summary>
    <div className="teaching-panel">
      <p className="page-subtitle">
        Lịch thử gồm lớp đã đăng ký và lớp trong giỏ. Đưa lớp vào giỏ không giữ chỗ. Giỏ được lưu trên trình duyệt này theo từng học kỳ.
      </p>
      <div className="teaching-controls">
        <input type="search" className="input" placeholder="Tìm môn, lớp hoặc giảng viên" aria-label="Tìm lớp để xếp lịch thử"
          value={search} onChange={event => setSearch(event.target.value)} />
        <select aria-label="Thêm lớp vào lịch thử" className="select" value=""
          onChange={e => { setIds([...ids, Number(e.target.value)]); setSearch(''); }}>
          <option value="" disabled>{candidates.length ? 'Chọn lớp để thêm vào lịch thử' : 'Không có lớp phù hợp'}</option>
          {candidates.map(s => {
            const busy = chosen.find(c => slotsConflict(c.schedules ?? [], s.schedules ?? []));
            return <option key={s.id} value={s.id}>
              {s.sectionCode} · {s.courseName} · {s.lecturerDisplayName ?? 'Chưa phân công'}{busy ? ' · Trùng ' + busy.sectionCode : ''}
            </option>;
          })}
        </select>
      </div>
      <div className="teaching-controls">
        {trial.map(s => <button key={s.id} className="btn btn-sm" type="button" disabled={sending}
          aria-label={'Bỏ ' + s.sectionCode + ' khỏi lịch thử'} onClick={() => setIds(ids.filter(id => id !== s.id))}>
          {s.sectionCode} ×
        </button>)}
      </div>
      {trial.length > 0 ? <div className="teaching-controls">
        <button type="button" className="btn btn-primary" disabled={!canRegister || sending} onClick={() => void registerAll()}>
          {sending ? 'Đang gửi...' : 'Đăng ký tất cả (' + trial.length + ' lớp)'}
        </button>
        <span className="text-muted">
          {canRegister ? 'Mỗi lớp là một yêu cầu riêng; lớp nào hết chỗ hoặc vi phạm quy chế sẽ ở lại giỏ.' : 'Nút này bật khi cổng đăng ký mở.'}
        </span>
      </div> : null}
      {trial.some(s => failures[s.id]) ? <ul className="inline-list" aria-label="Lớp trong giỏ chưa đăng ký được">
        {trial.filter(s => failures[s.id]).map(s => <li key={s.id}><span className="mono">{s.sectionCode}</span>: {failures[s.id]}</li>)}
      </ul> : null}
      <WeeklyTimetableGrid term={term} entries={entries} title="Lịch học dự kiến" emptyMessage="Chọn một lớp để bắt đầu xếp lịch." />
    </div>
  </details>;
}
