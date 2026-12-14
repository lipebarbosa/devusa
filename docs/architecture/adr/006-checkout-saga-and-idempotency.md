# 6. Orquestração de Checkout, Gateway de Pagamento e Idempotência

Data: 2026-12-14

## Status

Aceito

## Contexto

O fluxo de checkout da plataforma **DevUsa** envolve múltiplos agregados e dependências: criação do pedido (`order`), reserva/baixa concorrente de estoque (`inventory`) e cobrança junto a um provedor externo (`payment`). Manter uma única transação de banco de dados aberta durante uma chamada de rede ao gateway de pagamento prende conexões do pool, prolonga locks `SELECT ... FOR UPDATE` no PostgreSQL e degrada a escalabilidade sob falhas ou lentidão externa.

Além disso, requisições de checkout estão sujeitas a cliques duplos e retentativas automáticas de rede (retries), exigindo garantia estrita de que a mesma intenção de compra não gere múltiplos pedidos, cobranças ou reservas duplicadas.

## Decisão

1. **Porta Hexagonal e Isolamento de Módulos (ArchUnit):**
   - O módulo `order` define a porta de saída `PaymentGateway` em `com.devusa.order.port`.
   - O módulo `payment` implementa essa porta por meio do adaptador `FakePaymentGateway` (`com.devusa.payment.gateway`), persistindo as tentativas na tabela `payments` (migration `V5`).
   - Regras ArchUnit em `ModularArchitectureTest` garantem que `..order..` não dependa diretamente de `..payment..` e que `..payment..` não acesse domínios ou repositórios internos de `..order..`.

2. **Separação Transacional em 3 Etapas (Saga no Monólito):**
   - **Transação 1 (`OrderTransactionService.createOrderAndReserveStock`):** valida variantes, adquire lock pessimista `FOR UPDATE` em ordem determinística de `variant_id` (evitando deadlocks), reserva estoque, cria o pedido em `AGUARDANDO_PAGAMENTO` com snapshot de preço/nome e **encerra a transação**.
   - **Chamada Externa (`PaymentGateway.charge`):** executada em `OrderService.checkout` **sem transação de banco aberta**.
   - **Transação 2A — Aprovação (`confirmOrderPaid`):** transiciona o pedido para `PAGO` e converte a reserva em baixa definitiva (`commitReservation`).
   - **Transação 2B — Recusa ou Indisponibilidade (`compensateOrderCancelled`):** transiciona o pedido para `CANCELADO` e libera a reserva de estoque (`releaseReservation`).

3. **Tratamento Explícito de Ambiguidade em `TIMEOUT`:**
   - Um timeout de rede não comprova que o pagamento foi recusado: o gateway pode ter efetivado a cobrança antes da perda de resposta.
   - Em caso de `TIMEOUT` (ou exceção de comunicação imprevista), o sistema **não libera a reserva de estoque** automaticamente; registra o pagamento como `TIMEOUT_AMBIGUO`, mantém o pedido em `AGUARDANDO_PAGAMENTO` e retorna `504 Gateway Timeout`.
   - A resolução segura ocorre via reconciliação (`POST /api/v1/orders/{id}/reconcile` -> `PaymentGateway.checkStatus`), que confirma `PAGO` ou compensa `CANCELADO` de acordo com o estado real no provedor.

4. **Idempotência no Cabeçalho HTTP `Idempotency-Key`:**
   - A chave de controle trafega no cabeçalho HTTP `Idempotency-Key` em `POST /api/v1/orders/checkout`, separando metadados de transporte do payload de negócio.
   - A tabela `idempotency_keys` aplica `UNIQUE (user_scope, operation, idempotency_key)` no PostgreSQL, vinculando a chave ao usuário autenticado (ou escopo anônimo) e à operação, além de armazenar o `request_hash` (SHA-256) para rejeitar com `409 Conflict` reutilizações da mesma chave com payloads divergentes.

## Alternativas Consideradas

- **Transação única `@Transactional` envolvendo o gateway:** descartada por manter locks pessimistas e conexões JDBC presas durante I/O externo.
- **Liberar estoque imediatamente em qualquer erro (incluindo timeout):** descartada por criar risco de venda duplicada (overselling) caso o pagamento tenha sido aprovado no provedor.
- **Manter `idempotencyKey` apenas no body JSON com índice não-único na tabela `orders`:** descartada por vulnerabilidade a condições de corrida em retries simultâneos e mistura de metadado HTTP com payload de domínio.

## Consequências

### Positivas
- Locks de estoque permanecem ativos apenas pelo tempo mínimo de persistência local.
- Retries sequenciais ou simultâneos com a mesma `Idempotency-Key` não duplicam pedidos, cobranças ou baixas de estoque.
- Estoque fica protegido contra liberação prematura em cenários de timeout ambíguo.

### Negativas / Mitigações
- Pedidos presos em `AGUARDANDO_PAGAMENTO` após timeout dependem de reconciliação manual/ativa ou de job agendado de expiração de reservas (previsto para consolidação de estoque).
- O fluxo síncrono de checkout ainda aguarda a resposta do gateway dentro da requisição HTTP; evoluções futuras podem torná-lo assíncrono via eventos/Outbox (Semana 10).
