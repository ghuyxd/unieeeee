package vn.edu.unieee.ai_advisor.internal.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import vn.edu.unieee.ai_advisor.internal.service.AdvisorQuestion.Session;
import vn.edu.unieee.ai_advisor.internal.service.AdvisorQuestion.Topic;
import vn.edu.unieee.catalog.dto.CourseResponse;

class AdvisorQuestionTest {

    private static final List<CourseResponse> COURSES = List.of(
        course("CS203", "Operating Systems"), course("CS301", "Trí tuệ nhân tạo"), course("MATH201", "Xác suất thống kê"));

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        Em còn thiếu môn nào để tốt nghiệp?              | REMAINING
        con thieu mon gi                                 | REMAINING
        Em còn bao nhiêu môn chưa học?                   | REMAINING
        GPA của em là bao nhiêu?                         | PROGRESS
        diem trung binh cua em                           | PROGRESS
        Em đã tích lũy được bao nhiêu tín chỉ rồi?       | PROGRESS
        Muốn học CS301 cần học trước môn gì?             | PREREQUISITE
        mon tien quyet cua cs301 la gi                   | PREREQUISITE
        Em học Trí tuệ nhân tạo được không?              | PREREQUISITE
        Sao em không đăng ký được CS301?                 | PREREQUISITE
        Em có còn nợ học phí không?                      | REGISTRATION
        Em đủ điều kiện đăng ký chưa?                    | REGISTRATION
        Khi nào mở đăng ký?                              | REGISTRATION
        Kỳ này được đăng ký tối đa bao nhiêu tín chỉ?    | REGISTRATION
        Xếp lịch giúp em                                 | SCHEDULE
        Gợi ý lịch học 15 tín chỉ                        | SCHEDULE
        Tránh học cuối tuần                              | SCHEDULE
        Muốn học CS301 và CS203                          | SCHEDULE
        Recommend remaining non-conflicting courses within credit limit. | SCHEDULE
        """)
    void recognisesTheTopic(String message, Topic topic) {
        assertThat(parse(message).topics()).containsExactly(topic);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        Tránh học buổi sáng, xếp cho em khoảng 6 tín chỉ | 6  | MORNING           | ''
        tranh hoc buoi sang, xep cho em khoang 6 tin chi | 6  | MORNING           | ''
        Xếp lịch 15 tín, không học tối và thứ 7          | 15 | EVENING           | 6
        Xếp cho tôi 12-15 tín chỉ, nghỉ thứ hai, thứ tư  | 15 | ''                | 1 3
        em bận thứ 2, 4, 6, xếp 9 tc                     | 9  | ''                | 1 3 5
        Xếp lịch, thứ 7 em bận                           | '' | ''                | 6
        Chỉ học buổi chiều từ thứ 2 đến thứ 6            | '' | MORNING EVENING   | 6 7
        Tránh học buổi sáng, học buổi chiều              | '' | MORNING           | ''
        Tránh học cuối tuần                              | '' | ''                | 6 7
        Xếp tối đa 15 tín chỉ cho bạn em, trừ chủ nhật   | 15 | ''                | 7
        Ưu tiên các lớp buổi sáng                        | '' | ''                | ''
        Xếp lịch 6 tín chỉ, học thứ 2                    | 6  | ''                | ''
        """)
    void readsScheduleCriteria(String message, String credits, String sessions, String days) {
        AdvisorQuestion question = parse(message);
        assertThat(question.targetCredits()).isEqualTo(credits.isEmpty() ? null : Integer.valueOf(credits));
        assertThat(question.avoidedSessions()).containsExactlyInAnyOrderElementsOf(
            words(sessions).stream().map(Session::valueOf).toList());
        assertThat(question.avoidedDays()).containsExactlyInAnyOrderElementsOf(
            words(days).stream().map(Short::valueOf).toList());
    }

    @Test
    void separatesWantedAvoidedAndPreferred() {
        AdvisorQuestion question = parse("Xếp lịch có CS301, tránh CS203. Ưu tiên buổi chiều thứ 5, đăng ký thêm 6 tín chỉ");
        assertThat(question.courseCodes()).containsExactly("CS301");
        assertThat(question.avoidedCourseCodes()).containsExactly("CS203");
        assertThat(question.preferredSessions()).containsExactly(Session.AFTERNOON);
        assertThat(question.preferredDays()).containsExactly((short) 4);
        assertThat(question.additionalCredits()).isTrue();
    }

    @Test
    void doesNotGuessWhenTheQuestionIsUnrelated() {
        assertThat(parse("Chào bạn, hôm nay trời đẹp nhỉ").topics()).isEmpty();
        assertThat(parse("GPA bao nhiêu và em còn nợ học phí không?").topics())
            .containsExactlyInAnyOrder(Topic.PROGRESS, Topic.REGISTRATION);
    }

    private static List<String> words(String text) {
        return text.isBlank() ? List.of() : List.of(text.trim().split(" +"));
    }

    private static AdvisorQuestion parse(String message) {
        return AdvisorQuestion.parse(message, COURSES);
    }

    private static CourseResponse course(String code, String name) {
        return new CourseResponse(UUID.randomUUID(), code, name, 3, "FIT", true);
    }
}
