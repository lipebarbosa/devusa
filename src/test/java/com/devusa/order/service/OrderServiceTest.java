package com.devusa.order.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.devusa.order.domain.OrderStatus;
import com.devusa.order.dto.OrderDtos;
import com.devusa.order.port.PaymentGateway;
import com.devusa.order.port.PaymentGateway.PaymentCommand;
import com.devusa.order.port.PaymentGateway.PaymentResult;
import com.devusa.shared.idempotency.IdempotencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    private OrderTransactionService orderTransactionService;

    @Mock
    private PaymentGateway paymentGateway;

    @Mock
    private IdempotencyService idempotencyService;

    private OrderService orderService;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(orderTransactionService, paymentGateway, idempotencyService);
    }

    @Test
    void shouldConfirmOrderWhenGatewayApproves() {
        UUID orderId = UUID.randomUUID();
        UUID recordId = UUID.randomUUID();
        OrderDtos.CheckoutRequest request = sampleRequest();
        OrderDtos.OrderResponse pending = sampleOrder(orderId, OrderStatus.AGUARDANDO_PAGAMENTO);
        OrderDtos.OrderResponse paid = sampleOrder(orderId, OrderStatus.PAGO);

        when(idempotencyService.acquire(anyString(), eq("CHECKOUT"), eq("key-ok"), anyString()))
                .thenReturn(new IdempotencyService.AcquireResult.Acquired(recordId));
        when(orderTransactionService.createOrderAndReserveStock(request, null, "key-ok")).thenReturn(pending);
        when(paymentGateway.charge(any(PaymentCommand.class))).thenReturn(PaymentResult.approved("gw-1"));
        when(orderTransactionService.confirmOrderPaid(orderId)).thenReturn(paid);

        OrderDtos.OrderResponse result = orderService.checkout(request, null, "key-ok");

        assertThat(result.status()).isEqualTo(OrderStatus.PAGO);
        verify(orderTransactionService, never()).compensateOrderCancelled(any());
        verify(idempotencyService).markCompleted(recordId, orderId, 201, "OK");
    }

    @Test
    void shouldCompensateOrderWhenGatewayDeclines() {
        UUID orderId = UUID.randomUUID();
        UUID recordId = UUID.randomUUID();
        OrderDtos.CheckoutRequest request = sampleRequest();
        OrderDtos.OrderResponse pending = sampleOrder(orderId, OrderStatus.AGUARDANDO_PAGAMENTO);
        OrderDtos.OrderResponse cancelled = sampleOrder(orderId, OrderStatus.CANCELADO);

        when(idempotencyService.acquire(anyString(), eq("CHECKOUT"), eq("key-dec"), anyString()))
                .thenReturn(new IdempotencyService.AcquireResult.Acquired(recordId));
        when(orderTransactionService.createOrderAndReserveStock(request, null, "key-dec")).thenReturn(pending);
        when(paymentGateway.charge(any(PaymentCommand.class))).thenReturn(PaymentResult.declined("Sem limite"));
        when(orderTransactionService.compensateOrderCancelled(orderId)).thenReturn(cancelled);

        assertThatThrownBy(() -> orderService.checkout(request, null, "key-dec"))
                .isInstanceOf(PaymentProcessingException.class)
                .satisfies(ex -> {
                    PaymentProcessingException ppe = (PaymentProcessingException) ex;
                    assertThat(ppe.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ppe.getOrderStatus()).isEqualTo(OrderStatus.CANCELADO);
                });

        verify(orderTransactionService, never()).confirmOrderPaid(any());
        verify(idempotencyService).markCompleted(eq(recordId), eq(orderId), eq(422), anyString());
    }

    @Test
    void shouldNotCancelOrderOnGatewayTimeoutAndShouldReconcileLater() {
        UUID orderId = UUID.randomUUID();
        UUID recordId = UUID.randomUUID();
        OrderDtos.CheckoutRequest request = sampleRequest();
        OrderDtos.OrderResponse pending = sampleOrder(orderId, OrderStatus.AGUARDANDO_PAGAMENTO);
        OrderDtos.OrderResponse paid = sampleOrder(orderId, OrderStatus.PAGO);

        when(idempotencyService.acquire(anyString(), eq("CHECKOUT"), eq("key-to"), anyString()))
                .thenReturn(new IdempotencyService.AcquireResult.Acquired(recordId));
        when(orderTransactionService.createOrderAndReserveStock(request, null, "key-to")).thenReturn(pending);
        when(paymentGateway.charge(any(PaymentCommand.class))).thenThrow(new RuntimeException("Socket timeout"));

        assertThatThrownBy(() -> orderService.checkout(request, null, "key-to"))
                .isInstanceOf(PaymentProcessingException.class)
                .satisfies(ex -> {
                    PaymentProcessingException ppe = (PaymentProcessingException) ex;
                    assertThat(ppe.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
                    assertThat(ppe.getOrderStatus()).isEqualTo(OrderStatus.AGUARDANDO_PAGAMENTO);
                });

        verify(orderTransactionService, never()).compensateOrderCancelled(any());
        verify(orderTransactionService, never()).confirmOrderPaid(any());
        verify(idempotencyService).markCompleted(eq(recordId), eq(orderId), eq(504), anyString());

        when(orderTransactionService.getOrder(orderId)).thenReturn(pending);
        when(orderTransactionService.getOrderIdempotencyKey(orderId)).thenReturn("key-to");
        when(paymentGateway.checkStatus(orderId, "key-to")).thenReturn(PaymentResult.approved("gw-reconciled"));
        when(orderTransactionService.confirmOrderPaid(orderId)).thenReturn(paid);

        OrderDtos.OrderResponse reconciled = orderService.reconcilePayment(orderId);
        assertThat(reconciled.status()).isEqualTo(OrderStatus.PAGO);
    }

    @Test
    void shouldReplaySuccessWithoutCallingTransactionOrGateway() {
        UUID orderId = UUID.randomUUID();
        OrderDtos.CheckoutRequest request = sampleRequest();
        OrderDtos.OrderResponse paid = sampleOrder(orderId, OrderStatus.PAGO);

        when(idempotencyService.acquire(anyString(), eq("CHECKOUT"), eq("key-rep"), anyString()))
                .thenReturn(new IdempotencyService.AcquireResult.Replay(orderId, 201, "OK"));
        when(orderTransactionService.getOrder(orderId)).thenReturn(paid);

        OrderDtos.OrderResponse result = orderService.checkout(request, null, "key-rep");

        assertThat(result.id()).isEqualTo(orderId);
        verify(orderTransactionService, never()).createOrderAndReserveStock(any(), any(), any());
        verify(paymentGateway, never()).charge(any());
    }

    private OrderDtos.CheckoutRequest sampleRequest() {
        return new OrderDtos.CheckoutRequest(
                "Felipe",
                "felipe@devusa.com",
                List.of(new OrderDtos.CheckoutItemRequest(UUID.randomUUID(), 2))
        );
    }

    private OrderDtos.OrderResponse sampleOrder(UUID orderId, OrderStatus status) {
        return new OrderDtos.OrderResponse(
                orderId,
                "Felipe",
                "felipe@devusa.com",
                status,
                new BigDecimal("200.00"),
                Instant.now(),
                List.of()
        );
    }
}
