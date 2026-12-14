package com.gozzerks.payflow.service;

import com.gozzerks.payflow.dto.CreateOrderRequest;
import com.gozzerks.payflow.dto.OrderResponse;
import com.gozzerks.payflow.event.DemoWorkerTrace;
import com.gozzerks.payflow.event.DemoWorkerTrace.Hop;
import com.gozzerks.payflow.event.PaymentRequestedEvent;
import com.gozzerks.payflow.event.PaymentRequestedEvent.DemoScenario;
import com.gozzerks.payflow.exception.IdempotencyConflictException;
import com.gozzerks.payflow.exception.OrderNotFoundException;
import com.gozzerks.payflow.model.Order;
import com.gozzerks.payflow.model.OrderStatus;
import com.gozzerks.payflow.repository.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.gozzerks.payflow.config.RabbitMQConfig.PAYMENT_EXCHANGE;
import static com.gozzerks.payflow.config.RabbitMQConfig.PAYMENT_ROUTING_KEY;

@Service
public class OrderService {
    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]+$");
    private final OrderRepository orderRepository;
    private final RabbitTemplate rabbitTemplate;
    private final DemoWorkerTrace trace;

    public OrderService(OrderRepository orderRepository, RabbitTemplate rabbitTemplate, DemoWorkerTrace trace) {
        this.trace = trace;
        this.orderRepository = orderRepository;
        this.rabbitTemplate = rabbitTemplate;
    }

    public OrderResponse createOrder(CreateOrderRequest request, String idempotencyKey) {
        return createOrder(request, idempotencyKey, null);
    }

    public OrderResponse createOrder(CreateOrderRequest request, String idempotencyKey, DemoScenario scenario) {
        if (request.amount() == null) {
            throw new IllegalArgumentException("Amount is required");
        }

        if (request.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }

        if (request.currency() == null || request.currency().isBlank()) {
            throw new IllegalArgumentException("Currency is required");
        }

        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            idempotencyKey = UUID.randomUUID().toString();
        }

        if (idempotencyKey.length() > 64) {
            throw new IllegalArgumentException("Idempotency key must not exceed 64 characters");
        }

        if (!IDEMPOTENCY_KEY_PATTERN.matcher(idempotencyKey).matches()) {
            throw new IllegalArgumentException("Idempotency key can only contain alphanumeric characters, underscores, and hyphens");
        }

        // Compare retries at the same precision used to store and publish the payment.
        var payment = new CreateOrderRequest(request.amount().setScale(4, RoundingMode.HALF_UP),
                request.currency().toUpperCase(Locale.ROOT));
        var existing = orderRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replayOrder(existing.get(), payment);
        }
        return insertOrder(payment, idempotencyKey, scenario);
    }

    private OrderResponse replayOrder(Order order, CreateOrderRequest payment) {
        if (order.getAmount().compareTo(payment.amount()) != 0 || !order.getCurrency().equals(payment.currency())) {
            throw new IdempotencyConflictException();
        }
        return toOrderResponse(order);
    }

    private OrderResponse insertOrder(CreateOrderRequest request, String idempotencyKey, DemoScenario scenario) {
        Order order = new Order(request.amount(), request.currency(), idempotencyKey);
        order.setStatus(OrderStatus.PROCESSING);

        Order savedOrder;
        try {
            savedOrder = orderRepository.save(order);
        } catch (DataIntegrityViolationException ex) {
            // A concurrent insert may have claimed the key after our first lookup.
            Order winner = orderRepository.findByIdempotencyKey(idempotencyKey)
                    .orElseThrow(() -> ex);
            return replayOrder(winner, request);
        }

        trace.record(idempotencyKey, Hop.SAVED, "Saved the order as PROCESSING.");
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                savedOrder.getId(),
                savedOrder.getAmount(),
                savedOrder.getCurrency(),
                savedOrder.getIdempotencyKey(),
                scenario
        );

        trace.record(idempotencyKey, Hop.PUBLISH, "Submitting the payment request to RabbitMQ for background processing.");
        rabbitTemplate.convertAndSend(PAYMENT_EXCHANGE, PAYMENT_ROUTING_KEY, event);
        log.info("Payment requested for order ID: {}", savedOrder.getId());

        return toOrderResponse(savedOrder);
    }

    public OrderResponse getOrderById(Long id) {
        return orderRepository.findById(id)
                .map(this::toOrderResponse)
                .orElseThrow(() -> new OrderNotFoundException("Order not found with ID: " + id));
    }

    private OrderResponse toOrderResponse(Order order) {
        return new OrderResponse(
                order.getId(),
                order.getAmount(),
                order.getCurrency(),
                order.getStatus().toString(),
                order.getIdempotencyKey(),
                order.getCreatedAt()
        );
    }
}
