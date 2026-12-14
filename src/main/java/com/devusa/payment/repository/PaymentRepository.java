package com.devusa.payment.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.devusa.payment.domain.Payment;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByOrderIdAndIdempotencyKey(UUID orderId, String idempotencyKey);

    List<Payment> findByOrderIdOrderByCreatedAtDesc(UUID orderId);
}
