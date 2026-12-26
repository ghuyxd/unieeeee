package vn.edu.unieee.ai_advisor.internal.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import vn.edu.unieee.ai_advisor.dto.AiAdvisorChatRequest;
import vn.edu.unieee.ai_advisor.internal.bitmask.BitmaskCheckResult;
import vn.edu.unieee.ai_advisor.internal.bitmask.BitmaskConflictChecker;
import vn.edu.unieee.ai_advisor.internal.bitmask.SectionBitmaskInput;
import vn.edu.unieee.ai_advisor.internal.service.AdvisorQuestion.Session;
import vn.edu.unieee.ai_advisor.internal.tools.AdvisorReadOnlyTools;
import vn.edu.unieee.catalog.CatalogFacade;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.catalog.dto.CurriculumCourseResponse;
import vn.edu.unieee.registration.dto.EnrollmentPolicyResponse;

/** Builds one conflict-free timetable from the student's request without a language model. */
@RequiredArgsConstructor
class ScheduleSuggester {

    private static final int DEFAULT_MAX_CREDITS = 20;

    private final BitmaskConflictChecker bitmaskConflictChecker;
    private final CatalogFacade catalogFacade;

    record ScheduleSuggestion(List<Long> sectionIds, String summary) {
    }

    ScheduleSuggestion suggest(AiAdvisorChatRequest request, AdvisorQuestion question, AdvisorContextSnapshot snapshot) {
        Set<Short> avoidedDays = new TreeSet<>(question.avoidedDays());
        if (request.avoidDaysOfWeek() != null) {
            avoidedDays.addAll(request.avoidDaysOfWeek());
        }
        Set<Session> avoidedSessions = EnumSet.noneOf(Session.class);
        avoidedSessions.addAll(question.avoidedSessions());
        if (Boolean.TRUE.equals(request.avoidMorningPeriods())) {
            avoidedSessions.add(Session.MORNING);
        }
        if (Boolean.TRUE.equals(request.avoidEveningPeriods())) {
            avoidedSessions.add(Session.EVENING);
        }

        int existingCredits = snapshot.enrolledCredits();
        EnrollmentPolicyResponse policy = snapshot.activePolicy();
        int policyMax = policy != null && policy.enforceCreditLimit()
            ? AdvisorReadOnlyTools.resolveEffectiveMaxCredits(policy, snapshot.student().cumulativeGpa())
            : 0;
        Integer requested = question.targetCredits() == null ? request.targetCredits()
            : Integer.valueOf(question.targetCredits() + (question.additionalCredits() ? existingCredits : 0));
        int limit = requested == null ? (policyMax > 0 ? policy.maxCredits() : DEFAULT_MAX_CREDITS)
            : policyMax > 0 ? Math.min(requested, policyMax) : requested;

        Set<String> required = upperCase(request.preferredCourseCodes());
        Set<String> named = question.courseCodes();
        // "Xếp CS301 và CS204" means only those courses; with a credit target the rest is filled in.
        boolean namedOnly = !named.isEmpty() && requested == null;
        List<CourseSectionDetailResponse> candidates = snapshot.openSectionsById().values().stream()
            .filter(section -> snapshot.estimatedSeatsBySectionId().getOrDefault(section.id(), section.availableSeats()) > 0)
            .filter(section -> required.isEmpty() || required.contains(section.courseCode().toUpperCase(Locale.ROOT)))
            .filter(section -> !namedOnly || named.contains(section.courseCode()))
            .filter(section -> !question.avoidedCourseCodes().contains(section.courseCode()))
            // Passed courses are only worth repeating when the student asks for them.
            .filter(section -> !"IMPROVE".equals(snapshot.actionFor(section.id()))
                || named.contains(section.courseCode()) || !required.isEmpty())
            .filter(section -> fits(section, avoidedDays, avoidedSessions))
            .sorted(priority(question, snapshot))
            .toList();

        List<Long> picked = pickWithoutConflicts(candidates, snapshot.existingEnrolledSections(), limit);
        return new ScheduleSuggestion(picked, describe(
            picked, question, avoidedDays, avoidedSessions, requested, limit, snapshot, existingCredits
        ));
    }

    private Comparator<CourseSectionDetailResponse> priority(AdvisorQuestion question, AdvisorContextSnapshot snapshot) {
        Map<UUID, Integer> curriculumOrder = new HashMap<>();
        for (CurriculumCourseResponse course : AdvisorReadOnlyTools.curriculumCourses(catalogFacade, snapshot.student())) {
            curriculumOrder.put(course.courseId(), course.recommendedSemester() + (course.mandatory() ? 0 : 100));
        }
        Set<Short> otherDays = new HashSet<>();
        for (short day = 1; day <= 7 && !question.preferredDays().isEmpty(); day++) {
            if (!question.preferredDays().contains(day)) {
                otherDays.add(day);
            }
        }
        Set<Session> otherSessions = question.preferredSessions().isEmpty()
            ? Set.of() : EnumSet.complementOf(EnumSet.copyOf(question.preferredSessions()));
        return Comparator
            .comparing((CourseSectionDetailResponse section) -> !question.courseCodes().contains(section.courseCode()))
            .thenComparing(section -> !fits(section, otherDays, otherSessions))
            .thenComparing(section -> !"RETAKE".equals(snapshot.actionFor(section.id())))
            .thenComparing(section -> curriculumOrder.getOrDefault(section.courseId(), Integer.MAX_VALUE))
            .thenComparing(CourseSectionDetailResponse::id);
    }

    private boolean fits(CourseSectionDetailResponse section, Set<Short> avoidedDays, Set<Session> avoidedSessions) {
        return bitmaskConflictChecker.matchesPreferences(
            section.schedules(),
            avoidedDays,
            avoidedSessions.contains(Session.MORNING),
            avoidedSessions.contains(Session.EVENING)
        ) && !(avoidedSessions.contains(Session.AFTERNOON) && isInAfternoon(section));
    }

    private static boolean isInAfternoon(CourseSectionDetailResponse section) {
        return section.schedules() != null && section.schedules().stream().anyMatch(slot ->
            slot.startPeriod() < BitmaskConflictChecker.EVENING_MIN_PERIOD
                && slot.startPeriod() + slot.periodCount() - 1 > BitmaskConflictChecker.MORNING_MAX_PERIOD);
    }

    private List<Long> pickWithoutConflicts(
        List<CourseSectionDetailResponse> candidates,
        List<CourseSectionDetailResponse> existingEnrolled,
        int maxCredits
    ) {
        List<SectionBitmaskInput> existing = existingEnrolled.stream().map(bitmaskConflictChecker::toInput).toList();
        List<SectionBitmaskInput> chosen = new ArrayList<>();
        for (CourseSectionDetailResponse candidate : candidates) {
            List<SectionBitmaskInput> attempt = new ArrayList<>(chosen);
            attempt.add(bitmaskConflictChecker.toInput(candidate));
            BitmaskCheckResult check = bitmaskConflictChecker.checkCombination(attempt, existing);
            if (check.conflictFree() && check.totalCredits() <= maxCredits) {
                chosen = attempt;
            }
        }
        return chosen.stream().map(SectionBitmaskInput::sectionId).toList();
    }

    private String describe(
        List<Long> picked, AdvisorQuestion question, Set<Short> avoidedDays, Set<Session> avoidedSessions,
        Integer requested, int limit, AdvisorContextSnapshot snapshot, int existingCredits
    ) {
        List<CourseSectionDetailResponse> sections = picked.stream().map(snapshot.openSectionsById()::get).toList();
        StringBuilder text = new StringBuilder();
        if (!sections.isEmpty()) {
            int added = sections.stream().mapToInt(CourseSectionDetailResponse::credits).sum();
            text.append("Mình xếp được ").append(sections.size()).append(" lớp, ").append(added).append(" tín chỉ: ")
                .append(sections.stream().map(CourseSectionDetailResponse::sectionCode).collect(Collectors.joining(", ")))
                .append(".");
            if (existingCredits > 0) {
                text.append(" Cộng ").append(existingCredits).append(" tín chỉ đã đăng ký, cả kỳ là ")
                    .append(existingCredits + added).append(" tín chỉ.");
            }
        } else if (existingCredits >= limit) {
            text.append("Bạn đã đăng ký ").append(existingCredits).append(" tín chỉ, đủ mức ").append(limit)
                .append(" tín chỉ nên mình không xếp thêm. Nếu muốn học thêm, hãy ghi “thêm 6 tín chỉ”.");
        } else {
            text.append("Mình không tìm được lớp nào phù hợp trong các lớp bạn được đăng ký. "
                + "Bạn thử bớt điều kiện về ngày, buổi hoặc môn học nhé.");
        }

        List<String> criteria = new ArrayList<>();
        if (requested != null) {
            criteria.add("cả kỳ tối đa " + limit + " tín chỉ" + (limit < requested ? " theo quy chế" : ""));
        }
        Set<String> avoided = new LinkedHashSet<>();
        avoidedSessions.forEach(session -> avoided.add(session.label));
        avoidedDays.forEach(day -> avoided.add(dayLabel(day)));
        avoided.addAll(question.avoidedCourseCodes());
        if (!avoided.isEmpty()) {
            criteria.add("tránh " + String.join(", ", avoided));
        }
        Set<String> preferred = new LinkedHashSet<>(question.courseCodes());
        question.preferredSessions().forEach(session -> preferred.add(session.label));
        question.preferredDays().forEach(day -> preferred.add(dayLabel(day)));
        if (!preferred.isEmpty()) {
            criteria.add("ưu tiên " + String.join(", ", preferred));
        }
        if (!criteria.isEmpty()) {
            text.append("\nYêu cầu mình hiểu: ").append(String.join("; ", criteria)).append(".");
        }

        Set<String> pickedCodes = sections.stream().map(CourseSectionDetailResponse::courseCode).collect(Collectors.toSet());
        if (!pickedCodes.containsAll(question.courseCodes())) {
            catalogFacade.listCourses().stream()
                .filter(course -> question.courseCodes().contains(course.code()) && !pickedCodes.contains(course.code()))
                .forEach(course -> {
                    boolean registrable = snapshot.openSectionsById().values().stream()
                        .anyMatch(section -> course.id().equals(section.courseId()));
                    text.append("\n").append(course.code()).append(": ").append(registrable && !snapshot.isEnrolled(course.id())
                        ? "các lớp đang mở bị trùng lịch, hết chỗ hoặc không hợp yêu cầu."
                        : AcademicFactsWriter.availability(course.id(), snapshot));
                });
        }
        return text.toString();
    }

    private static String dayLabel(short day) {
        return day == 7 ? "Chủ nhật" : "thứ " + (day + 1);
    }

    private static Set<String> upperCase(Collection<String> codes) {
        return codes == null ? Set.of() : codes.stream()
            .filter(code -> code != null && !code.isBlank())
            .map(code -> code.trim().toUpperCase(Locale.ROOT))
            .collect(Collectors.toSet());
    }
}
