package com.devusa.payment.gateway;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import com.devusa.order.port.PaymentGateway.PaymentCommand;
import com.devusa.order.port.PaymentGateway.PaymentOutcome;
import com.devusa.order.port.PaymentGateway.PaymentResult;
import com.devusa.payment.domain.Payment;
import com.devusa.payment.domain.PaymentStatus;
import com.devusa.payment.repository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FakePaymentGatewayTest {

    @Mock
    private PaymentRepository paymentRepository;

    private FakePaymentGateway gateway;

    @BeforeEach
    void setUp() {
        gateway = new FakePaymentGateway(paymentRepository);
    }

    @Test
    void shouldApproveByDefaultAndPersistGatewayTransactionId() {
        UUID orderId = UUID.randomUUID();
        when(paymentRepository.findByOrderIdAndIdempotencyKey(orderId, "key-1")).thenReturn(Optional.empty());
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentResult result = gateway.charge(new PaymentCommand(orderId, new BigDecimal("199.90"), "cli@devusa.com", "key-1"));

        assertThat(result.outcome()).isEqualTo(PaymentOutcome.APPROVED);
        assertThat(result.gatewayTransactionId()).startsWith("gw-tx-");
        assertThat(gateway.getExternalChargeAttempts()).isEqualTo(1);
    }

    @Test
    void shouldReturnStoredResultWithoutChargingAgainWhenAlreadyProcessed() {
        UUID orderId = UUID.randomUUID();
        Payment existing = new Payment(UUID.randomUUID(), orderId, "key-1", new BigDecimal("100.00"));
        existing.markApproved("gw-tx-existing");
        when(paymentRepository.findByOrderIdAndIdempotencyKey(orderId, "key-1")).thenReturn(Optional.of(existing));

        PaymentResult result = gateway.charge(new PaymentCommand(orderId, new BigDecimal("100.00"), "cli@devusa.com", "key-1"));

        assertThat(result.outcome()).isEqualTo(PaymentOutcome.APPROVED);
        assertThat(result.gatewayTransactionId()).isEqualTo("gw-tx-existing");
        assertThat(gateway.getExternalChargeAttempts()).isZero();
        verify(paymentRepository, never()).save(any());
    }

    @Test
    void shouldDeclineWhenConfigured() {
        UUID orderId = UUID.randomUUID();
        gateway.willDecline("Saldo insuficiente");
        when(paymentRepository.findByOrderIdAndIdempotencyKey(orderId, "key-2")).thenReturn(Optional.empty());
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentResult result = gateway.charge(new PaymentCommand(orderId, new BigDecimal("99.90"), "cli@devusa.com", "key-2"));

        assertThat(result.outcome()).isEqualTo(PaymentOutcome.DECLINED);
        assertThat(result.failureReason()).isEqualTo("Saldo insuficiente");
    }

    @Test
    void shouldMarkTimeoutAndReconcileToApprovedWhenConfigured() {
        UUID orderId = UUID.randomUUID();
        gateway.willTimeout("Read timeout");
        when(paymentRepository.findByOrderIdAndIdempotencyKey(orderId, "key-3")).thenReturn(Optional.empty());
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentResult initial = gateway.charge(new PaymentCommand(orderId, new BigDecimal("99.90"), "cli@devusa.com", "key-3"));
        assertThat(initial.outcome()).isEqualTo(PaymentOutcome.TIMEOUT);
        assertThat(initial.isAmbiguous()).isTrue();

        Payment timedOut = new Payment(UUID.randomUUID(), orderId, "key-3", new BigDecimal("99.90"));
        timedOut.markTimeout("Read timeout");
        when(paymentRepository.findByOrderIdAndIdempotencyKey(orderId, "key-3")).thenReturn(Optional.of(timedOut));
        gateway.willResolveTimeoutAs(PaymentOutcome.APPROVED, "Confirmado na reconciliação");

        PaymentResult reconciled = gateway.checkStatus(orderId, "key-3");
        assertThat(reconciled.outcome()).isEqualTo(PaymentOutcome.APPROVED);
        assertThat(timedOut.getStatus()).isEqualTo(PaymentStatus.APROVADO);
    }
}
