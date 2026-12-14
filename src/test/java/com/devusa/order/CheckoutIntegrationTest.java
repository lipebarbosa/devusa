package com.devusa.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.devusa.catalog.domain.Category;
import com.devusa.catalog.domain.Product;
import com.devusa.catalog.domain.ProductVariant;
import com.devusa.catalog.repository.CategoryRepository;
import com.devusa.catalog.repository.ProductRepository;
import com.devusa.catalog.repository.ProductVariantRepository;
import com.devusa.identity.domain.Role;
import com.devusa.identity.domain.User;
import com.devusa.identity.security.JwtService;
import com.devusa.inventory.domain.InventoryItem;
import com.devusa.inventory.repository.InventoryRepository;
import com.devusa.order.domain.Order;
import com.devusa.order.domain.OrderStatus;
import com.devusa.order.dto.OrderDtos;
import com.devusa.order.port.PaymentGateway.PaymentOutcome;
import com.devusa.order.repository.OrderRepository;
import com.devusa.payment.domain.Payment;
import com.devusa.payment.domain.PaymentStatus;
import com.devusa.payment.gateway.FakePaymentGateway;
import com.devusa.payment.repository.PaymentRepository;
import com.devusa.shared.idempotency.IdempotencyRepository;
import com.devusa.support.PostgresIntegrationSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
class CheckoutIntegrationTest extends PostgresIntegrationSupport {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private FakePaymentGateway fakePaymentGateway;

    @Autowired
    private CategoryRepository categoryRepository;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private ProductVariantRepository variantRepository;

    @Autowired
    private InventoryRepository inventoryRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private IdempotencyRepository idempotencyRepository;

    @Autowired
    private JwtService jwtService;

    private UUID variantId;

    @BeforeEach
    void setUp() {
        fakePaymentGateway.reset();
        paymentRepository.deleteAll();
        idempotencyRepository.deleteAll();
        orderRepository.deleteAll();
        inventoryRepository.deleteAll();
        variantRepository.deleteAll();
        productRepository.deleteAll();
        categoryRepository.deleteAll();

        Category category = categoryRepository.save(new Category(UUID.randomUUID(), "Camisetas", "camisetas-" + UUID.randomUUID()));
        Product product = productRepository.save(new Product(
                UUID.randomUUID(),
                "Camiseta Heavyweight",
                "Algodão 280g",
                new BigDecimal("149.90"),
                category
        ));
        ProductVariant variant = variantRepository.save(new ProductVariant(
                UUID.randomUUID(),
                product,
                "SKU-HW-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(),
                "M",
                "Preto",
                null
        ));
        this.variantId = variant.getId();
        inventoryRepository.save(new InventoryItem(UUID.randomUUID(), variantId, 10));
    }

    @Test
    void shouldCompleteCheckoutEndToEndWithoutOpenTransactionDuringGatewayCall() {
        OrderDtos.CheckoutRequest request = checkoutRequest("Maria Silva", "maria@devusa.com", 3);

        ResponseEntity<OrderDtos.OrderResponse> response = postCheckout(request, "idem-e2e-1", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        OrderDtos.OrderResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo(OrderStatus.PAGO);
        assertThat(body.totalAmount()).isEqualByComparingTo("449.70");
        assertThat(body.items()).hasSize(1);
        assertThat(body.items().getFirst().productName()).isEqualTo("Camiseta Heavyweight");
        assertThat(body.items().getFirst().quantity()).isEqualTo(3);

        // Prova que nenhuma transação de banco estava aberta durante a chamada externa ao gateway
        assertThat(fakePaymentGateway.getLastChargeHadActiveTransaction()).isFalse();

        InventoryItem inventory = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(inventory.getTotalQuantity()).isEqualTo(7);
        assertThat(inventory.getReservedQuantity()).isZero();
        assertThat(inventory.getAvailableQuantity()).isEqualTo(7);

        List<Payment> payments = paymentRepository.findByOrderIdOrderByCreatedAtDesc(body.id());
        assertThat(payments).hasSize(1);
        assertThat(payments.getFirst().getStatus()).isEqualTo(PaymentStatus.APROVADO);
        assertThat(payments.getFirst().getGatewayTransactionId()).startsWith("gw-tx-");
    }

    @Test
    void shouldRejectCheckoutWhenIdempotencyKeyHeaderIsMissing() {
        OrderDtos.CheckoutRequest request = checkoutRequest("Maria Silva", "maria@devusa.com", 1);

        ResponseEntity<ProblemDetail> response = restTemplate.exchange(
                "/api/v1/orders/checkout",
                HttpMethod.POST,
                new HttpEntity<>(request, jsonHeaders(null, null)),
                ProblemDetail.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(orderRepository.count()).isZero();
    }

    @Test
    void shouldCompensateOrderAndReleaseReservationWhenPaymentIsDeclined() {
        fakePaymentGateway.willDecline("Cartão recusado por saldo insuficiente");
        OrderDtos.CheckoutRequest request = checkoutRequest("João Costa", "joao@devusa.com", 4);

        ResponseEntity<ProblemDetail> response = postCheckoutForError(request, "idem-declined-1", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        ProblemDetail problem = response.getBody();
        assertThat(problem).isNotNull();
        assertThat(problem.getProperties())
                .containsEntry("code", "PAYMENT_DECLINED")
                .containsEntry("orderStatus", "CANCELADO");

        UUID orderId = UUID.fromString((String) problem.getProperties().get("orderId"));
        Order order = orderRepository.findWithItemsById(orderId).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELADO);

        InventoryItem inventory = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(inventory.getTotalQuantity()).isEqualTo(10);
        assertThat(inventory.getReservedQuantity()).isZero();
        assertThat(inventory.getAvailableQuantity()).isEqualTo(10);

        List<Payment> payments = paymentRepository.findByOrderIdOrderByCreatedAtDesc(orderId);
        assertThat(payments).hasSize(1);
        assertThat(payments.getFirst().getStatus()).isEqualTo(PaymentStatus.RECUSADO);

        // Retry com mesma Idempotency-Key após recusa deve retornar 422 sem nova cobrança nem novo pedido
        ResponseEntity<ProblemDetail> retryResponse = postCheckoutForError(request, "idem-declined-1", null);
        assertThat(retryResponse.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(orderRepository.count()).isEqualTo(1);
        assertThat(fakePaymentGateway.getExternalChargeAttempts()).isEqualTo(1);
    }

    @Test
    void shouldCompensateOrderAndReleaseReservationWhenGatewayIsUnavailable() {
        fakePaymentGateway.willBeUnavailable("Conexão recusada pelo gateway");
        OrderDtos.CheckoutRequest request = checkoutRequest("Ana Paula", "ana@devusa.com", 2);

        ResponseEntity<ProblemDetail> response = postCheckoutForError(request, "idem-unavail-1", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        ProblemDetail problem = response.getBody();
        assertThat(problem).isNotNull();
        assertThat(problem.getProperties())
                .containsEntry("code", "PAYMENT_UNAVAILABLE")
                .containsEntry("orderStatus", "CANCELADO");

        InventoryItem inventory = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(inventory.getTotalQuantity()).isEqualTo(10);
        assertThat(inventory.getReservedQuantity()).isZero();
    }

    @Test
    void shouldPreserveReservationOnGatewayTimeoutAndResolveViaReconciliation() {
        fakePaymentGateway.willTimeout("Read timeout no gateway");
        OrderDtos.CheckoutRequest request = checkoutRequest("Carlos Mendes", "carlos@devusa.com", 4);

        ResponseEntity<ProblemDetail> timeoutResponse = postCheckoutForError(request, "idem-timeout-1", null);

        assertThat(timeoutResponse.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        ProblemDetail problem = timeoutResponse.getBody();
        assertThat(problem).isNotNull();
        assertThat(problem.getProperties())
                .containsEntry("code", "PAYMENT_TIMEOUT")
                .containsEntry("orderStatus", "AGUARDANDO_PAGAMENTO");

        UUID orderId = UUID.fromString((String) problem.getProperties().get("orderId"));

        // Ambiguidade: estoque permanece reservado enquanto não confirmamos se o gateway cobrou
        InventoryItem inventoryAfterTimeout = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(inventoryAfterTimeout.getTotalQuantity()).isEqualTo(10);
        assertThat(inventoryAfterTimeout.getReservedQuantity()).isEqualTo(4);
        assertThat(inventoryAfterTimeout.getAvailableQuantity()).isEqualTo(6);

        // Reconciliação descobre que o gateway aprovou -> confirma pedido e baixa estoque
        fakePaymentGateway.willResolveTimeoutAs(PaymentOutcome.APPROVED, "Aprovado confirmado na consulta");
        ResponseEntity<OrderDtos.OrderResponse> reconciled = restTemplate.postForEntity(
                "/api/v1/orders/" + orderId + "/reconcile",
                null,
                OrderDtos.OrderResponse.class
        );

        assertThat(reconciled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reconciled.getBody()).isNotNull();
        assertThat(reconciled.getBody().status()).isEqualTo(OrderStatus.PAGO);

        InventoryItem inventoryAfterReconcile = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(inventoryAfterReconcile.getTotalQuantity()).isEqualTo(6);
        assertThat(inventoryAfterReconcile.getReservedQuantity()).isZero();
    }

    @Test
    void shouldReleaseReservationWhenTimeoutReconcilesToDeclined() {
        fakePaymentGateway.willTimeout("Read timeout no gateway");
        OrderDtos.CheckoutRequest request = checkoutRequest("Beatriz Souza", "beatriz@devusa.com", 4);

        ResponseEntity<ProblemDetail> timeoutResponse = postCheckoutForError(request, "idem-timeout-decline", null);
        assertThat(timeoutResponse.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        UUID orderId = UUID.fromString((String) timeoutResponse.getBody().getProperties().get("orderId"));

        fakePaymentGateway.willResolveTimeoutAs(PaymentOutcome.DECLINED, "Transação não efetivada");
        ResponseEntity<OrderDtos.OrderResponse> reconciled = restTemplate.postForEntity(
                "/api/v1/orders/" + orderId + "/reconcile",
                null,
                OrderDtos.OrderResponse.class
        );

        assertThat(reconciled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reconciled.getBody().status()).isEqualTo(OrderStatus.CANCELADO);

        InventoryItem inventory = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(inventory.getTotalQuantity()).isEqualTo(10);
        assertThat(inventory.getReservedQuantity()).isZero();
        assertThat(inventory.getAvailableQuantity()).isEqualTo(10);
    }

    @Test
    void shouldHandleSequentialRetryPayloadMismatchAndUserScopingForIdempotencyKey() {
        OrderDtos.CheckoutRequest request = checkoutRequest("Lucas Lima", "lucas@devusa.com", 2);

        ResponseEntity<OrderDtos.OrderResponse> first = postCheckout(request, "idem-retry-1", null);
        ResponseEntity<OrderDtos.OrderResponse> second = postCheckout(request, "idem-retry-1", null);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getBody().id()).isEqualTo(first.getBody().id());
        assertThat(fakePaymentGateway.getExternalChargeAttempts()).isEqualTo(1);
        assertThat(orderRepository.count()).isEqualTo(1);
        assertThat(inventoryRepository.findByVariantId(variantId).orElseThrow().getTotalQuantity()).isEqualTo(8);

        // Mesma chave com payload diferente -> 409 Conflict
        OrderDtos.CheckoutRequest altered = checkoutRequest("Lucas Lima", "lucas@devusa.com", 5);
        ResponseEntity<ProblemDetail> mismatch = postCheckoutForError(altered, "idem-retry-1", null);
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(mismatch.getBody().getProperties()).containsEntry("code", "IDEMPOTENCY_CONFLICT");

        // Mesma chave para outro usuário autenticado -> operação independente
        User otherUser = new User(UUID.randomUUID(), "Paula", "paula@devusa.com", "hash", Role.CLIENTE, Instant.now());
        String otherJwt = jwtService.generateAccessToken(otherUser);
        ResponseEntity<OrderDtos.OrderResponse> otherUserResp = postCheckout(
                checkoutRequest("Paula", "paula@devusa.com", 1),
                "idem-retry-1",
                otherJwt
        );
        assertThat(otherUserResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(otherUserResp.getBody().id()).isNotEqualTo(first.getBody().id());
        assertThat(orderRepository.count()).isEqualTo(2);
    }

    @Test
    void shouldPreventDuplicateOrdersOnConcurrentRetriesWithSameIdempotencyKey() throws Exception {
        int threads = 8;
        OrderDtos.CheckoutRequest request = checkoutRequest("Retry Concorrente", "retry@devusa.com", 2);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<ResponseEntity<String>>> tasks = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            tasks.add(() -> {
                ready.countDown();
                start.await();
                return restTemplate.exchange(
                        "/api/v1/orders/checkout",
                        HttpMethod.POST,
                        new HttpEntity<>(request, jsonHeaders("idem-concurrent-key", null)),
                        String.class
                );
            });
        }

        List<Future<ResponseEntity<String>>> futures;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            futures = tasks.stream().map(pool::submit).toList();
            ready.await();
            start.countDown();
            for (Future<ResponseEntity<String>> f : futures) {
                ResponseEntity<String> resp = f.get();
                assertThat(resp.getStatusCode()).isIn(HttpStatus.CREATED, HttpStatus.CONFLICT);
            }
        }

        assertThat(orderRepository.count()).isEqualTo(1);
        assertThat(paymentRepository.count()).isEqualTo(1);
        assertThat(fakePaymentGateway.getExternalChargeAttempts()).isEqualTo(1);

        InventoryItem inventory = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(inventory.getTotalQuantity()).isEqualTo(8);
        assertThat(inventory.getReservedQuantity()).isZero();
    }

    @Test
    void shouldNeverOversellOrAllowNegativeInventoryUnderHighConcurrency() throws Exception {
        inventoryRepository.deleteAll();
        inventoryRepository.saveAndFlush(new InventoryItem(UUID.randomUUID(), variantId, 3));

        int threads = 12;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<HttpStatus>> tasks = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            tasks.add(() -> {
                ready.countDown();
                start.await();
                OrderDtos.CheckoutRequest req = checkoutRequest("Comprador " + idx, "c" + idx + "@devusa.com", 1);
                ResponseEntity<String> resp = restTemplate.exchange(
                        "/api/v1/orders/checkout",
                        HttpMethod.POST,
                        new HttpEntity<>(req, jsonHeaders("idem-stock-" + idx, null)),
                        String.class
                );
                return HttpStatus.valueOf(resp.getStatusCode().value());
            });
        }

        List<HttpStatus> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<HttpStatus>> futures = tasks.stream().map(pool::submit).toList();
            ready.await();
            start.countDown();
            for (Future<HttpStatus> f : futures) {
                statuses.add(f.get());
            }
        }

        long createdCount = statuses.stream().filter(s -> s == HttpStatus.CREATED).count();
        long conflictCount = statuses.stream().filter(s -> s == HttpStatus.CONFLICT).count();

        assertThat(createdCount).isEqualTo(3);
        assertThat(conflictCount).isEqualTo(9);

        InventoryItem finalInventory = inventoryRepository.findByVariantId(variantId).orElseThrow();
        assertThat(finalInventory.getTotalQuantity()).isZero();
        assertThat(finalInventory.getReservedQuantity()).isZero();
        assertThat(finalInventory.getAvailableQuantity()).isZero();

        List<Order> paidOrders = orderRepository.findAll().stream()
                .filter(o -> o.getStatus() == OrderStatus.PAGO)
                .toList();
        assertThat(paidOrders).hasSize(3);
    }

    private OrderDtos.CheckoutRequest checkoutRequest(String name, String email, int quantity) {
        return new OrderDtos.CheckoutRequest(
                name,
                email,
                List.of(new OrderDtos.CheckoutItemRequest(variantId, quantity))
        );
    }

    private ResponseEntity<OrderDtos.OrderResponse> postCheckout(
            OrderDtos.CheckoutRequest request,
            String idempotencyKey,
            String bearerToken
    ) {
        return restTemplate.exchange(
                "/api/v1/orders/checkout",
                HttpMethod.POST,
                new HttpEntity<>(request, jsonHeaders(idempotencyKey, bearerToken)),
                OrderDtos.OrderResponse.class
        );
    }

    private ResponseEntity<ProblemDetail> postCheckoutForError(
            OrderDtos.CheckoutRequest request,
            String idempotencyKey,
            String bearerToken
    ) {
        return restTemplate.exchange(
                "/api/v1/orders/checkout",
                HttpMethod.POST,
                new HttpEntity<>(request, jsonHeaders(idempotencyKey, bearerToken)),
                ProblemDetail.class
        );
    }

    private HttpHeaders jsonHeaders(String idempotencyKey, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return headers;
    }
}
