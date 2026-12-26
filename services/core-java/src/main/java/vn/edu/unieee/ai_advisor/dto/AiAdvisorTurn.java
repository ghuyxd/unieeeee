package vn.edu.unieee.ai_advisor.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** One earlier question and the answer the student saw. */
public record AiAdvisorTurn(
    @NotBlank @Size(max = 2000) String question,
    @NotBlank @Size(max = 2000) String answer
) {
}
