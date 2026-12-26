package vn.edu.unieee.ai_advisor.internal.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import vn.edu.unieee.catalog.dto.CourseResponse;

/**
 * What a student asked for, read from a Vietnamese sentence written with or without diacritics.
 *
 * @param targetCredits credits mentioned in the question, null when none
 * @param additionalCredits true for "thêm 6 tín chỉ", which does not count classes already enrolled
 */
record AdvisorQuestion(
    Set<Topic> topics,
    Integer targetCredits,
    boolean additionalCredits,
    Set<String> courseCodes,
    Set<String> avoidedCourseCodes,
    Set<Short> avoidedDays,
    Set<Session> avoidedSessions,
    Set<Short> preferredDays,
    Set<Session> preferredSessions
) {

    enum Topic { PROGRESS, REMAINING, PREREQUISITE, REGISTRATION, SCHEDULE }

    enum Session {
        MORNING("buổi sáng"), AFTERNOON("buổi chiều"), EVENING("buổi tối");

        final String label;

        Session(String label) {
            this.label = label;
        }
    }

    private enum Kind { AVOID, ONLY, PREFER, RESET, COMMA, DAYS, SESSION, COURSE }

    private record Token(int start, Kind kind, Object value) {
    }

    private static final Map<Topic, Pattern> TOPICS = Map.of(
        Topic.PROGRESS, Pattern.compile("\\b[gc]pa\\b|diem trung binh|diem tich luy|hoc luc|tin chi tich luy"
            + "|(?:tich luy|da hoc|da dat|da co|da qua|hoc duoc)[^.?!]{0,15}bao nhieu tin"),
        Topic.REMAINING, Pattern.compile("(?:con )?thieu (?:bao nhieu |nhung |cac |may )?(?:mon|tin chi|hoc phan)"
            + "|con (?:lai )?(?:bao nhieu |nhung |cac |may )(?:mon|tin chi|hoc phan)|(?:mon|hoc phan)(?: nao)? con (?:lai|thieu)"
            + "|chua (?:hoc|hoan thanh|dat|qua)[^.?!]{0,12}(?:mon|hoc phan)|tot nghiep|ra truong"),
        Topic.PREREQUISITE, Pattern.compile("tien quyet|hoc truoc|(?:can|phai) (?:hoc|qua|dat)[^.?!]{0,12}\\b(?:gi|nao)\\b"
            + "|dieu kien (?:de |hoc |vao )[^.?!]{0,6}(?:hoc|mon)|prerequisite"),
        Topic.REGISTRATION, Pattern.compile("hoc phi|tien hoc|no (?:tien|phi)|con no\\b|tuition|dieu kien dang ky|du dieu kien"
            + "|bi (?:chan|khoa)|dang ky duoc chua|(?:lich|han|dot|thoi gian|khi nao|bao gio)[^.?!]{0,20}dang ky"
            + "|(?:toi da|toi thieu|dang ky)[^.?!]{0,15}bao nhieu tin|bao nhieu tin[^.?!]{0,15}(?:toi da|toi thieu)"),
        Topic.SCHEDULE, Pattern.compile("\\bxep\\b(?! (?:loai|hang))|goi y|tu van lich|de xuat|phuong an|lich hoc|thoi khoa bieu|\\btkb\\b"
            + "|nen (?:hoc|dang ky)|recommend|suggest|schedule|timetable")
    );
    /** "Em học CS301 được không?" only asks about prerequisites when it names a course. */
    private static final Pattern COURSE_CHECK =
        Pattern.compile("duoc (?:khong|chua|ko)\\b|(?:khong|ko|chua) (?:the )?(?:hoc|dang ky) duoc|tai sao|vi sao|\\bsao\\b");

    private static final Pattern CREDITS =
        Pattern.compile("(them [^.,;\\d]{0,12})?\\b(\\d{1,2})(?: ?(?:-|den|toi) ?(\\d{1,2}))? ?(?:tin\\b|tc\\b|credits?\\b)");
    private static final String DAY = "(?:[2-7]|hai|ba|tu|nam|sau|bay)\\b";
    private static final Pattern DAYS = Pattern.compile("(?<!lan )\\b(?:thu ?|t(?=[2-7]))" + DAY
        + "(?: ?(?:,|va|hoac|den|-|&|/|\\+)? ?(?:thu ?|t(?=[2-7]))?" + DAY + "(?! ?(?:tin|tc|mon|lop|gio|tiet)\\b))*");
    private static final Pattern DAY_VALUE = Pattern.compile(DAY);
    private static final List<String> DAY_WORDS = List.of("hai", "ba", "tu", "nam", "sau", "bay");
    private static final Pattern WEEKEND = Pattern.compile("cuoi tuan|weekend");
    private static final Pattern SUNDAY = Pattern.compile("chu nhat|\\bcn\\b");
    private static final Pattern MORNING = Pattern.compile("\\bsang\\b");
    private static final Pattern AFTERNOON = Pattern.compile("\\bchieu\\b");
    private static final Pattern EVENING = Pattern.compile("\\btoi\\b(?! (?:da|thieu|uu)\\b)");
    private static final Pattern AVOID = Pattern.compile("\\b(?:tranh|ne|tru|dung|avoid|nghi|ban"
        + "|(?:khong|ko)(?= (?:muon|the|hoc|xep|dang ky(?! duoc)|thich|di|lay|ranh|co lop|co lich|nhan)\\b))\\b");
    private static final Pattern ONLY = Pattern.compile(
        "(?<!tin )\\bchi (?=(?:muon |co the |con )?(?:hoc|ranh|xep|dang ky|trong|buoi|thu|sang|chieu|lay)\\b)");
    private static final Pattern PREFER = Pattern.compile("uu tien|(?<!khong )(?<!ko )\\b(?:thich|muon)\\b");
    private static final Pattern RESET = Pattern.compile("[.;!?\\n]|\\bnhung\\b|\\bcon lai\\b"
        + "|(?<!khong )(?<!ko )(?<!dung )(?<!tranh )(?<!muon )(?<!chi )\\b(?:xep|goi y)\\b"
        + "|, ?(?:em |minh |toi )?(?:hoc|lay|cho|van|con)\\b");
    private static final Pattern COMMA = Pattern.compile(",");

    static AdvisorQuestion parse(String message, Collection<CourseResponse> courses) {
        String text = Normalizer.normalize(message, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        String plain = withoutDiacritics(text);

        List<Token> tokens = new ArrayList<>();
        find(AVOID, plain, m -> isAvoidWord(text, plain, m), m -> tokens.add(new Token(m.start(), Kind.AVOID,
            List.of("ban", "nghi", "khong", "ko").contains(m.group()))));
        find(ONLY, plain, m -> accented(text, m.start(), "chỉ", "chi"), m -> tokens.add(new Token(m.start(), Kind.ONLY, null)));
        find(PREFER, plain, m -> true, m -> tokens.add(new Token(m.start(), Kind.PREFER, null)));
        find(RESET, plain, m -> true, m -> tokens.add(new Token(m.start(), Kind.RESET, null)));
        find(COMMA, plain, m -> true, m -> tokens.add(new Token(m.start(), Kind.COMMA, null)));
        find(DAYS, plain, m -> !text.startsWith("thứ tự", m.start()),
            m -> tokens.add(new Token(m.start(), Kind.DAYS, days(m.group()))));
        find(WEEKEND, plain, m -> true, m -> tokens.add(new Token(m.start(), Kind.DAYS, Set.of((short) 6, (short) 7))));
        find(SUNDAY, plain, m -> true, m -> tokens.add(new Token(m.start(), Kind.DAYS, Set.of((short) 7))));
        find(MORNING, plain, m -> isSession(text, plain, m, "sáng"),
            m -> tokens.add(new Token(m.start(), Kind.SESSION, Session.MORNING)));
        find(AFTERNOON, plain, m -> true, m -> tokens.add(new Token(m.start(), Kind.SESSION, Session.AFTERNOON)));
        find(EVENING, plain, m -> isSession(text, plain, m, "tối"),
            m -> tokens.add(new Token(m.start(), Kind.SESSION, Session.EVENING)));
        addCourses(tokens, plain, courses);
        // At the same position a reset (", học ...") must win over the bare comma.
        tokens.sort(Comparator.comparingInt(Token::start).thenComparing(Token::kind));

        Criteria criteria = new Criteria();
        tokens.forEach(criteria::accept);
        criteria.endClause();

        Integer credits = null;
        boolean additional = false;
        var creditMatches = CREDITS.matcher(plain);
        while (creditMatches.find()) {
            int value = Integer.parseInt(creditMatches.group(creditMatches.group(3) == null ? 2 : 3));
            if (value >= 1 && value <= 40) {
                credits = value;
                additional = creditMatches.group(1) != null;
            }
        }

        Set<Topic> topics = EnumSet.noneOf(Topic.class);
        TOPICS.forEach((topic, pattern) -> {
            if (pattern.matcher(plain).find()) {
                topics.add(topic);
            }
        });
        boolean namesCourse = !criteria.courses.isEmpty() || !criteria.avoidedCourses.isEmpty();
        if (namesCourse && COURSE_CHECK.matcher(plain).find()) {
            topics.add(Topic.PREREQUISITE);
        }
        if (topics.isEmpty() && (namesCourse || credits != null || criteria.hasTimes())) {
            topics.add(Topic.SCHEDULE);
        }
        return new AdvisorQuestion(topics, credits, additional, criteria.courses, criteria.avoidedCourses,
            criteria.avoidedDays(), criteria.avoidedSessions(), criteria.preferredDays, criteria.preferredSessions);
    }

    boolean asksForSchedule() {
        return topics.contains(Topic.SCHEDULE);
    }

    Set<String> mentionedCourses() {
        Set<String> all = new LinkedHashSet<>(courseCodes);
        all.addAll(avoidedCourseCodes);
        return all;
    }

    /** Collects criteria from left to right; "tránh", "chỉ" and "ưu tiên" apply until the next clause. */
    private static final class Criteria {
        private final Set<String> courses = new LinkedHashSet<>();
        private final Set<String> avoidedCourses = new LinkedHashSet<>();
        private final Set<Short> preferredDays = new TreeSet<>();
        private final Set<Session> preferredSessions = EnumSet.noneOf(Session.class);
        private final Set<Short> avoidDays = new TreeSet<>();
        private final Set<Session> avoidSessions = EnumSet.noneOf(Session.class);
        private final Set<Short> onlyDays = new TreeSet<>();
        private final Set<Session> onlySessions = EnumSet.noneOf(Session.class);
        private final List<Token> undecided = new ArrayList<>();
        private Kind mode;
        private boolean avoidMayFollow;

        void accept(Token token) {
            switch (token.kind()) {
                case AVOID -> {
                    mode = Kind.AVOID;
                    // "thứ 7 em bận": the word comes after the day it refers to.
                    avoidMayFollow = (boolean) token.value();
                }
                case ONLY, PREFER -> mode = token.kind();
                case COMMA -> endClause();
                case RESET -> {
                    endClause();
                    mode = null;
                }
                default -> {
                    if (mode == null) {
                        undecided.add(token);
                    } else {
                        avoidMayFollow = false;
                        apply(token, mode);
                    }
                }
            }
        }

        void endClause() {
            undecided.forEach(token -> apply(token, avoidMayFollow ? Kind.AVOID : Kind.PREFER));
            undecided.clear();
            avoidMayFollow = false;
        }

        @SuppressWarnings("unchecked")
        private void apply(Token token, Kind how) {
            switch (token.kind()) {
                case DAYS -> (how == Kind.AVOID ? avoidDays : how == Kind.ONLY ? onlyDays : preferredDays)
                    .addAll((Set<Short>) token.value());
                case SESSION -> (how == Kind.AVOID ? avoidSessions : how == Kind.ONLY ? onlySessions : preferredSessions)
                    .add((Session) token.value());
                default -> (how == Kind.AVOID ? avoidedCourses : courses).add((String) token.value());
            }
        }

        Set<Short> avoidedDays() {
            for (short day = 1; day <= 7 && !onlyDays.isEmpty(); day++) {
                if (!onlyDays.contains(day)) {
                    avoidDays.add(day);
                }
            }
            return avoidDays;
        }

        Set<Session> avoidedSessions() {
            if (!onlySessions.isEmpty()) {
                avoidSessions.addAll(EnumSet.complementOf(EnumSet.copyOf(onlySessions)));
            }
            return avoidSessions;
        }

        boolean hasTimes() {
            return !(preferredDays.isEmpty() && preferredSessions.isEmpty() && avoidDays.isEmpty()
                && avoidSessions.isEmpty() && onlyDays.isEmpty() && onlySessions.isEmpty());
        }
    }

    private static void find(
        Pattern pattern, String plain,
        java.util.function.Predicate<MatchResult> accepted, java.util.function.Consumer<MatchResult> action
    ) {
        pattern.matcher(plain).results().filter(accepted).forEach(action);
    }

    private static void addCourses(List<Token> tokens, String plain, Collection<CourseResponse> courses) {
        for (CourseResponse course : courses) {
            int at = indexOfWord(plain, withoutDiacritics(course.code().toLowerCase(Locale.ROOT)));
            if (at < 0 && course.name() != null && course.name().length() >= 5) {
                at = indexOfWord(plain, withoutDiacritics(
                    Normalizer.normalize(course.name(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT)));
            }
            if (at >= 0) {
                tokens.add(new Token(at, Kind.COURSE, course.code()));
            }
        }
    }

    private static int indexOfWord(String text, String word) {
        for (int at = text.indexOf(word); at >= 0 && !word.isBlank(); at = text.indexOf(word, at + 1)) {
            int end = at + word.length();
            if ((at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1)))
                && (end == text.length() || !Character.isLetterOrDigit(text.charAt(end)))) {
                return at;
            }
        }
        return -1;
    }

    private static Set<Short> days(String phrase) {
        List<Short> days = DAY_VALUE.matcher(phrase.replace("thu", " ")).results()
            .map(m -> Character.isDigit(m.group().charAt(0))
                ? (short) (m.group().charAt(0) - '1')
                : (short) (DAY_WORDS.indexOf(m.group()) + 1))
            .toList();
        Set<Short> result = new TreeSet<>(days);
        if (days.size() == 2 && (phrase.contains("-") || phrase.contains("den"))) {
            for (short day = days.getFirst(); day <= days.getLast(); day++) {
                result.add(day);
            }
        }
        return result;
    }

    /** Several plain words are ambiguous: "bận"/"bạn", "đừng"/"đúng", "nghỉ"/"nghĩ". */
    private static boolean isAvoidWord(String text, String plain, MatchResult match) {
        return switch (match.group()) {
            case "ban" -> text.startsWith("bận", match.start())
                || text.startsWith("ban", match.start())
                && plain.substring(match.end()).matches("(?s) (?:hoc|viec|lam|thu|buoi|sang|chieu)\\b.*");
            case "nghi" -> accented(text, match.start(), "nghỉ", "nghi");
            case "dung" -> accented(text, match.start(), "đừng", "dung");
            case "tru" -> accented(text, match.start(), "trừ", "tru");
            case "ne" -> accented(text, match.start(), "né", "ne");
            default -> true;
        };
    }

    /** "tối"/"tôi" and "sáng"/"sang" look the same without diacritics, so plain text needs "buổi" or similar before it. */
    private static boolean isSession(String text, String plain, MatchResult match, String accentedWord) {
        return text.startsWith(accentedWord, match.start())
            || text.startsWith(match.group(), match.start())
            && plain.substring(0, match.start()).matches("(?s).*\\b(?:buoi|ca|hoc|tranh|lop|va|hoac) ");
    }

    private static boolean accented(String text, int start, String... forms) {
        for (String form : forms) {
            if (text.startsWith(form, start)) {
                return true;
            }
        }
        return false;
    }

    /** Keeps the length, so positions match the original text. */
    private static String withoutDiacritics(String text) {
        StringBuilder plain = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            plain.append(c == 'đ' ? 'd' : Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFD).charAt(0));
        }
        return plain.toString();
    }
}
