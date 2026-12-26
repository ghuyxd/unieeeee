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
import vn.edu.unieee.ai_advisor.internal.bitmask.BitmaskConflictChecker;
import vn.edu.unieee.ai_advisor.internal.bitmask.SchedulePlanner;
import vn.edu.unieee.ai_advisor.internal.bitmask.SchedulePlanner.MissingCourse;
import vn.edu.unieee.ai_advisor.internal.bitmask.SchedulePlanner.Plan;
import vn.edu.unieee.ai_advisor.internal.bitmask.Session;
import vn.edu.unieee.ai_advisor.internal.tools.AdvisorReadOnlyTools;
import vn.edu.unieee.catalog.CatalogFacade;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.catalog.dto.CurriculumCourseResponse;
import vn.edu.unieee.registration.dto.EnrollmentPolicyResponse;

/** Builds one conflict-free timetable from the student's request without a language model. */
@RequiredArgsConstructor
class ScheduleSuggester {

    private static final int DEFAULT_MAX_CREDITS = 20;
    private static final int MAX_LISTED_MISSING = 8;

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
            .filter(section -> required.isEmpty() || required.contains(section.courseCode().toUpperCase(Locale.ROOT)))
            .filter(section -> !namedOnly || named.contains(section.courseCode()))
            .filter(section -> !question.avoidedCourseCodes().contains(section.courseCode()))
            // Passed courses are only worth repeating when the student asks for them.
            .filter(section -> !"IMPROVE".equals(snapshot.actionFor(section.id()))
                || named.contains(section.courseCode()) || !required.isEmpty())
            .sorted(priority(snapshot))
            .toList();

        Set<Short> otherDays = new HashSet<>();
        for (short day = 1; day <= 7 && !question.preferredDays().isEmpty(); day++) {
            if (!question.preferredDays().contains(day)) {
                otherDays.add(day);
            }
        }
        Set<Session> otherSessions = question.preferredSessions().isEmpty()
            ? Set.of() : EnumSet.complementOf(EnumSet.copyOf(question.preferredSessions()));
        Plan plan = new SchedulePlanner(bitmaskConflictChecker).plan(
            candidates, snapshot.estimatedSeatsBySectionId(), snapshot.existingEnrolledSections(),
            section -> bitmaskConflictChecker.matchesPreferences(section.schedules(), avoidedDays, avoidedSessions),
            section -> bitmaskConflictChecker.matchesPreferences(section.schedules(), otherDays, otherSessions),
            section -> named.contains(section.courseCode()) ? 1000
                : "RETAKE".equals(snapshot.actionFor(section.id())) ? 1 : 0,
            limit
        );
        List<Long> picked = plan.sections().stream().map(CourseSectionDetailResponse::id).toList();
        return new ScheduleSuggestion(picked, describe(
            picked, plan.missing(), question, avoidedDays, avoidedSessions, requested, limit, snapshot, existingCredits
        ));
    }

    private Comparator<CourseSectionDetailResponse> priority(AdvisorContextSnapshot snapshot) {
        Map<UUID, Integer> curriculumOrder = new HashMap<>();
        for (CurriculumCourseResponse course : AdvisorReadOnlyTools.curriculumCourses(catalogFacade, snapshot.student())) {
            curriculumOrder.put(course.courseId(), course.recommendedSemester() + (course.mandatory() ? 0 : 100));
        }
        return Comparator
            .comparing((CourseSectionDetailResponse section) -> curriculumOrder.getOrDefault(section.courseId(), Integer.MAX_VALUE))
            .thenComparing(CourseSectionDetailResponse::id);
    }

    private String describe(
        List<Long> picked, List<MissingCourse> missing, AdvisorQuestion question, Set<Short> avoidedDays, Set<Session> avoidedSessions,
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

        // With a credit target the student did not ask for every course, so only named ones need an explanation.
        List<MissingCourse> unexplained = requested != null ? List.of() : missing.stream()
            .filter(course -> !question.courseCodes().contains(course.courseCode())).toList();
        if (!unexplained.isEmpty()) {
            text.append("\nMôn chưa xếp được:");
            unexplained.stream().limit(MAX_LISTED_MISSING).forEach(course -> text.append("\n• ").append(course.courseCode())
                .append(" ").append(course.courseName()).append(": ").append(course.reason()).append("."));
            if (unexplained.size() > MAX_LISTED_MISSING) {
                text.append("\n• và ").append(unexplained.size() - MAX_LISTED_MISSING).append(" môn khác.");
            }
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
