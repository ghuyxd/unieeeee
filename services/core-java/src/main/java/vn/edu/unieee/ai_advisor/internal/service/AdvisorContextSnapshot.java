package vn.edu.unieee.ai_advisor.internal.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import vn.edu.unieee.account.dto.StudentCourseResultResponse;
import vn.edu.unieee.account.dto.StudentProfileResponse;
import vn.edu.unieee.catalog.dto.AcademicTermResponse;
import vn.edu.unieee.catalog.dto.CoursePrerequisiteResponse;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.registration.dto.EnrollmentPolicyResponse;
import vn.edu.unieee.registration.dto.MyRegistrationEligibilityResponse;

/**
 * Facts loaded once per question.
 *
 * @param openSectionsById open sections this student may register for right now
 * @param accessibleCourseBySectionId every open section the student has access to, prerequisites met or not
 */
record AdvisorContextSnapshot(
    StudentProfileResponse student,
    AcademicTermResponse term,
    List<CourseSectionDetailResponse> existingEnrolledSections,
    Map<Long, CourseSectionDetailResponse> openSectionsById,
    Map<Long, UUID> accessibleCourseBySectionId,
    Map<Long, Integer> estimatedSeatsBySectionId,
    List<StudentCourseResultResponse> results,
    Map<UUID, List<CoursePrerequisiteResponse>> prerequisitesByCourseId,
    EnrollmentPolicyResponse activePolicy,
    MyRegistrationEligibilityResponse eligibility
) {

    Set<UUID> passedCourseIds() {
        return results.stream()
            .filter(StudentCourseResultResponse::passed)
            .map(StudentCourseResultResponse::courseId)
            .collect(Collectors.toSet());
    }

    int enrolledCredits() {
        return existingEnrolledSections.stream().mapToInt(CourseSectionDetailResponse::credits).sum();
    }

    boolean isEnrolled(UUID courseId) {
        return existingEnrolledSections.stream().anyMatch(section -> courseId.equals(section.courseId()));
    }

    String actionFor(Long sectionId) {
        return eligibility.sections().stream()
            .filter(section -> section.sectionId() == sectionId)
            .map(MyRegistrationEligibilityResponse.Section::action)
            .findFirst().orElse("REGISTER");
    }

    /** Code and name of every open course worth taking now: neither enrolled nor already passed. */
    Map<String, String> openCourses() {
        Map<String, String> open = new LinkedHashMap<>();
        openSectionsById.values().stream()
            .filter(section -> !isEnrolled(section.courseId()) && !"IMPROVE".equals(actionFor(section.id())))
            .forEach(section -> open.put(section.courseCode(), section.courseName()));
        return open;
    }

    /** Null when nothing stops the student from registering. */
    String holdMessage() {
        if (eligibility.holdCode() == null) {
            return null;
        }
        return "TUITION_DEBT_EXCEEDED".equals(eligibility.holdCode())
            ? "Bạn đang bị chặn đăng ký vì còn nợ học phí."
            : "Tài khoản của bạn đang bị khóa đăng ký, hãy liên hệ phòng đào tạo.";
    }
}
