package com.gozzerks.payflow.service;

import com.gozzerks.payflow.event.DemoWorkerTrace;
import com.gozzerks.payflow.event.DemoWorkerTrace.Hop;
import com.gozzerks.payflow.event.PaymentRequestedEvent;
import com.gozzerks.payflow.exception.OrderNotFoundException;
import com.gozzerks.payflow.exception.PaymentGatewayException;
import com.gozzerks.payflow.model.Order;
import com.gozzerks.payflow.model.OrderStatus;
import com.gozzerks.payflow.repository.OrderRepository;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Random;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    private final OrderRepository orderRepository;
    private final DemoWorkerTrace trace;
    private final Random random;
    private final int failureRate;

    @Autowired
    public PaymentService(OrderRepository orderRepository, DemoWorkerTrace trace,
                          @Value("${payment.failure.rate:10}") int failureRate) {
        this(orderRepository, trace, failureRate, new Random());
    }

    PaymentService(OrderRepository orderRepository, DemoWorkerTrace trace, int failureRate, Random random) {
        this.orderRepository = orderRepository;
        this.trace = trace;
        this.failureRate = failureRate;
        this.random = random;
    }

    @Transactional
    public void markAsFailed(PaymentRequestedEvent event) {
        Order order = loadOrder(event);
        if (isTerminal(order)) return;

        order.setStatus(OrderStatus.FAILED);
        saveOutcome(order);
        log.error("Order {} permanently marked as FAILED after max retries", order.getId());
    }

    @CircuitBreaker(name = "paymentGateway")
    @Retry(name = "paymentGateway")
    @Transactional
    public void processPayment(PaymentRequestedEvent event) {
        attemptPayment(event);
    }

    // Keep deliberate demo outages out of the shared circuit breaker.
    @Retry(name = "paymentGateway")
    @Transactional
    public void processDemoPayment(PaymentRequestedEvent event) {
        attemptPayment(event);
    }

    private Order loadOrder(PaymentRequestedEvent event) {
        // A queued message can outlive a database reset and refer to a reused numeric ID.
        Order order = orderRepository.findForUpdateById(event.orderId())
                .filter(o -> o.getIdempotencyKey().equals(event.idempotencyKey())
                        && o.getCurrency().equals(event.currency())
                        && o.getAmount().compareTo(event.amount()) == 0)
                .orElseThrow(() -> new OrderNotFoundException("Order not found with ID: " + event.orderId()));
        trace.record(order.getIdempotencyKey(), Hop.LOADED, "Loaded the order and checked its status (" + order.getStatus() + ").");
        return order;
    }

    private boolean isTerminal(Order order) {
        if (order.getStatus() != OrderStatus.PAID && order.getStatus() != OrderStatus.FAILED) return false;
        log.info("Skipping duplicate delivery for {} order {}", order.getStatus(), order.getId());
        return true;
    }

    private void attemptPayment(PaymentRequestedEvent event) {
        Order order = loadOrder(event);
        if (isTerminal(order)) return;

        trace.record(order.getIdempotencyKey(), Hop.ATTEMPT, "The worker requested payment approval.");
        boolean success = switch (event.demoScenario()) {
            case SUCCESS -> true;
            case FAILURE -> false;
            case null -> failureRate == 0 || random.nextInt(Math.max(1, failureRate)) != 0;
        };

        if (success) {
            trace.record(order.getIdempotencyKey(), Hop.APPROVED, "The gateway approved the simulated payment.");
            order.setStatus(OrderStatus.PAID);
            log.info("Payment succeeded for order {}", order.getId());
        } else {
            trace.record(order.getIdempotencyKey(), Hop.ERROR, "The gateway returned an error. The order stays PROCESSING.");
            log.warn("Payment failed for order {}", order.getId());
            throw new PaymentGatewayException("Payment gateway error");
        }
        saveOutcome(order);
    }

    private void saveOutcome(Order order) {
        orderRepository.save(order);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            String key = order.getIdempotencyKey();
            String message = "PostgreSQL saved the final order status as " + order.getStatus() + ".";
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    trace.record(key, Hop.COMMITTED, message);
                }
            });
        }
    }
}
