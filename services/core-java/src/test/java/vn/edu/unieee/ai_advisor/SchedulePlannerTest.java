package vn.edu.unieee.ai_advisor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import vn.edu.unieee.ai_advisor.internal.bitmask.BitmaskConflictChecker;
import vn.edu.unieee.ai_advisor.internal.bitmask.ScheduleBitmaskValue;
import vn.edu.unieee.ai_advisor.internal.bitmask.SchedulePlanner;
import vn.edu.unieee.ai_advisor.internal.bitmask.SchedulePlanner.Plan;
import vn.edu.unieee.ai_advisor.internal.bitmask.Session;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.catalog.dto.ScheduleSlotResponse;

/** Uses the shape of a real KMA term: 7 courses, 15 sections, half of the courses in each part of the term. */
class SchedulePlannerTest {

    private static final UUID TERM = UUID.randomUUID();
    private static final String EARLY = "1".repeat(12) + "0".repeat(12);
    private static final String LATE = "0".repeat(14) + "1".repeat(10);

    private final BitmaskConflictChecker checker = new BitmaskConflictChecker();
    private final SchedulePlanner planner = new SchedulePlanner(checker);
    private final List<CourseSectionDetailResponse> sections = new ArrayList<>();

    private void realTerm() {
        add("PYTHON", 3, EARLY, "1:1-3 3:1-3 5:1-3", "1:7-9 3:7-9 5:7-9");
        add("PROJECT", 3, EARLY, "1:4-6 3:4-6 5:4-6", "1:10-12 3:10-12 5:10-12");
        add("TESTING", 3, EARLY, "2:10-12 4:10-12 5:10-12", "2:7-9 4:7-9 5:7-9");
        add("ML", 3, LATE, "1:1-3 3:1-3 5:1-3", "1:7-9 3:7-9 5:7-9");
        add("DEVOPS", 2, LATE, "2:1-3 4:1-3", "2:7-9 4:7-9");
        add("DATA", 2, LATE, "2:4-6 4:4-6", "2:10-12 4:10-12");
        add("INTERN", 3, LATE, "1:4-6 3:4-6 5:4-6", "1:10-12 3:10-12 5:7-12", "3:1-6 5:1-6");
    }

    @Test
    void findsEveryCourseWhenThereIsNoRestriction() {
        realTerm();
        Plan plan = plan(section -> true, section -> true, 20);
        assertThat(plan.credits()).isEqualTo(19);
        assertThat(plan.missing()).isEmpty();
        assertThat(checker.checkCombination(plan.sections().stream().map(checker::toInput).toList(), List.of()).conflictFree()).isTrue();
    }

    @Test
    void morningsOnlyKeepsSixCoursesAndExplainsTheSeventh() {
        realTerm();
        Plan plan = plan(this::morningOnly, section -> true, 20);
        assertThat(plan.credits()).isEqualTo(16);
        assertThat(plan.sections()).hasSize(6).allMatch(this::morningOnly);
        assertThat(plan.missing()).singleElement().satisfies(course -> {
            assertThat(course.courseCode()).isEqualTo("TESTING");
            assertThat(course.reason()).contains("không có lớp hợp", "TESTING-1 (Thứ 3, Thứ 5, Thứ 6 tiết 10-12)");
        });

        Plan all = plan(section -> true, this::morningOnly, 20);
        assertThat(all.missing()).isEmpty();
        assertThat(all.sections()).filteredOn(section -> !morningOnly(section))
            .extracting(CourseSectionDetailResponse::courseCode).containsExactly("TESTING");
    }

    @Test
    void doesNotLetAnEarlyChoiceBlockABetterCombination() {
        add("A", 2, EARLY, "1:1-6");
        add("B", 3, EARLY, "1:1-3");
        add("C", 3, EARLY, "1:4-6");
        Plan plan = plan(section -> true, section -> true, 20);
        assertThat(plan.sections()).extracting(CourseSectionDetailResponse::courseCode).containsExactly("B", "C");
        assertThat(plan.missing()).singleElement().extracting("reason").asString().contains("trùng lịch");
    }

    @Test
    void respectsSeatsAndTheCreditLimit() {
        realTerm();
        Plan plan = plan(section -> true, section -> true, 10);
        assertThat(plan.credits()).isEqualTo(10);
        assertThat(plan.missing()).isNotEmpty().allMatch(course -> course.reason().contains("vượt giới hạn 10 tín chỉ"));

        Plan full = planner.plan(sections, Map.of(1L, 0, 2L, 0), List.of(), s -> true, s -> true, s -> 0, 20);
        assertThat(full.missing()).singleElement().extracting("reason").isEqualTo("các lớp đã hết chỗ");
    }

    @Test
    void staysFastWithManyOpenCourses() {
        for (int i = 0; i < 40; i++) {
            add("C" + i, 2 + i % 3, i % 2 == 0 ? EARLY : LATE,
                (i % 5 + 1) + ":1-3", ((i + 1) % 5 + 1) + ":4-6", ((i + 2) % 5 + 1) + ":7-9");
        }
        long start = System.nanoTime();
        assertThat(plan(section -> true, this::morningOnly, 20).credits()).isEqualTo(20);
        assertThat(System.nanoTime() - start).isLessThan(5_000_000_000L);
    }

    private Plan plan(Predicate<CourseSectionDetailResponse> allowed, Predicate<CourseSectionDetailResponse> preferred, int limit) {
        return planner.plan(sections, Map.of(), List.of(), allowed, preferred, section -> 0, limit);
    }

    private boolean morningOnly(CourseSectionDetailResponse section) {
        return checker.matchesPreferences(section.schedules(), List.of(), Set.of(Session.AFTERNOON, Session.EVENING));
    }

    /** Each option is one section, written as "day:first-last" with Monday as day 1. */
    private void add(String code, int credits, String weeks, String... options) {
        UUID course = UUID.randomUUID();
        for (int i = 0; i < options.length; i++) {
            List<ScheduleSlotResponse> slots = new ArrayList<>();
            for (String slot : options[i].split(" ")) {
                String[] parts = slot.split("[:-]");
                short first = Short.parseShort(parts[1]);
                slots.add(new ScheduleSlotResponse(UUID.randomUUID(), Short.parseShort(parts[0]), first,
                    (short) (Short.parseShort(parts[2]) - first + 1), weeks, "R"));
            }
            sections.add(new CourseSectionDetailResponse(sections.size() + 1L, TERM, course, code, code, credits, null,
                code + "-" + (i + 1), 0, 60, 0, 60, ScheduleBitmaskValue.fromSlots(slots).toHex(), "OPEN", null, slots));
        }
    }
}
