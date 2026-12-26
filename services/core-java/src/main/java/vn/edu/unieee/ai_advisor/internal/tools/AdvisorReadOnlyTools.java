package vn.edu.unieee.ai_advisor.internal.tools;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import vn.edu.unieee.account.AccountFacade;
import vn.edu.unieee.account.dto.StudentCourseResultResponse;
import vn.edu.unieee.account.dto.StudentProfileResponse;
import vn.edu.unieee.ai_advisor.internal.bitmask.BitmaskCheckResult;
import vn.edu.unieee.ai_advisor.internal.bitmask.BitmaskConflictChecker;
import vn.edu.unieee.ai_advisor.internal.bitmask.ScheduleConflictDetail;
import vn.edu.unieee.ai_advisor.internal.bitmask.SchedulePlanner;
import vn.edu.unieee.ai_advisor.internal.bitmask.SectionBitmaskInput;
import vn.edu.unieee.ai_advisor.internal.bitmask.Session;
import vn.edu.unieee.ai_advisor.internal.cache.SectionSeatCacheReader;
import vn.edu.unieee.ai_advisor.internal.guardrail.AiAdvisorToolContext;
import vn.edu.unieee.ai_advisor.internal.guardrail.ScheduleSuggestionPostValidator;
import vn.edu.unieee.catalog.CatalogFacade;
import vn.edu.unieee.catalog.dto.CoursePrerequisiteResponse;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.catalog.dto.CourseSectionSummaryResponse;
import vn.edu.unieee.catalog.dto.CurriculumCourseResponse;
import vn.edu.unieee.catalog.dto.MajorResponse;
import vn.edu.unieee.catalog.dto.ScheduleSlotResponse;
import vn.edu.unieee.common.exception.UnieeeBusinessException;
import vn.edu.unieee.registration.RegistrationFacade;
import vn.edu.unieee.registration.dto.EnrollmentPolicyResponse;
import vn.edu.unieee.registration.dto.EnrollmentResponse;
import vn.edu.unieee.registration.dto.MyRegistrationEligibilityResponse;

/**
 * Whitelisted read-only tools exposed to Spring AI ChatClient.
 * Student identity is always resolved from AiAdvisorToolContext (bound from JWT), never from LLM arguments.
 */
@Component
@RequiredArgsConstructor
public class AdvisorReadOnlyTools {

    private static final int MAX_SECTION_SEARCH_RESULTS = 30;
    private static final int MAX_CREDITS_WITHOUT_POLICY = 20;

    private final AccountFacade accountFacade;
    private final CatalogFacade catalogFacade;
    private final RegistrationFacade registrationFacade;
    private final BitmaskConflictChecker bitmaskConflictChecker;
    private final SectionSeatCacheReader sectionSeatCacheReader;

    @Tool(
        name = "getMyAcademicSummary",
        description = "Read-only lookup of the authenticated student's curriculum progress, completed courses, GPA, earned credits, general eligibility, and the remaining curriculum courses with their prerequisites."
    )
    public AcademicSummaryToolResult getMyAcademicSummary(ToolContext toolContext) {
        AiAdvisorToolContext ctx = AiAdvisorToolContext.from(toolContext);
        StudentProfileResponse student = accountFacade.getStudent(ctx.studentId());
        List<StudentCourseResultResponse> results = accountFacade.listStudentCourseResults(ctx.studentId());

        Set<UUID> passedCourseIds = new LinkedHashSet<>();
        Set<String> passedCodes = new LinkedHashSet<>();
        Set<String> failedCodes = new LinkedHashSet<>();
        for (StudentCourseResultResponse result : results) {
            if (result.passed()) {
                passedCourseIds.add(result.courseId());
                passedCodes.add(result.courseCode());
            } else {
                failedCodes.add(result.courseCode());
            }
        }
        failedCodes.removeAll(passedCodes);

        List<CurriculumCourseSummary> remainingCurriculum = resolveRemainingCurriculum(student, passedCourseIds);
        boolean tuitionCleared = !student.enrollmentBlocked()
            && (student.tuitionExempt() || student.tuitionDebt() == null
            || student.tuitionDebt().compareTo(BigDecimal.ZERO) <= 0);

        return new AcademicSummaryToolResult(
            student.majorCode(),
            student.cohortCode(),
            student.academicStatus(),
            student.cumulativeGpa(),
            student.earnedCredits(),
            student.eligibleForRegistration(),
            tuitionCleared,
            List.copyOf(passedCodes),
            List.copyOf(failedCodes),
            remainingCurriculum
        );
    }

    @Tool(
        name = "getTermPolicySummary",
        description = "Read-only lookup of the active academic term policy including credit bounds, prerequisite rules, and retake or improvement rules."
    )
    public TermPolicyToolResult getTermPolicySummary(
        @ToolParam(description = "Academic term UUID; leave blank to inspect the requested term") String termId,
        ToolContext toolContext
    ) {
        AiAdvisorToolContext ctx = AiAdvisorToolContext.from(toolContext);
        UUID resolvedTermId = resolveTermId(termId, ctx.termId());
        try {
            EnrollmentPolicyResponse policy = registrationFacade.getActiveEnrollmentPolicy(resolvedTermId);
            return new TermPolicyToolResult(
                resolvedTermId,
                true,
                policy.policyCode(),
                policy.name(),
                policy.minCredits(),
                policy.maxCredits(),
                policy.gpaBonusThreshold(),
                policy.maxCreditsWithBonus(),
                policy.enforceCreditLimit(),
                policy.enforcePrerequisite(),
                policy.minPassingGrade(),
                policy.allowConcurrentForRetake(),
                policy.allowImprovePassedCourse(),
                policy.strictNoOverlap(),
                "Active policy loaded"
            );
        } catch (UnieeeBusinessException ex) {
            if (ex.getHttpStatus() == HttpStatus.NOT_FOUND) {
                return new TermPolicyToolResult(
                    resolvedTermId,
                    false,
                    null,
                    null,
                    0,
                    0,
                    null,
                    null,
                    false,
                    true,
                    null,
                    false,
                    false,
                    true,
                    "No active enrollment policy is configured for this term yet"
                );
            }
            throw ex;
        }
    }

    @Tool(
        name = "searchOpenCourseSections",
        description = "Read-only search of open course sections available to this student in a term, with schedule slots and estimated available seats. Courses the student cannot take yet are listed separately."
    )
    public OpenSectionsToolResult searchOpenCourseSections(
        @ToolParam(description = "Academic term UUID") String termId,
        @ToolParam(description = "Optional list of course codes to filter, e.g. ['CS101', 'MATH201']") List<String> courseCodes,
        ToolContext toolContext
    ) {
        AiAdvisorToolContext ctx = AiAdvisorToolContext.from(toolContext);
        UUID resolvedTermId = resolveTermId(termId, ctx.termId());

        Set<String> requestedCodes = new LinkedHashSet<>();
        if (courseCodes != null) {
            for (String code : courseCodes) {
                if (code != null && !code.isBlank()) {
                    requestedCodes.add(code.trim().toUpperCase(Locale.ROOT));
                }
            }
        }

        MyRegistrationEligibilityResponse eligibility = registrationFacade.getMyRegistrationEligibility(resolvedTermId);
        Set<Long> registrableIds = eligibility.registrableSectionIds();
        Set<Long> accessibleIds = eligibility.sections().stream()
            .map(MyRegistrationEligibilityResponse.Section::sectionId)
            .collect(Collectors.toSet());
        List<CourseSectionSummaryResponse> matching = catalogFacade.listSectionsByTerm(resolvedTermId).stream()
            .filter(sec -> "OPEN".equalsIgnoreCase(sec.status()) && accessibleIds.contains(sec.id()))
            .filter(sec -> requestedCodes.isEmpty()
                || (sec.courseCode() != null && requestedCodes.contains(sec.courseCode().toUpperCase(Locale.ROOT))))
            .toList();
        List<Long> matchingIds = matching.stream()
            .map(CourseSectionSummaryResponse::id)
            .filter(registrableIds::contains)
            .limit(MAX_SECTION_SEARCH_RESULTS)
            .toList();
        List<String> missingPrerequisites = matching.stream()
            .filter(sec -> !registrableIds.contains(sec.id()))
            .map(CourseSectionSummaryResponse::courseCode)
            .distinct()
            .toList();

        if (matchingIds.isEmpty()) {
            return new OpenSectionsToolResult(
                resolvedTermId,
                List.of(),
                missingPrerequisites,
                ScheduleSuggestionPostValidator.SEAT_AVAILABILITY_DISCLAIMER
            );
        }

        List<CourseSectionDetailResponse> details = catalogFacade.getSectionDetailsByIds(matchingIds);
        Map<Long, Integer> cachedSeats = sectionSeatCacheReader.readEstimatedAvailableSeats(matchingIds);
        List<OpenSectionToolItem> items = details.stream()
            .map(detail -> new OpenSectionToolItem(
                detail.id(),
                detail.sectionCode(),
                detail.courseCode(),
                detail.courseName(),
                detail.credits(),
                detail.lecturerId(),
                cachedSeats.getOrDefault(detail.id(), detail.availableSeats()),
                detail.maxCapacity(),
                detail.schedules() == null ? List.of() : detail.schedules().stream().map(ClassMeeting::from).toList()
            ))
            .toList();

        return new OpenSectionsToolResult(
            resolvedTermId,
            items,
            missingPrerequisites,
            ScheduleSuggestionPostValidator.SEAT_AVAILABILITY_DISCLAIMER
        );
    }

    @Tool(
        name = "findBestSchedule",
        description = "Read-only search that tries every combination of open sections and returns the conflict-free timetable with the most credits, the courses left out with the reason, and a fuller timetable that ignores the preferences when one exists."
    )
    public BestScheduleToolResult findBestSchedule(
        @ToolParam(required = false, description = "Only use classes entirely inside these parts of the day: MORNING (periods 1-6), AFTERNOON (7-12), EVENING (13-16). Leave empty for any time.") List<String> onlySessions,
        @ToolParam(required = false, description = "Days without classes, e.g. ['Thứ 2', 'Thứ 7', 'Chủ nhật']. Leave empty for none.") List<String> avoidDays,
        @ToolParam(required = false, description = "Only these course codes. Leave empty for all open courses.") List<String> courseCodes,
        @ToolParam(required = false, description = "Credit limit for the whole term if the student gave one. Leave empty for the policy limit.") Integer maxCredits,
        ToolContext toolContext
    ) {
        AiAdvisorToolContext ctx = AiAdvisorToolContext.from(toolContext);
        UUID termId = ctx.termId();
        Set<String> codes = courseCodes == null ? Set.of() : courseCodes.stream()
            .filter(code -> code != null && !code.isBlank())
            .map(code -> code.trim().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());

        MyRegistrationEligibilityResponse eligibility = registrationFacade.getMyRegistrationEligibility(termId);
        Map<Long, String> actions = eligibility.sections().stream()
            .collect(Collectors.toMap(MyRegistrationEligibilityResponse.Section::sectionId,
                MyRegistrationEligibilityResponse.Section::action, (a, b) -> a));
        Set<Long> registrableIds = eligibility.registrableSectionIds();
        List<CourseSectionSummaryResponse> open = catalogFacade.listSectionsByTerm(termId).stream()
            .filter(sec -> "OPEN".equalsIgnoreCase(sec.status()) && actions.containsKey(sec.id()))
            .filter(sec -> codes.isEmpty() || codes.contains(sec.courseCode().toUpperCase(Locale.ROOT)))
            .toList();
        List<Long> ids = open.stream().map(CourseSectionSummaryResponse::id).filter(registrableIds::contains)
            // Passed courses are only worth repeating when the student asks for them.
            .filter(id -> !codes.isEmpty() || !"IMPROVE".equals(actions.get(id)))
            .toList();
        List<CourseSectionDetailResponse> sections = ids.isEmpty() ? List.of() : catalogFacade.getSectionDetailsByIds(ids);
        List<Long> enrolledIds = registrationFacade.getStudentTimetable(termId).stream().map(EnrollmentResponse::sectionId).toList();
        List<CourseSectionDetailResponse> enrolled = enrolledIds.isEmpty() ? List.of() : catalogFacade.getSectionDetailsByIds(enrolledIds);
        Map<Long, Integer> seats = sectionSeatCacheReader.readEstimatedAvailableSeats(ids);

        EnrollmentPolicyResponse policy = loadOptionalPolicy(termId);
        int limit = policy != null && policy.enforceCreditLimit()
            ? resolveEffectiveMaxCredits(policy, accountFacade.getStudent(ctx.studentId()).cumulativeGpa()) : MAX_CREDITS_WITHOUT_POLICY;
        if (maxCredits != null && maxCredits > 0) {
            limit = Math.min(limit, maxCredits);
        }

        Set<Session> avoidedSessions = avoidedSessions(onlySessions);
        Set<Short> avoidedDays = parseDays(avoidDays);
        Predicate<CourseSectionDetailResponse> fits = section ->
            bitmaskConflictChecker.matchesPreferences(section.schedules(), avoidedDays, avoidedSessions);
        ToIntFunction<CourseSectionDetailResponse> weight = section -> "RETAKE".equals(actions.get(section.id())) ? 1 : 0;
        SchedulePlanner planner = new SchedulePlanner(bitmaskConflictChecker);
        SchedulePlanner.Plan strict = planner.plan(sections, seats, enrolled, fits, fits, weight, limit);
        SchedulePlanner.Plan relaxed = planner.plan(sections, seats, enrolled, section -> true, fits, weight, limit);

        List<String> missingPrerequisites = open.stream().filter(sec -> !registrableIds.contains(sec.id()))
            .map(sec -> sec.courseCode() + " " + sec.courseName()).distinct().toList();
        return new BestScheduleToolResult(
            strict.sections().size() + strict.missing().size(),
            limit,
            enrolled.stream().map(section -> section.courseCode() + " " + section.courseName()).toList(),
            PlannedSchedule.from(strict, fits),
            relaxed.sections().size() > strict.sections().size() ? PlannedSchedule.from(relaxed, fits) : null,
            missingPrerequisites
        );
    }

    private static Set<Session> avoidedSessions(List<String> onlySessions) {
        Set<Session> wanted = EnumSet.noneOf(Session.class);
        for (String name : onlySessions == null ? List.<String>of() : onlySessions) {
            for (Session session : Session.values()) {
                if (name != null && (session.name().equalsIgnoreCase(name.trim()) || name.toLowerCase(Locale.ROOT)
                    .contains(session.label.substring("buổi ".length())))) {
                    wanted.add(session);
                }
            }
        }
        return wanted.isEmpty() ? Set.of() : EnumSet.complementOf(EnumSet.copyOf(wanted));
    }

    private static Set<Short> parseDays(List<String> names) {
        Set<Short> days = new LinkedHashSet<>();
        for (String name : names == null ? List.<String>of() : names) {
            for (short day = 1; day <= 7 && name != null; day++) {
                if (SchedulePlanner.dayLabel(day).equalsIgnoreCase(name.trim())) {
                    days.add(day);
                }
            }
        }
        return days;
    }

    @Tool(
        name = "validateScheduleCombination",
        description = "Deterministic read-only validation of candidate section IDs against the sections available to this student, bitmask timetable overlaps, existing confirmed classes, credit limits, and prerequisites."
    )
    public ScheduleValidationToolResult validateScheduleCombination(
        @ToolParam(description = "Academic term UUID") String termId,
        @ToolParam(description = "List of candidate numeric section IDs to check together") List<Long> sectionIds,
        ToolContext toolContext
    ) {
        AiAdvisorToolContext ctx = AiAdvisorToolContext.from(toolContext);
        UUID resolvedTermId = resolveTermId(termId, ctx.termId());

        if (sectionIds == null || sectionIds.isEmpty()) {
            return new ScheduleValidationToolResult(
                false,
                0,
                0,
                0,
                null,
                null,
                List.of(),
                List.of(),
                List.of(),
                "At least one sectionId is required for schedule validation"
            );
        }

        List<CourseSectionDetailResponse> fetchedDetails = catalogFacade.getSectionDetailsByIds(sectionIds);
        Map<Long, CourseSectionDetailResponse> fetchedById = fetchedDetails.stream()
            .collect(Collectors.toMap(CourseSectionDetailResponse::id, s -> s, (a, b) -> a));

        Set<Long> registrableIds = registrationFacade.getMyRegistrationEligibility(resolvedTermId).registrableSectionIds();
        List<Long> invalidSectionIds = new ArrayList<>();
        List<CourseSectionDetailResponse> validCandidateDetails = new ArrayList<>();
        for (Long id : sectionIds) {
            CourseSectionDetailResponse detail = id == null ? null : fetchedById.get(id);
            if (detail == null || !resolvedTermId.equals(detail.termId()) || !"OPEN".equalsIgnoreCase(detail.status())
                || !registrableIds.contains(id)) {
                if (id != null) {
                    invalidSectionIds.add(id);
                }
            } else {
                validCandidateDetails.add(detail);
            }
        }

        List<EnrollmentResponse> existingEnrollments = registrationFacade.getStudentTimetable(resolvedTermId);
        List<Long> existingSectionIds = existingEnrollments.stream().map(EnrollmentResponse::sectionId).toList();
        List<CourseSectionDetailResponse> existingDetails = existingSectionIds.isEmpty()
            ? List.of()
            : catalogFacade.getSectionDetailsByIds(existingSectionIds);

        List<SectionBitmaskInput> candidateInputs = validCandidateDetails.stream()
            .map(bitmaskConflictChecker::toInput)
            .toList();
        List<SectionBitmaskInput> existingInputs = existingDetails.stream()
            .map(bitmaskConflictChecker::toInput)
            .toList();

        BitmaskCheckResult bitmaskResult = bitmaskConflictChecker.checkCombination(candidateInputs, existingInputs);

        StudentProfileResponse student = accountFacade.getStudent(ctx.studentId());
        Set<UUID> passedCourseIds = accountFacade.listStudentCourseResults(ctx.studentId()).stream()
            .filter(StudentCourseResultResponse::passed)
            .map(StudentCourseResultResponse::courseId)
            .collect(Collectors.toSet());

        EnrollmentPolicyResponse policy = loadOptionalPolicy(resolvedTermId);
        List<String> missingPrerequisites = checkMissingPrerequisites(
            policy,
            validCandidateDetails,
            existingDetails,
            passedCourseIds
        );

        Integer minCredits = policy == null ? null : policy.minCredits();
        Integer maxCredits = policy == null ? null : resolveEffectiveMaxCredits(policy, student.cumulativeGpa());
        boolean creditWithinBounds = policy == null
            || !policy.enforceCreditLimit()
            || (bitmaskResult.totalCredits() >= minCredits && bitmaskResult.totalCredits() <= maxCredits);

        boolean valid = invalidSectionIds.isEmpty()
            && bitmaskResult.conflictFree()
            && missingPrerequisites.isEmpty()
            && creditWithinBounds;

        String summary = valid
            ? "Schedule combination is conflict-free and satisfies policy bounds (" + bitmaskResult.totalCredits() + " total credits)."
            : "Schedule combination failed deterministic validation.";

        return new ScheduleValidationToolResult(
            valid,
            bitmaskResult.candidateCredits(),
            bitmaskResult.existingCredits(),
            bitmaskResult.totalCredits(),
            minCredits,
            maxCredits,
            bitmaskResult.conflicts(),
            missingPrerequisites,
            invalidSectionIds,
            summary
        );
    }

    private List<CurriculumCourseSummary> resolveRemainingCurriculum(
        StudentProfileResponse student,
        Set<UUID> passedCourseIds
    ) {
        return curriculumCourses(catalogFacade, student).stream()
            .filter(c -> !passedCourseIds.contains(c.courseId()))
            .map(c -> new CurriculumCourseSummary(
                c.courseCode(),
                c.courseName(),
                c.credits(),
                c.recommendedSemester(),
                c.mandatory(),
                catalogFacade.listPrerequisites(c.courseId()).stream()
                    .map(p -> p.requiredCourseCode() + " (" + p.relationType()
                        + (p.minGrade() == null ? "" : ", min grade " + p.minGrade()) + ")")
                    .toList()
            ))
            .toList();
    }

    /** All courses in the student's curriculum, empty when the major or cohort has none. */
    public static List<CurriculumCourseResponse> curriculumCourses(CatalogFacade catalogFacade, StudentProfileResponse student) {
        if (student.majorCode() == null || student.cohortCode() == null) {
            return List.of();
        }
        MajorResponse major = catalogFacade.listMajors().stream()
            .filter(m -> student.majorCode().equalsIgnoreCase(m.code()))
            .findFirst()
            .orElse(null);
        if (major == null) {
            return List.of();
        }
        try {
            return catalogFacade.getCurriculumByMajorAndCohort(major.id(), student.cohortCode()).courses();
        } catch (UnieeeBusinessException ex) {
            if (ex.getHttpStatus() == HttpStatus.NOT_FOUND) {
                return List.of();
            }
            throw ex;
        }
    }

    private EnrollmentPolicyResponse loadOptionalPolicy(UUID termId) {
        try {
            return registrationFacade.getActiveEnrollmentPolicy(termId);
        } catch (UnieeeBusinessException ex) {
            if (ex.getHttpStatus() == HttpStatus.NOT_FOUND) {
                return null;
            }
            throw ex;
        }
    }

    private List<String> checkMissingPrerequisites(
        EnrollmentPolicyResponse policy,
        List<CourseSectionDetailResponse> candidates,
        List<CourseSectionDetailResponse> existing,
        Set<UUID> passedCourseIds
    ) {
        if (policy != null && !policy.enforcePrerequisite()) {
            return List.of();
        }
        Set<UUID> candidateCourseIds = new LinkedHashSet<>();
        for (CourseSectionDetailResponse c : candidates) {
            if (c.courseId() != null) {
                candidateCourseIds.add(c.courseId());
            }
        }
        Set<UUID> existingCourseIds = new LinkedHashSet<>();
        for (CourseSectionDetailResponse e : existing) {
            if (e.courseId() != null) {
                existingCourseIds.add(e.courseId());
            }
        }

        List<String> missing = new ArrayList<>();
        for (CourseSectionDetailResponse section : candidates) {
            List<CoursePrerequisiteResponse> prereqs = catalogFacade.listPrerequisites(section.courseId());
            for (CoursePrerequisiteResponse prereq : prereqs) {
                boolean isCoreq = "COREQUISITE".equalsIgnoreCase(prereq.relationType());
                boolean ok = passedCourseIds.contains(prereq.requiredCourseId())
                    || (isCoreq && (candidateCourseIds.contains(prereq.requiredCourseId())
                    || existingCourseIds.contains(prereq.requiredCourseId())));
                if (!ok) {
                    missing.add(section.courseCode() + " requires " + prereq.requiredCourseCode()
                        + " (" + prereq.relationType() + ")");
                }
            }
        }
        return missing;
    }

    public static int resolveEffectiveMaxCredits(EnrollmentPolicyResponse policy, BigDecimal studentGpa) {
        int effectiveMax = policy.maxCredits();
        if (policy.gpaBonusThreshold() != null
            && policy.maxCreditsWithBonus() != null
            && studentGpa != null
            && studentGpa.compareTo(policy.gpaBonusThreshold()) >= 0) {
            effectiveMax = Math.max(effectiveMax, policy.maxCreditsWithBonus());
        }
        return effectiveMax;
    }

    private static UUID resolveTermId(String rawTermId, UUID fallbackTermId) {
        if (rawTermId == null || rawTermId.isBlank()) {
            return fallbackTermId;
        }
        try {
            return UUID.fromString(rawTermId.trim());
        } catch (IllegalArgumentException ex) {
            return fallbackTermId;
        }
    }

    public record CurriculumCourseSummary(
        String courseCode,
        String courseName,
        int credits,
        short recommendedSemester,
        boolean mandatory,
        List<String> prerequisites
    ) {
    }

    public record AcademicSummaryToolResult(
        String majorCode,
        String cohortCode,
        String academicStatus,
        BigDecimal cumulativeGpa,
        int earnedCredits,
        boolean eligibleForRegistration,
        boolean tuitionCleared,
        List<String> passedCourseCodes,
        List<String> failedCourseCodes,
        List<CurriculumCourseSummary> remainingCurriculumCourses
    ) {
    }

    public record TermPolicyToolResult(
        UUID termId,
        boolean policyConfigured,
        String policyCode,
        String policyName,
        int minCredits,
        int maxCredits,
        BigDecimal gpaBonusThreshold,
        Integer maxCreditsWithBonus,
        boolean enforceCreditLimit,
        boolean enforcePrerequisite,
        String minPassingGrade,
        boolean allowConcurrentForRetake,
        boolean allowImprovePassedCourse,
        boolean strictNoOverlap,
        String note
    ) {
    }

    public record OpenSectionToolItem(
        Long sectionId,
        String sectionCode,
        String courseCode,
        String courseName,
        int credits,
        UUID lecturerId,
        int estimatedAvailableSeats,
        int maxCapacity,
        List<ClassMeeting> schedules
    ) {
    }

    /** Names the weekday: "Thứ 5" is stored as 4, and models read the bare number as "Thứ 4". */
    public record ClassMeeting(String day, int startPeriod, int endPeriod, String weeksMask, String roomCode) {
        static ClassMeeting from(ScheduleSlotResponse slot) {
            return new ClassMeeting(
                SchedulePlanner.dayLabel(slot.dayOfWeek()),
                slot.startPeriod(),
                slot.startPeriod() + slot.periodCount() - 1,
                slot.weeksMask(),
                slot.roomCode()
            );
        }
    }

    public record OpenSectionsToolResult(
        UUID termId,
        List<OpenSectionToolItem> openSections,
        List<String> coursesMissingPrerequisites,
        String seatDisclaimer
    ) {
    }

    /**
     * @param bestWithinPreferences the timetable that respects every preference
     * @param fullerIgnoringPreferences present only when it holds more courses than the one above
     */
    public record BestScheduleToolResult(
        int openCourseCount,
        int creditLimit,
        List<String> alreadyEnrolledCourses,
        PlannedSchedule bestWithinPreferences,
        PlannedSchedule fullerIgnoringPreferences,
        List<String> coursesMissingPrerequisites
    ) {
    }

    public record PlannedSchedule(
        List<Long> sectionIds,
        int courseCount,
        int credits,
        List<String> classes,
        List<String> classesOutsidePreferences,
        List<SchedulePlanner.MissingCourse> coursesLeftOut
    ) {
        static PlannedSchedule from(SchedulePlanner.Plan plan, Predicate<CourseSectionDetailResponse> fits) {
            return new PlannedSchedule(
                plan.sections().stream().map(CourseSectionDetailResponse::id).toList(),
                plan.sections().size(),
                plan.credits(),
                plan.sections().stream().map(PlannedSchedule::describe).toList(),
                plan.sections().stream().filter(fits.negate()).map(PlannedSchedule::describe).toList(),
                plan.missing()
            );
        }

        private static String describe(CourseSectionDetailResponse section) {
            return section.courseName() + " (" + section.sectionCode() + ", " + section.credits() + " TC): "
                + SchedulePlanner.describeTimes(section.schedules());
        }
    }

    public record ScheduleValidationToolResult(
        boolean valid,
        int candidateCredits,
        int existingCredits,
        int totalCredits,
        Integer minCredits,
        Integer maxCredits,
        List<ScheduleConflictDetail> conflicts,
        List<String> missingPrerequisites,
        List<Long> invalidSectionIds,
        String summary
    ) {
    }
}
