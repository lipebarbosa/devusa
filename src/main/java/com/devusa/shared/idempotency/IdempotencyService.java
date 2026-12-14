package com.devusa.shared.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Provides atomic, database-backed idempotency scoped by user, operation, and key.
 */
@Service
public class IdempotencyService {

    private final IdempotencyRepository repository;
    private final TransactionTemplate requiresNewTx;

    public IdempotencyService(IdempotencyRepository repository, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public sealed interface AcquireResult permits AcquireResult.Acquired, AcquireResult.Replay {
        record Acquired(UUID recordId) implements AcquireResult {}
        record Replay(UUID resourceId, int httpStatus, String responseBody) implements AcquireResult {}
    }

    public AcquireResult acquire(String userScope, String operation, String idempotencyKey, String canonicalPayload) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Cabeçalho Idempotency-Key é obrigatório.");
        }
        String normalizedKey = idempotencyKey.trim();
        if (normalizedKey.length() > 100) {
            throw new IllegalArgumentException("Cabeçalho Idempotency-Key deve ter no máximo 100 caracteres.");
        }

        String requestHash = sha256Hex(canonicalPayload);

        try {
            UUID recordId = requiresNewTx.execute(status -> {
                IdempotencyRecord record = new IdempotencyRecord(
                        UUID.randomUUID(),
                        userScope,
                        operation,
                        normalizedKey,
                        requestHash
                );
                return repository.saveAndFlush(record).getId();
            });
            return new AcquireResult.Acquired(recordId);
        } catch (DataIntegrityViolationException ex) {
            IdempotencyRecord existing = requiresNewTx.execute(status ->
                    repository.findByUserScopeAndOperationAndIdempotencyKey(userScope, operation, normalizedKey)
                            .orElseThrow(() -> ex)
            );
            if (!existing.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException(
                        "Idempotency-Key já foi utilizada com um payload diferente."
                );
            }
            if (existing.getStatus() == IdempotencyStatus.IN_PROGRESS) {
                throw new IdempotencyConflictException(
                        "Requisição com esta Idempotency-Key já está em processamento."
                );
            }
            return new AcquireResult.Replay(
                    existing.getResourceId(),
                    existing.getHttpStatus(),
                    existing.getResponseBody()
            );
        }
    }

    public void markCompleted(UUID recordId, UUID resourceId, int httpStatus, String responseBody) {
        requiresNewTx.executeWithoutResult(status -> {
            IdempotencyRecord record = repository.findById(recordId)
                    .orElseThrow(() -> new IllegalStateException("Registro de idempotência não encontrado: " + recordId));
            record.markCompleted(resourceId, httpStatus, responseBody);
            repository.save(record);
        });
    }

    public void releaseOnFailure(UUID recordId) {
        requiresNewTx.executeWithoutResult(status -> repository.deleteById(recordId));
    }

    public static String resolveUserScope(UUID userId, String fallbackIdentifier) {
        if (userId != null) {
            return userId.toString();
        }
        if (fallbackIdentifier != null && !fallbackIdentifier.isBlank()) {
            return "ANON:" + fallbackIdentifier.trim().toLowerCase();
        }
        return "ANONYMOUS";
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Algoritmo SHA-256 indisponível", e);
        }
    }
}
