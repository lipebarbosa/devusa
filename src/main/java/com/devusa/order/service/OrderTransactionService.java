package com.devusa.order.service;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import com.devusa.catalog.domain.ProductVariant;
import com.devusa.catalog.repository.ProductVariantRepository;
import com.devusa.inventory.domain.InventoryItem;
import com.devusa.inventory.repository.InventoryRepository;
import com.devusa.order.domain.Order;
import com.devusa.order.domain.OrderItem;
import com.devusa.order.domain.OrderStatus;
import com.devusa.order.dto.OrderDtos;
import com.devusa.order.repository.OrderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Holds short, explicit transaction boundaries for Order persistence and Inventory locking,
 * ensuring no database transaction remains open during external payment gateway calls.
 */
@Service
public class OrderTransactionService {

    private final OrderRepository orderRepository;
    private final ProductVariantRepository variantRepository;
    private final InventoryRepository inventoryRepository;

    public OrderTransactionService(
            OrderRepository orderRepository,
            ProductVariantRepository variantRepository,
            InventoryRepository inventoryRepository
    ) {
        this.orderRepository = orderRepository;
        this.variantRepository = variantRepository;
        this.inventoryRepository = inventoryRepository;
    }

    @Transactional
    public OrderDtos.OrderResponse createOrderAndReserveStock(
            OrderDtos.CheckoutRequest request,
            UUID userId,
            String idempotencyKey
    ) {
        Map<UUID, Integer> requestedQuantities = new TreeMap<>();
        for (OrderDtos.CheckoutItemRequest itemReq : request.items()) {
            if (itemReq.quantity() <= 0) {
                throw new IllegalArgumentException("Quantidade deve ser maior que zero.");
            }
            requestedQuantities.merge(itemReq.variantId(), itemReq.quantity(), Integer::sum);
        }

        BigDecimal total = BigDecimal.ZERO;
        Order order = new Order(
                UUID.randomUUID(),
                userId,
                request.customerName().trim(),
                request.customerEmail().trim().toLowerCase(),
                BigDecimal.ZERO,
                idempotencyKey.trim()
        );

        for (Map.Entry<UUID, Integer> entry : requestedQuantities.entrySet()) {
            UUID variantId = entry.getKey();
            int quantity = entry.getValue();

            ProductVariant variant = variantRepository.findById(variantId)
                    .orElseThrow(() -> new IllegalArgumentException("Variante não encontrada: " + variantId));

            InventoryItem inventory = inventoryRepository.findByVariantIdForUpdate(variant.getId())
                    .orElseThrow(() -> new IllegalStateException("Item de estoque não cadastrado"));

            inventory.reserve(quantity);
            inventoryRepository.save(inventory);

            BigDecimal unitPrice = variant.getEffectivePrice();
            BigDecimal subtotal = unitPrice.multiply(BigDecimal.valueOf(quantity));
            total = total.add(subtotal);

            OrderItem orderItem = new OrderItem(
                    UUID.randomUUID(),
                    order,
                    variant.getId(),
                    variant.getProduct().getName(),
                    variant.getSku(),
                    unitPrice,
                    quantity
            );
            order.addItem(orderItem);
        }

        order.updateTotalAmount(total);
        Order saved = orderRepository.save(order);
        return OrderDtos.OrderResponse.from(saved);
    }

    @Transactional
    public OrderDtos.OrderResponse confirmOrderPaid(UUID orderId) {
        Order order = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido não encontrado: " + orderId));

        if (order.getStatus() == OrderStatus.PAGO) {
            return OrderDtos.OrderResponse.from(order);
        }

        order.transitionTo(OrderStatus.PAGO);
        commitInventoryReservations(order);
        return OrderDtos.OrderResponse.from(orderRepository.save(order));
    }

    @Transactional
    public OrderDtos.OrderResponse compensateOrderCancelled(UUID orderId) {
        Order order = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido não encontrado: " + orderId));

        if (order.getStatus() == OrderStatus.CANCELADO || order.getStatus() == OrderStatus.EXPIRADO) {
            return OrderDtos.OrderResponse.from(order);
        }

        order.transitionTo(OrderStatus.CANCELADO);
        releaseInventoryReservations(order);
        return OrderDtos.OrderResponse.from(orderRepository.save(order));
    }

    @Transactional
    public OrderDtos.OrderResponse advanceStatus(UUID orderId, OrderStatus nextStatus) {
        Order order = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido não encontrado"));

        order.transitionTo(nextStatus);

        if (nextStatus == OrderStatus.PAGO) {
            commitInventoryReservations(order);
        } else if (nextStatus == OrderStatus.CANCELADO || nextStatus == OrderStatus.EXPIRADO) {
            releaseInventoryReservations(order);
        }

        Order saved = orderRepository.save(order);
        return OrderDtos.OrderResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public OrderDtos.OrderResponse getOrder(UUID orderId) {
        Order order = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido não encontrado: " + orderId));
        return OrderDtos.OrderResponse.from(order);
    }

    @Transactional(readOnly = true)
    public String getOrderIdempotencyKey(UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido não encontrado: " + orderId));
        return order.getIdempotencyKey();
    }

    @Transactional(readOnly = true)
    public List<OrderDtos.OrderResponse> listRecentOrders() {
        return orderRepository.findTop10ByOrderByCreatedAtDesc().stream()
                .map(OrderDtos.OrderResponse::from)
                .toList();
    }

    private void commitInventoryReservations(Order order) {
        List<OrderItem> sortedItems = order.getItems().stream()
                .sorted(Comparator.comparing(OrderItem::getVariantId))
                .toList();
        for (OrderItem item : sortedItems) {
            InventoryItem inventory = inventoryRepository.findByVariantIdForUpdate(item.getVariantId())
                    .orElseThrow();
            inventory.commitReservation(item.getQuantity());
            inventoryRepository.save(inventory);
        }
    }

    private void releaseInventoryReservations(Order order) {
        List<OrderItem> sortedItems = order.getItems().stream()
                .sorted(Comparator.comparing(OrderItem::getVariantId))
                .toList();
        for (OrderItem item : sortedItems) {
            InventoryItem inventory = inventoryRepository.findByVariantIdForUpdate(item.getVariantId())
                    .orElseThrow();
            inventory.releaseReservation(item.getQuantity());
            inventoryRepository.save(inventory);
        }
    }
}
