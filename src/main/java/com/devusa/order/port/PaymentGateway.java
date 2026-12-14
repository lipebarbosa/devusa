package com.devusa.order.port;

import java.math.BigDecimal;
import java.util.UUID;

public interface PaymentGateway {

    PaymentResult charge(PaymentCommand command);

    PaymentResult checkStatus(UUID orderId, String idempotencyKey);

    record PaymentCommand(
            UUID orderId,
            BigDecimal amount,
            String customerEmail,
            String idempotencyKey
    ) {}

    enum PaymentOutcome {
        APPROVED,
        DECLINED,
        UNAVAILABLE,
        TIMEOUT
    }

    record PaymentResult(
            PaymentOutcome outcome,
            String gatewayTransactionId,
            String failureReason
    ) {
        public static PaymentResult approved(String gatewayTransactionId) {
            return new PaymentResult(PaymentOutcome.APPROVED, gatewayTransactionId, null);
        }

        public static PaymentResult declined(String reason) {
            return new PaymentResult(PaymentOutcome.DECLINED, null, reason);
        }

        public static PaymentResult unavailable(String reason) {
            return new PaymentResult(PaymentOutcome.UNAVAILABLE, null, reason);
        }

        public static PaymentResult timeout(String reason) {
            return new PaymentResult(PaymentOutcome.TIMEOUT, null, reason);
        }

        public boolean isApproved() {
            return outcome == PaymentOutcome.APPROVED;
        }

        public boolean isAmbiguous() {
            return outcome == PaymentOutcome.TIMEOUT;
        }
    }
}
