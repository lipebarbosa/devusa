package com.devusa.order.service;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import com.devusa.order.domain.OrderStatus;
import com.devusa.order.dto.OrderDtos;
import com.devusa.order.port.PaymentGateway;
import com.devusa.shared.idempotency.IdempotencyService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Orchestrates the multi-step checkout saga:
 * 1) Acquire idempotency lock & persist order + stock reservation (Transaction 1)
 * 2) Invoke PaymentGateway outside any open database transaction
 * 3) Confirm payment (PAGO + commit reservation) or compensate (CANCELADO + release reservation),
 *    preserving reservation when gateway outcome is ambiguous (TIMEOUT).
 */
@Service
public class OrderService {

    private static final String OPERATION_CHECKOUT = "CHECKOUT";

    private final OrderTransactionService orderTransactionService;
    private final PaymentGateway paymentGateway;
    private final IdempotencyService idempotencyService;

    public OrderService(
            OrderTransactionService orderTransactionService,
            PaymentGateway paymentGateway,
            IdempotencyService idempotencyService
    ) {
        this.orderTransactionService = orderTransactionService;
        this.paymentGateway = paymentGateway;
        this.idempotencyService = idempotencyService;
    }

    public OrderDtos.OrderResponse checkout(OrderDtos.CheckoutRequest request, UUID userId, String idempotencyKey) {
        String userScope = IdempotencyService.resolveUserScope(userId, request.customerEmail());
        String canonicalPayload = buildCanonicalCheckoutPayload(request);

        IdempotencyService.AcquireResult acquisition = idempotencyService.acquire(
                userScope,
                OPERATION_CHECKOUT,
                idempotencyKey,
                canonicalPayload
        );

        if (acquisition instanceof IdempotencyService.AcquireResult.Replay replay) {
            if (replay.httpStatus() == HttpStatus.CREATED.value()) {
                return orderTransactionService.getOrder(replay.resourceId());
            }
            throw PaymentProcessingException.fromSerialized(
                    replay.resourceId(),
                    replay.httpStatus(),
                    replay.responseBody()
            );
        }

        UUID idempotencyRecordId = ((IdempotencyService.AcquireResult.Acquired) acquisition).recordId();

        // Transação 1: criar pedido AGUARDANDO_PAGAMENTO e reservar estoque
        OrderDtos.OrderResponse createdOrder;
        try {
            createdOrder = orderTransactionService.createOrderAndReserveStock(request, userId, idempotencyKey);
        } catch (RuntimeException ex) {
            idempotencyService.releaseOnFailure(idempotencyRecordId);
            throw ex;
        }

        // Chamada externa ao gateway — SEM transação de banco aberta
        PaymentGateway.PaymentResult paymentResult = invokeGatewaySafely(createdOrder, idempotencyKey.trim());

        // Transação 2: confirmar ou compensar conforme resultado
        return switch (paymentResult.outcome()) {
            case APPROVED -> {
                OrderDtos.OrderResponse paidOrder = orderTransactionService.confirmOrderPaid(createdOrder.id());
                idempotencyService.markCompleted(
                        idempotencyRecordId,
                        paidOrder.id(),
                        HttpStatus.CREATED.value(),
                        "OK"
                );
                yield paidOrder;
            }
            case DECLINED -> {
                OrderDtos.OrderResponse cancelledOrder = orderTransactionService.compensateOrderCancelled(createdOrder.id());
                PaymentProcessingException ex = new PaymentProcessingException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "Payment Declined",
                        "PAYMENT_DECLINED",
                        cancelledOrder.id(),
                        cancelledOrder.status(),
                        "DECLINED",
                        paymentResult.failureReason() != null
                                ? paymentResult.failureReason()
                                : "Pagamento recusado pelo gateway."
                );
                idempotencyService.markCompleted(
                        idempotencyRecordId,
                        cancelledOrder.id(),
                        HttpStatus.UNPROCESSABLE_ENTITY.value(),
                        ex.serializeForIdempotency()
                );
                throw ex;
            }
            case UNAVAILABLE -> {
                OrderDtos.OrderResponse cancelledOrder = orderTransactionService.compensateOrderCancelled(createdOrder.id());
                PaymentProcessingException ex = new PaymentProcessingException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "Payment Gateway Unavailable",
                        "PAYMENT_UNAVAILABLE",
                        cancelledOrder.id(),
                        cancelledOrder.status(),
                        "UNAVAILABLE",
                        paymentResult.failureReason() != null
                                ? paymentResult.failureReason()
                                : "Gateway de pagamento indisponível no momento."
                );
                idempotencyService.markCompleted(
                        idempotencyRecordId,
                        cancelledOrder.id(),
                        HttpStatus.SERVICE_UNAVAILABLE.value(),
                        ex.serializeForIdempotency()
                );
                throw ex;
            }
            case TIMEOUT -> {
                // Ambiguidade: pagamento pode ter sido processado pelo gateway sem resposta recebida.
                // Mantemos o pedido em AGUARDANDO_PAGAMENTO e NÃO liberamos a reserva de estoque até reconciliação/expiração.
                PaymentProcessingException ex = new PaymentProcessingException(
                        HttpStatus.GATEWAY_TIMEOUT,
                        "Payment Gateway Timeout",
                        "PAYMENT_TIMEOUT",
                        createdOrder.id(),
                        createdOrder.status(),
                        "TIMEOUT",
                        paymentResult.failureReason() != null
                                ? paymentResult.failureReason()
                                : "Timeout ao aguardar resposta do gateway; reserva mantida para reconciliação."
                );
                idempotencyService.markCompleted(
                        idempotencyRecordId,
                        createdOrder.id(),
                        HttpStatus.GATEWAY_TIMEOUT.value(),
                        ex.serializeForIdempotency()
                );
                throw ex;
            }
        };
    }

    public OrderDtos.OrderResponse reconcilePayment(UUID orderId) {
        OrderDtos.OrderResponse current = orderTransactionService.getOrder(orderId);
        if (current.status() != OrderStatus.AGUARDANDO_PAGAMENTO) {
            return current;
        }

        String idempotencyKey = orderTransactionService.getOrderIdempotencyKey(orderId);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalStateException("Pedido não possui Idempotency-Key associada para reconciliação.");
        }

        // Chamada externa sem transação aberta
        PaymentGateway.PaymentResult result = paymentGateway.checkStatus(orderId, idempotencyKey);

        return switch (result.outcome()) {
            case APPROVED -> orderTransactionService.confirmOrderPaid(orderId);
            case DECLINED, UNAVAILABLE -> orderTransactionService.compensateOrderCancelled(orderId);
            case TIMEOUT -> throw new PaymentProcessingException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "Payment Gateway Timeout",
                    "PAYMENT_TIMEOUT",
                    current.id(),
                    current.status(),
                    "TIMEOUT",
                    "Status do pagamento ainda ambíguo no gateway."
            );
        };
    }

    public OrderDtos.OrderResponse advanceStatus(UUID orderId, OrderStatus nextStatus) {
        return orderTransactionService.advanceStatus(orderId, nextStatus);
    }

    public OrderDtos.OrderResponse getOrder(UUID orderId) {
        return orderTransactionService.getOrder(orderId);
    }

    public List<OrderDtos.OrderResponse> listRecentOrders() {
        return orderTransactionService.listRecentOrders();
    }

    private PaymentGateway.PaymentResult invokeGatewaySafely(OrderDtos.OrderResponse createdOrder, String idempotencyKey) {
        try {
            return paymentGateway.charge(new PaymentGateway.PaymentCommand(
                    createdOrder.id(),
                    createdOrder.totalAmount(),
                    createdOrder.customerEmail(),
                    idempotencyKey
            ));
        } catch (RuntimeException ex) {
            return PaymentGateway.PaymentResult.timeout(
                    "Falha de comunicação/timeout com gateway de pagamento: " + ex.getMessage()
            );
        }
    }

    private String buildCanonicalCheckoutPayload(OrderDtos.CheckoutRequest request) {
        String itemsSignature = request.items().stream()
                .sorted(Comparator.comparing(OrderDtos.CheckoutItemRequest::variantId))
                .map(i -> i.variantId() + ":" + i.quantity())
                .collect(Collectors.joining(","));
        return request.customerName().trim()
                + "|" + request.customerEmail().trim().toLowerCase()
                + "|" + itemsSignature;
    }
}
