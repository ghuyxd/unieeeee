-- Control group: the same registration decided and stored inside one PostgreSQL transaction.
-- A cheap unlocked read rejects full sections first, as a careful implementation would.
CREATE SEQUENCE bench_student;

CREATE FUNCTION bench_write(p_student uuid, s catalog.course_sections) RETURNS void LANGUAGE sql AS $$
    INSERT INTO registration.enrollments (id, term_id, student_id, section_id, course_id, action_type, status)
    VALUES (gen_random_uuid(), s.term_id, p_student, s.id, s.course_id, 'REGISTER', 'CONFIRMED');
    INSERT INTO registration.enrollment_events (event_id, term_id, student_id, section_id, event_type, status)
    VALUES (gen_random_uuid(), s.term_id, p_student, s.id, 'REGISTER', 'CONFIRMED');
$$;

CREATE FUNCTION bench_allowed(p_student uuid, s catalog.course_sections) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT 1 FROM registration.enrollments e
        JOIN catalog.section_schedules a ON a.section_id = e.section_id
        JOIN catalog.section_schedules b ON b.section_id = s.id
        WHERE e.student_id = p_student AND e.term_id = s.term_id AND e.status = 'CONFIRMED'
          AND (e.course_id = s.course_id OR (a.day_of_week = b.day_of_week
            AND a.start_period < b.start_period + b.period_count AND b.start_period < a.start_period + a.period_count
            AND (a.weeks_mask::bit(24) & b.weeks_mask::bit(24)) <> 0::bit(24))))
$$;

CREATE FUNCTION bench_student_id(n bigint) RETURNS uuid LANGUAGE sql IMMUTABLE AS $$
    SELECT ('20000000-0000-4000-8000-' || lpad(to_hex(n), 12, '0'))::uuid
$$;

-- Variant A: SELECT ... FOR UPDATE, check, write.
CREATE FUNCTION bench_for_update(n bigint, p_section bigint) RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE s catalog.course_sections; student uuid := bench_student_id(n);
BEGIN
    IF (SELECT enrolled_count >= max_capacity FROM catalog.course_sections WHERE id = p_section) THEN RETURN false; END IF;
    SELECT * INTO s FROM catalog.course_sections WHERE id = p_section FOR UPDATE;
    IF s.enrolled_count >= s.max_capacity OR NOT bench_allowed(student, s) THEN RETURN false; END IF;
    PERFORM bench_write(student, s);
    UPDATE catalog.course_sections SET enrolled_count = enrolled_count + 1 WHERE id = p_section;
    RETURN true;
END $$;

-- Variant B: check and write first, take the row lock last with a conditional UPDATE.
CREATE FUNCTION bench_conditional(n bigint, p_section bigint) RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE s catalog.course_sections; student uuid := bench_student_id(n);
BEGIN
    SELECT * INTO s FROM catalog.course_sections WHERE id = p_section;
    IF s.enrolled_count >= s.max_capacity OR NOT bench_allowed(student, s) THEN RETURN false; END IF;
    BEGIN
        PERFORM bench_write(student, s);
        UPDATE catalog.course_sections SET enrolled_count = enrolled_count + 1
        WHERE id = p_section AND enrolled_count < max_capacity;
        IF NOT FOUND THEN RAISE EXCEPTION 'full' USING ERRCODE = 'UE001'; END IF;
    EXCEPTION WHEN SQLSTATE 'UE001' THEN RETURN false;
    END;
    RETURN true;
END $$;
