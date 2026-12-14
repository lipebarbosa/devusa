package com.devusa.order.controller;

import java.util.List;
import java.util.UUID;

import com.devusa.order.dto.OrderDtos;
import com.devusa.order.service.OrderService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping("/checkout")
    public ResponseEntity<OrderDtos.OrderResponse> checkout(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OrderDtos.CheckoutRequest request,
            Authentication authentication
    ) {
        UUID userId = extractAuthenticatedUserId(authentication);
        OrderDtos.OrderResponse response = orderService.checkout(request, userId, idempotencyKey);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/{id}/reconcile")
    public ResponseEntity<OrderDtos.OrderResponse> reconcile(@PathVariable UUID id) {
        return ResponseEntity.ok(orderService.reconcilePayment(id));
    }

    @PostMapping("/{id}/transition")
    public ResponseEntity<OrderDtos.OrderResponse> transition(
            @PathVariable UUID id,
            @Valid @RequestBody OrderDtos.TransitionRequest request
    ) {
        return ResponseEntity.ok(orderService.advanceStatus(id, request.nextStatus()));
    }

    @GetMapping("/{id}")
    public ResponseEntity<OrderDtos.OrderResponse> getOrder(@PathVariable UUID id) {
        return ResponseEntity.ok(orderService.getOrder(id));
    }

    @GetMapping("/recent")
    public ResponseEntity<List<OrderDtos.OrderResponse>> getRecentOrders() {
        return ResponseEntity.ok(orderService.listRecentOrders());
    }

    private UUID extractAuthenticatedUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof String principalStr && !"anonymousUser".equals(principalStr)) {
            try {
                return UUID.fromString(principalStr);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }
}
