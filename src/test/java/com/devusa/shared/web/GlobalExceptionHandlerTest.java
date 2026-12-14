package com.devusa.shared.web;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import com.devusa.shared.idempotency.IdempotencyConflictException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private GlobalExceptionHandler handler;

    @BeforeEach
    void setUp() {
        handler = new GlobalExceptionHandler();
    }

    @Test
    void shouldReturnConflictProblemDetailForIllegalState() {
        ProblemDetail problem = handler.handleIllegalState(new IllegalStateException("Transição inválida"));

        assertThat(problem.getStatus()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(problem.getTitle()).isEqualTo("Business Rule Conflict");
        assertThat(problem.getDetail()).isEqualTo("Transição inválida");
        assertThat(problem.getProperties()).containsEntry("code", "BUSINESS_CONFLICT");
    }

    @Test
    void shouldReturnUnauthorizedProblemDetailForBadCredentials() {
        ProblemDetail problem = handler.handleBadCredentials(new BadCredentialsException("Credenciais inválidas."));

        assertThat(problem.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED.value());
        assertThat(problem.getProperties()).containsEntry("code", "UNAUTHORIZED");
    }

    @Test
    void shouldReturnForbiddenProblemDetailForAccessDenied() {
        ProblemDetail problem = handler.handleAccessDenied(new AccessDeniedException("Denied"));

        assertThat(problem.getStatus()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(problem.getProperties()).containsEntry("code", "FORBIDDEN");
    }

    @Test
    void shouldReturnConflictProblemDetailForIdempotencyConflict() {
        ProblemDetail problem = handler.handleIdempotencyConflict(
                new IdempotencyConflictException("Payload divergente")
        );

        assertThat(problem.getStatus()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(problem.getProperties()).containsEntry("code", "IDEMPOTENCY_CONFLICT");
    }

    @Test
    void shouldReturnCustomProblemDetailForBusinessProblem() {
        UUID orderId = UUID.randomUUID();
        BusinessProblemException ex = new BusinessProblemException(
                HttpStatus.GATEWAY_TIMEOUT,
                "Payment Gateway Timeout",
                "PAYMENT_TIMEOUT",
                URI.create("https://devusa.dev/errors/payment"),
                "Timeout no gateway",
                Map.of("orderId", orderId.toString(), "orderStatus", "AGUARDANDO_PAGAMENTO")
        );

        ProblemDetail problem = handler.handleBusinessProblem(ex);

        assertThat(problem.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT.value());
        assertThat(problem.getProperties())
                .containsEntry("code", "PAYMENT_TIMEOUT")
                .containsEntry("orderId", orderId.toString())
                .containsEntry("orderStatus", "AGUARDANDO_PAGAMENTO");
    }
}

