package vn.edu.unieee.ai_advisor.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** @param informational true when the summary answers a question and no schedule was expected */
public record AiAdvisorScheduleSuggestionResponse(
    UUID termId,
    String summary,
    List<String> recommendedCourseCodes,
    List<ScheduleOptionResponse> scheduleOptions,
    int filteredOutOptionCount,
    boolean fallbackUsed,
    boolean informational,
    List<String> guardrailWarnings,
    String disclaimer,
    Instant generatedAt
) {
}
