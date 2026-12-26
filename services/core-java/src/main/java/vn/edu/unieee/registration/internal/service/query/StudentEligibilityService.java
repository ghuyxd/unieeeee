package vn.edu.unieee.registration.internal.service.query;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.unieee.account.AccountFacade;
import vn.edu.unieee.account.dto.StudentCourseResultResponse;
import vn.edu.unieee.account.dto.StudentProfileResponse;
import vn.edu.unieee.catalog.CatalogFacade;
import vn.edu.unieee.catalog.dto.CoursePrerequisiteResponse;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.registration.dto.MyRegistrationEligibilityResponse;
import vn.edu.unieee.registration.internal.domain.enrollment.Enrollment;
import vn.edu.unieee.registration.internal.domain.enrollment.EnrollmentStatus;
import vn.edu.unieee.registration.internal.domain.policy.EnrollmentPolicy;
import vn.edu.unieee.registration.internal.domain.window.WindowEnrollmentAction;
import vn.edu.unieee.registration.internal.repository.EnrollmentPolicyRepository;
import vn.edu.unieee.registration.internal.repository.EnrollmentRepository;
import vn.edu.unieee.registration.internal.service.policy.PolicyEvaluationContext;
import vn.edu.unieee.registration.internal.service.policy.PolicyRuleOutcome;
import vn.edu.unieee.registration.internal.service.policy.PrerequisiteRule;
import vn.edu.unieee.registration.internal.service.policy.SectionAccessRule;
import vn.edu.unieee.registration.internal.service.policy.SectionAccessRule.EligibleSection;
import vn.edu.unieee.registration.internal.service.policy.TuitionHoldRule;

/** Applies the enrollment rules to every section at once, so callers never re-implement them. */
@Service
@RequiredArgsConstructor
public class StudentEligibilityService {

    private final SectionAccessRule accessRule;
    private final PrerequisiteRule prerequisiteRule;
    private final TuitionHoldRule tuitionHoldRule;
    private final EnrollmentPolicyRepository policyRepository;
    private final EnrollmentRepository enrollmentRepository;
    private final CatalogFacade catalogFacade;
    private final AccountFacade accountFacade;

    @Transactional(readOnly = true)
    public MyRegistrationEligibilityResponse getMyEligibility(UUID termId) {
        StudentProfileResponse student = accountFacade.getMyStudentProfile();
        EnrollmentPolicy policy = policyRepository.findByTermIdAndActiveTrue(termId).orElse(null);
        List<StudentCourseResultResponse> results = accountFacade.listStudentCourseResults(student.id());
        List<Long> enrolledIds = enrollmentRepository
            .findByStudentIdAndTermIdAndStatusOrderByCreatedAtAsc(student.id(), termId, EnrollmentStatus.CONFIRMED)
            .stream().map(Enrollment::getSectionId).toList();
        List<CourseSectionDetailResponse> enrolled = details(enrolledIds);

        List<EligibleSection> accessible = accessRule.eligibleSections(termId);
        Map<Long, CourseSectionDetailResponse> detailsById = details(
            accessible.stream().map(EligibleSection::sectionId).toList()
        ).stream().collect(Collectors.toMap(CourseSectionDetailResponse::id, Function.identity()));

        Map<UUID, List<CoursePrerequisiteResponse>> prerequisites = new HashMap<>();
        Instant now = Instant.now();
        List<MyRegistrationEligibilityResponse.Section> sections = accessible.stream()
            .filter(item -> detailsById.containsKey(item.sectionId()))
            .map(item -> {
                CourseSectionDetailResponse section = detailsById.get(item.sectionId());
                var context = new PolicyEvaluationContext(
                    termId, student, item.action(), section, enrolled,
                    prerequisites.computeIfAbsent(section.courseId(), catalogFacade::listPrerequisites),
                    results, List.of(), now
                );
                return new MyRegistrationEligibilityResponse.Section(
                    item.sectionId(), item.action().name(), prerequisitesMet(policy, context)
                );
            })
            .toList();
        return new MyRegistrationEligibilityResponse(holdCode(policy, termId, student, now), sections);
    }

    private boolean prerequisitesMet(EnrollmentPolicy policy, PolicyEvaluationContext context) {
        if (policy != null) {
            return prerequisiteRule.evaluate(policy, context).passed();
        }
        // Terms being planned may not have a policy yet: require every listed course to be passed.
        return context.candidatePrerequisites().stream().allMatch(required -> context.studentResults().stream()
            .anyMatch(result -> result.passed() && result.courseId().equals(required.requiredCourseId())));
    }

    private String holdCode(EnrollmentPolicy policy, UUID termId, StudentProfileResponse student, Instant now) {
        if (policy == null) {
            return student.enrollmentBlocked() ? "ENROLLMENT_BLOCKED" : null;
        }
        PolicyRuleOutcome outcome = tuitionHoldRule.evaluate(policy, new PolicyEvaluationContext(
            termId, student, WindowEnrollmentAction.REGISTER, null, List.of(), List.of(), List.of(), List.of(), now
        ));
        return outcome.passed() ? null : outcome.reasonCode();
    }

    private List<CourseSectionDetailResponse> details(List<Long> sectionIds) {
        return sectionIds.isEmpty() ? List.of() : catalogFacade.getSectionDetailsByIds(sectionIds);
    }
}
