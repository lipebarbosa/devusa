package com.devusa.order.service;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import com.devusa.order.domain.OrderStatus;
import com.devusa.shared.web.BusinessProblemException;
import org.springframework.http.HttpStatus;

public class PaymentProcessingException extends BusinessProblemException {

    private final UUID orderId;
    private final OrderStatus orderStatus;
    private final String paymentOutcome;

    public PaymentProcessingException(
            HttpStatus status,
            String title,
            String code,
            UUID orderId,
            OrderStatus orderStatus,
            String paymentOutcome,
            String detail
    ) {
        super(
                status,
                title,
                code,
                URI.create("https://devusa.dev/errors/payment"),
                detail,
                Map.of(
                        "orderId", orderId.toString(),
                        "orderStatus", orderStatus.name(),
                        "paymentOutcome", paymentOutcome
                )
        );
        this.orderId = orderId;
        this.orderStatus = orderStatus;
        this.paymentOutcome = paymentOutcome;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public OrderStatus getOrderStatus() {
        return orderStatus;
    }

    public String getPaymentOutcome() {
        return paymentOutcome;
    }

    public String serializeForIdempotency() {
        String safeDetail = getMessage() != null ? getMessage().replace("\n", " ").replace("::", ":") : "";
        return String.join("::", getCode(), orderStatus.name(), paymentOutcome, safeDetail);
    }

    public static PaymentProcessingException fromSerialized(UUID orderId, int httpStatus, String payload) {
        String[] parts = payload.split("::", 4);
        String code = parts.length > 0 ? parts[0] : "PAYMENT_ERROR";
        OrderStatus orderStatus = parts.length > 1 ? OrderStatus.valueOf(parts[1]) : OrderStatus.AGUARDANDO_PAGAMENTO;
        String outcome = parts.length > 2 ? parts[2] : "UNKNOWN";
        String detail = parts.length > 3 ? parts[3] : "Falha no pagamento";
        HttpStatus status = HttpStatus.resolve(httpStatus);
        if (status == null) {
            status = HttpStatus.UNPROCESSABLE_ENTITY;
        }
        String title = switch (status) {
            case GATEWAY_TIMEOUT -> "Payment Gateway Timeout";
            case SERVICE_UNAVAILABLE -> "Payment Gateway Unavailable";
            default -> "Payment Declined";
        };
        return new PaymentProcessingException(status, title, code, orderId, orderStatus, outcome, detail);
    }
}
