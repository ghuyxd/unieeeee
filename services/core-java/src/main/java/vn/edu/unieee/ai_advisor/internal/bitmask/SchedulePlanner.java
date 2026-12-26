package vn.edu.unieee.ai_advisor.internal.bitmask;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.catalog.dto.ScheduleSlotResponse;

/** Searches section combinations so that neither the student nor the language model has to. */
@RequiredArgsConstructor
public class SchedulePlanner {

    // ponytail: stops after this many steps and keeps the best found; a term with dozens of open courses may miss the optimum.
    private static final int MAX_STEPS = 200_000;
    private static final int NOT_PREFERRED = 10_000;

    private final BitmaskConflictChecker checker;

    /** @param missing courses that had an open section but are not in the plan, with the reason in Vietnamese */
    public record Plan(List<CourseSectionDetailResponse> sections, List<MissingCourse> missing) {
        public int credits() {
            return sections.stream().mapToInt(CourseSectionDetailResponse::credits).sum();
        }
    }

    public record MissingCourse(String courseCode, String courseName, int credits, String reason) {
    }

    /**
     * Picks at most one section per course: highest weight first, then most credits, most courses, preferred sections,
     * and the order of {@code sections}.
     *
     * @param allowed sections that may be used at all
     * @param preferred sections to favour among equally good plans
     * @param weight importance of a course, 0 for ordinary ones
     * @param maxCredits limit for the whole term, enrolled classes included
     */
    public Plan plan(
        List<CourseSectionDetailResponse> sections,
        Map<Long, Integer> seats,
        List<CourseSectionDetailResponse> enrolled,
        Predicate<CourseSectionDetailResponse> allowed,
        Predicate<CourseSectionDetailResponse> preferred,
        ToIntFunction<CourseSectionDetailResponse> weight,
        int maxCredits
    ) {
        List<UUID> enrolledCourses = enrolled.stream().map(CourseSectionDetailResponse::courseId).toList();
        List<SectionBitmaskInput> busy = enrolled.stream().map(checker::toInput).toList();
        int enrolledCredits = enrolled.stream().mapToInt(CourseSectionDetailResponse::credits).sum();

        Map<UUID, List<CourseSectionDetailResponse>> byCourse = new LinkedHashMap<>();
        Map<UUID, List<Choice>> choices = new LinkedHashMap<>();
        for (int order = 0; order < sections.size(); order++) {
            CourseSectionDetailResponse section = sections.get(order);
            if (enrolledCourses.contains(section.courseId())) {
                continue;
            }
            byCourse.computeIfAbsent(section.courseId(), id -> new ArrayList<>()).add(section);
            SectionBitmaskInput input = checker.toInput(section);
            if (hasSeat(section, seats) && allowed.test(section)
                && busy.stream().noneMatch(other -> other.bitmask().conflictsWith(input.bitmask()))) {
                choices.computeIfAbsent(section.courseId(), id -> new ArrayList<>()).add(new Choice(
                    section, input.bitmask(), weight.applyAsInt(section), order + (preferred.test(section) ? 0 : NOT_PREFERRED)));
            }
        }
        choices.values().forEach(options -> options.sort(Comparator.comparingInt(Choice::cost)));
        Search search = new Search(List.copyOf(choices.values()), maxCredits - enrolledCredits);
        search.visit(0, 0, 0, 0);

        List<CourseSectionDetailResponse> picked = search.best.stream()
            .sorted(Comparator.comparingInt(Choice::cost)).map(Choice::section).toList();
        int total = enrolledCredits + picked.stream().mapToInt(CourseSectionDetailResponse::credits).sum();
        List<MissingCourse> missing = byCourse.values().stream()
            .filter(options -> picked.stream().noneMatch(p -> p.courseId().equals(options.getFirst().courseId())))
            .map(options -> {
                CourseSectionDetailResponse course = options.getFirst();
                return new MissingCourse(course.courseCode(), course.courseName(), course.credits(),
                    reason(options, seats, allowed, total + course.credits() > maxCredits ? maxCredits : null));
            })
            .toList();
        return new Plan(picked, missing);
    }

    private static String reason(
        List<CourseSectionDetailResponse> options, Map<Long, Integer> seats,
        Predicate<CourseSectionDetailResponse> allowed, Integer exceededLimit
    ) {
        List<CourseSectionDetailResponse> withSeats = options.stream().filter(section -> hasSeat(section, seats)).toList();
        if (withSeats.isEmpty()) {
            return "các lớp đã hết chỗ";
        }
        if (withSeats.stream().noneMatch(allowed)) {
            return "không có lớp hợp ngày, buổi yêu cầu; chỉ có " + withSeats.stream()
                .map(section -> section.sectionCode() + " (" + describeTimes(section.schedules()) + ")")
                .collect(Collectors.joining(", "));
        }
        return exceededLimit == null ? "trùng lịch với các lớp đã chọn hoặc đã đăng ký"
            : "vượt giới hạn " + exceededLimit + " tín chỉ";
    }

    private static boolean hasSeat(CourseSectionDetailResponse section, Map<Long, Integer> seats) {
        return seats.getOrDefault(section.id(), section.availableSeats()) > 0;
    }

    /** "Thứ 3, Thứ 5 tiết 1-3; Thứ 6 tiết 1-6". */
    public static String describeTimes(Collection<ScheduleSlotResponse> slots) {
        Map<String, List<String>> days = new LinkedHashMap<>();
        (slots == null ? List.<ScheduleSlotResponse>of() : slots).stream()
            .sorted(Comparator.comparing(ScheduleSlotResponse::dayOfWeek).thenComparing(ScheduleSlotResponse::startPeriod))
            .forEach(slot -> {
                List<String> sameTime = days.computeIfAbsent(
                    "tiết " + slot.startPeriod() + "-" + (slot.startPeriod() + slot.periodCount() - 1), key -> new ArrayList<>());
                if (!sameTime.contains(dayLabel(slot.dayOfWeek()))) {
                    sameTime.add(dayLabel(slot.dayOfWeek()));
                }
            });
        return days.entrySet().stream().map(e -> String.join(", ", e.getValue()) + " " + e.getKey())
            .collect(Collectors.joining("; "));
    }

    public static String dayLabel(int day) {
        return day == 7 ? "Chủ nhật" : "Thứ " + (day + 1);
    }

    private record Choice(CourseSectionDetailResponse section, ScheduleBitmaskValue time, int weight, int cost) {
    }

    /** Depth-first search over courses that skips branches unable to beat the best plan so far. */
    private static final class Search {
        private final List<List<Choice>> courses;
        private final int maxCredits;
        private final int[] weightLeft;
        private final int[] creditsLeft;
        private final List<Choice> current = new ArrayList<>();
        private List<Choice> best = List.of();
        private int bestWeight;
        private int bestCredits;
        private int bestCost;
        private int steps;

        Search(List<List<Choice>> courses, int maxCredits) {
            this.courses = courses;
            this.maxCredits = maxCredits;
            weightLeft = new int[courses.size() + 1];
            creditsLeft = new int[courses.size() + 1];
            for (int i = courses.size() - 1; i >= 0; i--) {
                weightLeft[i] = weightLeft[i + 1] + courses.get(i).stream().mapToInt(Choice::weight).max().orElse(0);
                creditsLeft[i] = creditsLeft[i + 1] + courses.get(i).getFirst().section().credits();
            }
        }

        void visit(int index, int weight, int credits, int cost) {
            if (beatsBest(weight, credits, current.size(), cost)) {
                best = List.copyOf(current);
                bestWeight = weight;
                bestCredits = credits;
                bestCost = cost;
            }
            if (index == courses.size() || ++steps > MAX_STEPS
                || !beatsBest(weight + weightLeft[index], Math.min(maxCredits, credits + creditsLeft[index]),
                    current.size() + courses.size() - index, cost)) {
                return;
            }
            for (Choice choice : courses.get(index)) {
                int next = credits + choice.section().credits();
                if (next <= maxCredits && current.stream().noneMatch(other -> other.time().conflictsWith(choice.time()))) {
                    current.add(choice);
                    visit(index + 1, weight + choice.weight(), next, cost + choice.cost());
                    current.removeLast();
                }
            }
            visit(index + 1, weight, credits, cost);
        }

        private boolean beatsBest(int weight, int credits, int size, int cost) {
            if (weight != bestWeight) {
                return weight > bestWeight;
            }
            if (credits != bestCredits) {
                return credits > bestCredits;
            }
            return size != best.size() ? size > best.size() : cost < bestCost;
        }
    }
}
