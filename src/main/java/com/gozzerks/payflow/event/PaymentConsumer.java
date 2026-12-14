package com.gozzerks.payflow.event;

import com.gozzerks.payflow.config.RabbitMQConfig;
import com.gozzerks.payflow.event.DemoWorkerTrace.Hop;
import com.gozzerks.payflow.exception.OrderNotFoundException;
import com.gozzerks.payflow.service.PaymentService;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class PaymentConsumer {

    private static final Logger log = LoggerFactory.getLogger(PaymentConsumer.class);
    private final PaymentService paymentService;
    private final DemoWorkerTrace trace;

    public PaymentConsumer(PaymentService paymentService, DemoWorkerTrace trace) {
        this.trace = trace;
        this.paymentService = paymentService;
    }

    @RabbitListener(queues = RabbitMQConfig.PAYMENT_QUEUE)
    public void handlePaymentRequest(PaymentRequestedEvent event, Message message) {
        if (event.orderId() == null || event.amount() == null || event.currency() == null || event.idempotencyKey() == null) {
            log.warn("Discarding incomplete payment request for order {}", event.orderId());
            return;
        }
        long retryCount = getRetryCount(message);
        log.info("Processing payment for order {} (attempt {}, idempotencyKey: {}) ({} {})",
                event.orderId(), retryCount + 1, event.idempotencyKey(), event.amount(), event.currency());

        if (retryCount == 0) {
            trace.record(event.idempotencyKey(), Hop.DELIVERED, "The worker picked up the payment request from payment.queue.");
        } else {
            String nextStep = retryCount >= RabbitMQConfig.MAX_RETRIES
                    ? "The retry limit was reached. The worker will check the order before marking it failed."
                    : "The worker can try the gateway again.";
            trace.record(event.idempotencyKey(), Hop.REDELIVERED,
                    "RabbitMQ redelivered the request (" + retryCount + " of " + RabbitMQConfig.MAX_RETRIES + "). " + nextStep);
        }
        try {
            if (retryCount >= RabbitMQConfig.MAX_RETRIES) {
                paymentService.markAsFailed(event);
            } else if (event.demoScenario() == null) {
                paymentService.processPayment(event);
            } else {
                paymentService.processDemoPayment(event);
            }
        } catch (OrderNotFoundException ex) {
            // Orders commit before publication. Requeueing an orphan cannot restore its order.
            log.warn("Discarding payment request with no matching order for ID {}", event.orderId());
        } catch (CallNotPermittedException ex) {
            trace.record(event.idempotencyKey(), Hop.DELAYED, "Circuit breaker open. The worker requested a delayed retry.");
            log.warn("Circuit breaker OPEN for order {}, routing to DLQ for later retry",
                    event.orderId());
            throw new AmqpRejectAndDontRequeueException(ex);
        } catch (RuntimeException ex) {
            trace.record(event.idempotencyKey(), Hop.DELAYED,
                    "The worker rejected this delivery. RabbitMQ holds it in " + RabbitMQConfig.PAYMENT_DLQ
                            + " for " + RabbitMQConfig.RETRY_DELAY_SECONDS + " seconds before redelivery.");
            log.error("Payment processing failed for order {} (attempt {}), routing to DLQ: {}",
                    event.orderId(), retryCount + 1, ex.getMessage());
            throw new AmqpRejectAndDontRequeueException(ex);
        }
    }

    private long getRetryCount(Message message) {
        Object header = message.getMessageProperties().getHeaders().get("x-death");
        if (!(header instanceof List<?> deaths)) return 0;

        long retries = 0;
        for (Object death : deaths) {
            if (death instanceof Map<?, ?> entry
                    && RabbitMQConfig.PAYMENT_QUEUE.equals(entry.get("queue"))
                    && "rejected".equals(entry.get("reason"))
                    && entry.get("count") instanceof Number count && count.longValue() > 0) {
                if (count.longValue() >= RabbitMQConfig.MAX_RETRIES - retries) return RabbitMQConfig.MAX_RETRIES;
                retries += count.longValue();
            }
        }
        return retries;
    }
}
