package com.gozzerks.payflow.event;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.io.Serializable;
import java.math.BigDecimal;

public record PaymentRequestedEvent(
        Long orderId,
        BigDecimal amount,
        String currency,
        String idempotencyKey,
        @JsonInclude(JsonInclude.Include.NON_NULL) DemoScenario demoScenario
) implements Serializable {
    /** Carried through RabbitMQ redeliveries, independent of the browser session. */
    public enum DemoScenario { SUCCESS, FAILURE }

    public PaymentRequestedEvent(Long orderId, BigDecimal amount, String currency, String idempotencyKey) {
        this(orderId, amount, currency, idempotencyKey, null);
    }
}
