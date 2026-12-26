package vn.edu.unieee.registration.dto;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What the authenticated student may register for in a term.
 *
 * @param holdCode ENROLLMENT_BLOCKED or TUITION_DEBT_EXCEEDED, null when nothing blocks the student
 * @param sections sections the student has access to, including those whose prerequisites are still missing
 */
public record MyRegistrationEligibilityResponse(String holdCode, List<Section> sections) {

    public record Section(long sectionId, String action, boolean prerequisitesMet) {
    }

    public Set<Long> registrableSectionIds() {
        return sections.stream()
            .filter(Section::prerequisitesMet)
            .map(Section::sectionId)
            .collect(Collectors.toUnmodifiableSet());
    }
}
