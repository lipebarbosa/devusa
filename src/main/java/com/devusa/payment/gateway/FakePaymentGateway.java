package com.devusa.payment.gateway;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.devusa.order.port.PaymentGateway;
import com.devusa.payment.domain.Payment;
import com.devusa.payment.domain.PaymentStatus;
import com.devusa.payment.repository.PaymentRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Simulated payment gateway adapter supporting configurable outcomes
 * (approval, decline, gateway unavailability, and ambiguous timeout)
 * plus status reconciliation and gateway-level idempotency per order/key.
 */
@Component
public class FakePaymentGateway implements PaymentGateway {

    private record SimulationConfig(
            PaymentOutcome chargeOutcome,
            String failureReason,
            PaymentOutcome timeoutResolutionOutcome,
            String timeoutResolutionReason
    ) {
        static SimulationConfig defaultApprove() {
            return new SimulationConfig(PaymentOutcome.APPROVED, null, PaymentOutcome.DECLINED, "Pagamento não localizado após timeout");
        }
    }

    private final PaymentRepository paymentRepository;
    private final AtomicReference<SimulationConfig> config = new AtomicReference<>(SimulationConfig.defaultApprove());
    private final AtomicInteger externalChargeAttempts = new AtomicInteger(0);
    private volatile Boolean lastChargeHadActiveTransaction;

    public FakePaymentGateway(PaymentRepository paymentRepository) {
        this.paymentRepository = paymentRepository;
    }

    @Override
    public PaymentResult charge(PaymentCommand command) {
        this.lastChargeHadActiveTransaction = TransactionSynchronizationManager.isActualTransactionActive();
        Optional<Payment> existing = paymentRepository.findByOrderIdAndIdempotencyKey(
                command.orderId(),
                command.idempotencyKey()
        );
        if (existing.isPresent() && existing.get().getStatus() != PaymentStatus.PENDENTE) {
            return toResult(existing.get());
        }

        Payment payment = existing.orElseGet(() -> paymentRepository.save(
                new Payment(UUID.randomUUID(), command.orderId(), command.idempotencyKey(), command.amount())
        ));

        externalChargeAttempts.incrementAndGet();
        SimulationConfig current = config.get();

        switch (current.chargeOutcome()) {
            case APPROVED -> payment.markApproved("gw-tx-" + UUID.randomUUID());
            case DECLINED -> payment.markDeclined(current.failureReason());
            case UNAVAILABLE -> payment.markUnavailable(current.failureReason());
            case TIMEOUT -> payment.markTimeout(current.failureReason());
        }

        Payment saved = paymentRepository.save(payment);
        return toResult(saved);
    }

    @Override
    public PaymentResult checkStatus(UUID orderId, String idempotencyKey) {
        Payment payment = paymentRepository.findByOrderIdAndIdempotencyKey(orderId, idempotencyKey)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Tentativa de pagamento não encontrada para o pedido: " + orderId
                ));

        if (payment.getStatus() != PaymentStatus.TIMEOUT_AMBIGUO) {
            return toResult(payment);
        }

        SimulationConfig current = config.get();
        if (current.timeoutResolutionOutcome() == PaymentOutcome.APPROVED) {
            payment.markApproved("gw-tx-reconciled-" + UUID.randomUUID());
        } else if (current.timeoutResolutionOutcome() == PaymentOutcome.UNAVAILABLE) {
            payment.markUnavailable(current.timeoutResolutionReason());
        } else if (current.timeoutResolutionOutcome() == PaymentOutcome.TIMEOUT) {
            return toResult(payment);
        } else {
            payment.markDeclined(current.timeoutResolutionReason());
        }

        return toResult(paymentRepository.save(payment));
    }

    public void willApprove() {
        config.set(SimulationConfig.defaultApprove());
    }

    public void willDecline(String reason) {
        config.set(new SimulationConfig(
                PaymentOutcome.DECLINED,
                reason != null ? reason : "Pagamento recusado pelo gateway",
                PaymentOutcome.DECLINED,
                reason
        ));
    }

    public void willBeUnavailable(String reason) {
        config.set(new SimulationConfig(
                PaymentOutcome.UNAVAILABLE,
                reason != null ? reason : "Gateway de pagamento indisponível",
                PaymentOutcome.DECLINED,
                reason
        ));
    }

    public void willTimeout(String reason) {
        SimulationConfig current = config.get();
        config.set(new SimulationConfig(
                PaymentOutcome.TIMEOUT,
                reason != null ? reason : "Timeout aguardando resposta do gateway",
                current.timeoutResolutionOutcome(),
                current.timeoutResolutionReason()
        ));
    }

    public void willResolveTimeoutAs(PaymentOutcome outcome, String reason) {
        SimulationConfig current = config.get();
        config.set(new SimulationConfig(
                current.chargeOutcome(),
                current.failureReason(),
                outcome,
                reason != null ? reason : "Status reconciliado com o gateway"
        ));
    }

    public void reset() {
        config.set(SimulationConfig.defaultApprove());
        externalChargeAttempts.set(0);
        lastChargeHadActiveTransaction = null;
    }

    public int getExternalChargeAttempts() {
        return externalChargeAttempts.get();
    }

    public Boolean getLastChargeHadActiveTransaction() {
        return lastChargeHadActiveTransaction;
    }

    private PaymentResult toResult(Payment payment) {
        return switch (payment.getStatus()) {
            case APROVADO -> PaymentResult.approved(payment.getGatewayTransactionId());
            case RECUSADO -> PaymentResult.declined(payment.getFailureReason());
            case FALHA_COMUNICACAO -> PaymentResult.unavailable(payment.getFailureReason());
            case TIMEOUT_AMBIGUO, PENDENTE -> PaymentResult.timeout(payment.getFailureReason());
        };
    }
}
