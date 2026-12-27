package com.careclaim.common.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

class ApiExceptionHandlerTest {
    @Test
    void reportsFieldErrorsWithoutEchoingRejectedValues() throws NoSuchMethodException {
        var errors = new BeanPropertyBindingResult(new Object(), "request");
        errors.addError(new FieldError("request", "email", "rejected-input", false,
            null, null, "must be a valid email"));
        var method = ApiExceptionHandlerTest.class.getDeclaredMethod("sample", String.class);
        var exception = new MethodArgumentNotValidException(new MethodParameter(method, 0), errors);

        var problem = new ApiExceptionHandler().invalidRequest(exception);

        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getProperties()).containsEntry("code", "VALIDATION_FAILED");
        assertThat(problem.getProperties().get("fields")).isEqualTo(
            java.util.Map.of("email", "must be a valid email"));
        assertThat(problem.toString()).doesNotContain("rejected-input");
    }

    private static void sample(String request) {}
}
