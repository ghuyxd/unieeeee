package vn.edu.unieee.ai_advisor.internal.service;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import vn.edu.unieee.account.dto.StudentCourseResultResponse;
import vn.edu.unieee.account.dto.StudentProfileResponse;
import vn.edu.unieee.ai_advisor.internal.service.AdvisorQuestion.Topic;
import vn.edu.unieee.ai_advisor.internal.tools.AdvisorReadOnlyTools;
import vn.edu.unieee.catalog.CatalogFacade;
import vn.edu.unieee.catalog.dto.CoursePrerequisiteResponse;
import vn.edu.unieee.catalog.dto.CourseResponse;
import vn.edu.unieee.catalog.dto.CourseSectionDetailResponse;
import vn.edu.unieee.catalog.dto.CurriculumCourseResponse;
import vn.edu.unieee.registration.RegistrationFacade;
import vn.edu.unieee.registration.dto.EnrollmentPolicyResponse;
import vn.edu.unieee.registration.dto.RegistrationWindowResponse;

/** Answers academic questions from stored records only; the same text grounds the language model. */
@RequiredArgsConstructor
class AcademicFactsWriter {

    private static final int MAX_LISTED_COURSES = 20;
    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private final CatalogFacade catalogFacade;
    private final RegistrationFacade registrationFacade;

    /** Returns an empty string when the question is not about academic records. */
    String write(AdvisorQuestion question, AdvisorContextSnapshot snapshot, List<CourseResponse> courses) {
        List<String> paragraphs = new ArrayList<>();
        if (question.topics().contains(Topic.PROGRESS)) {
            paragraphs.add(progress(snapshot));
        }
        if (question.topics().contains(Topic.REMAINING)) {
            paragraphs.add(remaining(snapshot));
        }
        if (question.topics().contains(Topic.PREREQUISITE)) {
            Set<String> codes = question.mentionedCourses();
            if (codes.isEmpty()) {
                paragraphs.add("Bạn muốn xem điều kiện của môn nào? Hãy ghi mã môn hoặc tên môn, ví dụ “"
                    + (courses.isEmpty() ? "CS301" : courses.getFirst().code()) + " cần học trước môn gì?”.");
            }
            courses.stream().filter(course -> codes.contains(course.code()))
                .forEach(course -> paragraphs.add(prerequisites(course, snapshot)));
        }
        if (question.topics().contains(Topic.REGISTRATION)) {
            paragraphs.add(registration(snapshot));
        }
        return String.join("\n\n", paragraphs);
    }

    /** Grounds the model on what is open, so listing or counting courses needs no tool call. */
    static String openCourses(AdvisorContextSnapshot snapshot) {
        Map<String, String> open = snapshot.openCourses();
        EnrollmentPolicyResponse policy = snapshot.activePolicy();
        String limit = policy == null || !policy.enforceCreditLimit() ? ""
            : " Quy chế cho phép tối đa " + AdvisorReadOnlyTools.resolveEffectiveMaxCredits(policy, snapshot.student().cumulativeGpa())
                + " tín chỉ cả kỳ, đã đăng ký " + snapshot.enrolledCredits() + " tín chỉ.";
        if (open.isEmpty()) {
            return "Kỳ này không còn môn nào đang mở mà bạn có thể đăng ký thêm." + limit;
        }
        Map<String, Integer> credits = snapshot.openSectionsById().values().stream()
            .collect(Collectors.toMap(CourseSectionDetailResponse::courseCode, CourseSectionDetailResponse::credits, (a, b) -> a));
        return "Kỳ này bạn có thể đăng ký " + open.size() + " môn, tổng "
            + open.keySet().stream().mapToInt(credits::get).sum() + " tín chỉ: "
            + open.entrySet().stream().limit(MAX_LISTED_COURSES)
                .map(course -> course.getKey() + " " + course.getValue() + " (" + credits.get(course.getKey()) + " TC)")
                .collect(Collectors.joining(", "))
            + (open.size() > MAX_LISTED_COURSES ? " và " + (open.size() - MAX_LISTED_COURSES) + " môn khác." : ".") + limit;
    }

    private static String progress(AdvisorContextSnapshot snapshot) {
        StudentProfileResponse student = snapshot.student();
        Set<String> passed = codes(snapshot.results(), true);
        Set<String> failed = codes(snapshot.results(), false);
        failed.removeAll(passed);
        String gpa = student.cumulativeGpa() == null
            ? "Bạn chưa có GPA tích lũy"
            : "GPA tích lũy của bạn là " + student.cumulativeGpa().toPlainString() + " (thang 4)";
        return gpa + ", đã tích lũy " + student.earnedCredits() + " tín chỉ và đạt " + passed.size() + " môn."
            + (failed.isEmpty() ? "" : "\nMôn chưa đạt cần học lại: " + String.join(", ", failed) + ".");
    }

    private static Set<String> codes(List<StudentCourseResultResponse> results, boolean passed) {
        return results.stream().filter(result -> result.passed() == passed)
            .map(StudentCourseResultResponse::courseCode)
            .collect(Collectors.toCollection(java.util.TreeSet::new));
    }

    private String remaining(AdvisorContextSnapshot snapshot) {
        StudentProfileResponse student = snapshot.student();
        List<CurriculumCourseResponse> curriculum = AdvisorReadOnlyTools.curriculumCourses(catalogFacade, student);
        if (curriculum.isEmpty()) {
            return "Chương trình khung ngành " + student.majorCode() + " khóa " + student.cohortCode()
                + " chưa có danh sách môn, nên mình chưa tính được bạn còn thiếu môn nào.";
        }
        Set<UUID> passed = snapshot.passedCourseIds();
        List<CurriculumCourseResponse> missing = curriculum.stream()
            .filter(course -> !passed.contains(course.courseId()))
            .sorted(Comparator.comparing(CurriculumCourseResponse::mandatory).reversed()
                .thenComparing(CurriculumCourseResponse::recommendedSemester)
                .thenComparing(CurriculumCourseResponse::courseCode))
            .toList();
        if (missing.isEmpty()) {
            return "Bạn đã đạt đủ " + curriculum.size() + " môn trong chương trình khung.";
        }
        Set<UUID> attempted = snapshot.results().stream()
            .map(StudentCourseResultResponse::courseId).collect(Collectors.toSet());
        StringBuilder text = new StringBuilder("Bạn còn " + missing.size() + "/" + curriculum.size()
            + " môn trong chương trình khung chưa đạt (" + missing.stream().mapToInt(CurriculumCourseResponse::credits).sum()
            + " tín chỉ):");
        missing.stream().limit(MAX_LISTED_COURSES).forEach(course -> {
            text.append("\n• ").append(course.courseCode()).append(" ").append(course.courseName())
                .append(" (").append(course.credits()).append(" TC, kỳ ").append(course.recommendedSemester())
                .append(course.mandatory() ? ", bắt buộc)" : ", tự chọn)");
            if (snapshot.isEnrolled(course.courseId())) {
                text.append(", đã đăng ký kỳ này");
            } else if (attempted.contains(course.courseId())) {
                text.append(", cần học lại");
            }
        });
        if (missing.size() > MAX_LISTED_COURSES) {
            text.append("\nvà ").append(missing.size() - MAX_LISTED_COURSES).append(" môn khác.");
        }
        return text.toString();
    }

    private String prerequisites(CourseResponse course, AdvisorContextSnapshot snapshot) {
        List<CoursePrerequisiteResponse> required = snapshot.prerequisitesByCourseId().containsKey(course.id())
            ? snapshot.prerequisitesByCourseId().get(course.id())
            : catalogFacade.listPrerequisites(course.id());
        StringBuilder text = new StringBuilder(course.code() + " " + course.name());
        if (required.isEmpty()) {
            text.append(" không yêu cầu học trước môn nào.");
        } else {
            text.append(" yêu cầu:");
            for (CoursePrerequisiteResponse item : required) {
                text.append("\n• ").append(item.requiredCourseCode()).append(" ").append(item.requiredCourseName())
                    .append(" (").append(relation(item)).append("): ").append(bestResult(item.requiredCourseId(), snapshot));
            }
        }
        return text.append("\n").append(availability(course.id(), snapshot)).toString();
    }

    static String relation(CoursePrerequisiteResponse item) {
        String label = switch (item.relationType() == null ? "PREREQUISITE" : item.relationType()) {
            case "PRIOR_STUDY" -> "học trước";
            case "COREQUISITE" -> "học song hành";
            default -> "tiên quyết";
        };
        return item.minGrade() == null || item.minGrade().isBlank() ? label : label + ", tối thiểu " + item.minGrade();
    }

    private static String bestResult(UUID courseId, AdvisorContextSnapshot snapshot) {
        return snapshot.results().stream()
            .filter(result -> courseId.equals(result.courseId()))
            .max(Comparator.comparing(StudentCourseResultResponse::passed)
                .thenComparing(StudentCourseResultResponse::gradePoint, Comparator.nullsFirst(Comparator.naturalOrder())))
            .map(result -> (result.passed() ? "bạn đã đạt, điểm " : "bạn chưa đạt, điểm ") + result.letterGrade())
            .orElse(snapshot.isEnrolled(courseId) ? "bạn đang đăng ký kỳ này" : "bạn chưa học");
    }

    /** Says whether the student can take the course this term, using the outcome of the enrollment rules. */
    static String availability(UUID courseId, AdvisorContextSnapshot snapshot) {
        if (snapshot.isEnrolled(courseId)) {
            return "Bạn đã đăng ký môn này trong kỳ.";
        }
        List<String> open = snapshot.openSectionsById().values().stream()
            .filter(section -> courseId.equals(section.courseId()))
            .map(CourseSectionDetailResponse::sectionCode).toList();
        if (!open.isEmpty()) {
            return "Bạn đủ điều kiện học môn này. Lớp đang mở: " + String.join(", ", open) + ".";
        }
        return snapshot.accessibleCourseBySectionId().containsValue(courseId)
            ? "Bạn chưa đủ điều kiện để đăng ký môn này trong kỳ."
            : "Kỳ này không có lớp nào của môn này mở cho bạn.";
    }

    private String registration(AdvisorContextSnapshot snapshot) {
        StudentProfileResponse student = snapshot.student();
        List<String> lines = new ArrayList<>();
        BigDecimal debt = student.tuitionDebt() == null ? BigDecimal.ZERO : student.tuitionDebt();
        if (student.tuitionExempt()) {
            lines.add("Học phí: bạn được miễn.");
        } else {
            lines.add(debt.signum() > 0 ? "Học phí: bạn còn nợ " + money(debt) + "." : "Học phí: bạn không còn nợ.");
        }
        String hold = snapshot.holdMessage();
        if (hold != null) {
            lines.add(hold);
        } else if (!student.eligibleForRegistration()) {
            lines.add("Trạng thái học tập hiện tại chưa cho phép bạn đăng ký.");
        } else {
            lines.add("Bạn không bị chặn đăng ký.");
        }

        EnrollmentPolicyResponse policy = snapshot.activePolicy();
        if (policy != null && policy.enforceCreditLimit()) {
            lines.add("Số tín chỉ mỗi kỳ: từ " + policy.minCredits() + " đến "
                + AdvisorReadOnlyTools.resolveEffectiveMaxCredits(policy, student.cumulativeGpa())
                + (policy.gpaBonusThreshold() == null || policy.maxCreditsWithBonus() == null ? "."
                    : " (GPA từ " + policy.gpaBonusThreshold().toPlainString() + " được tối đa "
                        + policy.maxCreditsWithBonus() + ").")
                + " Bạn đã đăng ký " + snapshot.enrolledCredits() + " tín chỉ.");
        }

        List<RegistrationWindowResponse> active = registrationFacade.listRegistrationWindows(snapshot.term().id()).stream()
            .filter(window -> "ACTIVE".equals(window.status())).toList();
        lines.add(active.isEmpty()
            ? "Học kỳ " + snapshot.term().code() + " hiện không có đợt đăng ký nào đang mở."
            : "Đợt đăng ký đang mở: " + active.stream()
                .map(window -> window.name() + " (đến " + TIME.format(window.endAt()) + ")")
                .collect(Collectors.joining("; ")) + ".");
        return String.join("\n", lines);
    }

    private static String money(BigDecimal amount) {
        return new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.GERMANY)).format(amount) + " đồng";
    }
}
