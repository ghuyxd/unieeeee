-- KMA semesters span up to 24 calendar weeks including the Tet and exam breaks.
-- Existing schedules keep their weeks; the four new weeks are empty.
ALTER TABLE catalog.section_schedules DROP CONSTRAINT chk_section_schedules_weeks;
ALTER TABLE catalog.section_schedules
    ALTER COLUMN weeks_mask TYPE VARCHAR(24) USING weeks_mask || '0000';
ALTER TABLE catalog.section_schedules ADD CONSTRAINT chk_section_schedules_weeks
    CHECK (weeks_mask ~ '^[01]{24}$' AND weeks_mask LIKE '%1%');

-- 32 hex characters per week.
ALTER TABLE catalog.course_sections
    ALTER COLUMN schedule_bitmask_hex TYPE VARCHAR(768) USING schedule_bitmask_hex || repeat('0', 4 * 32);

CREATE OR REPLACE FUNCTION catalog.schedule_collision(candidate bigint) RETURNS text
LANGUAGE sql STABLE AS $$
    SELECT other.section_code
    FROM catalog.course_sections s
    JOIN catalog.section_schedules a ON a.section_id = s.id
    JOIN catalog.course_sections other ON other.term_id = s.term_id AND other.id <> s.id
    JOIN catalog.section_schedules b ON b.section_id = other.id AND a.day_of_week = b.day_of_week
    WHERE s.id = candidate AND other.deleted_at IS NULL
      AND other.status <> 'CANCELLED' AND s.status <> 'CANCELLED'
      AND (upper(trim(a.room_code)) = upper(trim(b.room_code)) OR s.lecturer_id = other.lecturer_id)
      AND a.start_period < b.start_period + b.period_count
      AND b.start_period < a.start_period + a.period_count
      AND (a.weeks_mask::bit(24) & b.weeks_mask::bit(24)) <> 0::bit(24)
    LIMIT 1
$$;
