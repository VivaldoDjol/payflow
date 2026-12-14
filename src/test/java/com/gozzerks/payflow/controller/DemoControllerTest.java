package com.gozzerks.payflow.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gozzerks.payflow.dto.OrderResponse;
import com.gozzerks.payflow.event.DemoWorkerTrace.Hop;
import com.gozzerks.payflow.event.PaymentConsumer;
import com.gozzerks.payflow.event.PaymentRequestedEvent.DemoScenario;
import com.gozzerks.payflow.event.PaymentRequestedEvent;
import com.gozzerks.payflow.exception.PaymentGatewayException;
import com.gozzerks.payflow.model.OrderStatus;
import com.gozzerks.payflow.repository.OrderRepository;
import com.gozzerks.payflow.service.PaymentService;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.gozzerks.payflow.config.RabbitMQConfig.MAX_RETRIES;
import static com.gozzerks.payflow.config.RabbitMQConfig.PAYMENT_EXCHANGE;
import static com.gozzerks.payflow.config.RabbitMQConfig.PAYMENT_QUEUE;
import static com.gozzerks.payflow.config.RabbitMQConfig.PAYMENT_ROUTING_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:demo;MODE=PostgreSQL",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "resilience4j.retry.instances.paymentGateway.waitDuration=1ms",
        "payment.failure.rate=1"
})
@AutoConfigureMockMvc
class DemoControllerTest {
    @Autowired PaymentConsumer consumer;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired OrderRepository orders;
    @Autowired CircuitBreakerRegistry breakers;
    @MockitoBean RabbitTemplate broker;
    @MockitoBean JwtDecoder jwtDecoder;

    @Autowired PaymentService payments;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void exhaustedDeliveryCannotOverwriteConcurrentApproval() throws Exception {
        var order = submit(openSession());
        var event = new PaymentRequestedEvent(order.id(), order.amount(), order.currency(),
                order.idempotencyKey(), DemoScenario.SUCCESS);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var exhausted = new TransactionTemplate(transactions).execute(tx -> {
                payments.processDemoPayment(event);
                var failure = workers.submit(() -> payments.markAsFailed(event));
                // The other delivery must wait until this approval commits.
                assertThatThrownBy(() -> failure.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                return failure;
            });
            Objects.requireNonNull(exhausted, "Expected a pending failure task").get(5, TimeUnit.SECONDS);
        }
        assertThat(orders.findById(order.id()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void staleMessageCannotPayOrFailAnotherOrderWithTheSameId() throws Exception {
        var order = submit(openSession());
        var stale = new PaymentRequestedEvent(order.id(), order.amount(), order.currency(),
                "old-key", DemoScenario.SUCCESS);
        consumer.handlePaymentRequest(stale, deliveryAfter(0));
        consumer.handlePaymentRequest(stale, deliveryAfter(MAX_RETRIES));
        assertThat(orders.findById(order.id()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PROCESSING);
    }

    @Test
    void pageAndAssetsArePublicButOrdersRequireTheRightCredentials() throws Exception {
        mvc.perform(get("/demo")).andExpect(status().isOk())
                .andExpect(content().string(containsString("Run success")))
                .andExpect(content().string(containsString("Run failure")));
        mvc.perform(get("/swagger-ui.html")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/demo/demo.js")).andExpect(status().isOk())
                .andExpect(content().string(containsString("watchProgress")));
        mvc.perform(get("/demo/demo.css")).andExpect(status().isOk());
        mvc.perform(post("/demo/order")).andExpect(status().isForbidden());
        mvc.perform(post("/orders")).andExpect(status().isUnauthorized());
    }

    @Test
    void retryReturnsTheOriginalOrderAndSessionsAreIndependent() throws Exception {
        MvcResult visitor = openSession();
        OrderResponse first = submit(visitor);
        assertThat(submit(visitor).id()).isEqualTo(first.id());
        assertThat(submit(openSession()).id()).isNotEqualTo(first.id());
        assertThat(orders.findById(first.id())).isPresent();
        verify(broker, times(2)).convertAndSend(eq(PAYMENT_EXCHANGE), eq(PAYMENT_ROUTING_KEY), any(PaymentRequestedEvent.class));
    }

    @Test
    void failureRetriesThroughTheQueueAndSuccessStillWorksInTheSameSession() throws Exception {
        mvc.perform(get("/demo/progress")).andExpect(status().isNotFound());
        MvcResult visitor = openSession();
        var session = sessionOf(visitor);
        var failed = submit(visitor, "FAILURE");
        assertThat(submit(visitor, "FAILURE").id()).isEqualTo(failed.id());
        mvc.perform(get("/demo/progress").session(session)).andExpect(status().isNotFound());
        var success = submit(visitor);
        assertThat(success.id()).isNotEqualTo(failed.id());
        assertThat(success.idempotencyKey()).isNotEqualTo(failed.idempotencyKey());

        var published = ArgumentCaptor.forClass(PaymentRequestedEvent.class);
        verify(broker, times(2)).convertAndSend(eq(PAYMENT_EXCHANGE), eq(PAYMENT_ROUTING_KEY), published.capture());
        var failureEvent = published.getAllValues().getFirst();
        assertThat(failureEvent.demoScenario()).isEqualTo(DemoScenario.FAILURE);
        assertThat(published.getValue().demoScenario()).isEqualTo(DemoScenario.SUCCESS);
        var breaker = breakers.circuitBreaker("paymentGateway");
        int failuresBefore = breaker.getMetrics().getNumberOfFailedCalls();

        for (int count = 0; count < MAX_RETRIES; count++) {
            Message delivery = deliveryAfter(count);
            assertThatThrownBy(() -> consumer.handlePaymentRequest(failureEvent, delivery))
                    .isInstanceOf(AmqpRejectAndDontRequeueException.class)
                    .hasCauseInstanceOf(PaymentGatewayException.class);
            mvc.perform(get("/demo/progress").session(session).param("scenario", "FAILURE"))
                    .andExpect(jsonPath("$.status").value("PROCESSING"))
                    .andExpect(jsonPath("$.events[?(@.hop == 'ERROR')]").value(hasSize(3 * (count + 1))));
        }
        consumer.handlePaymentRequest(failureEvent, deliveryAfter(MAX_RETRIES));
        consumer.handlePaymentRequest(failureEvent, deliveryAfter(MAX_RETRIES));
        var result = mvc.perform(get("/demo/progress").session(session).param("scenario", "FAILURE"))
                .andExpect(jsonPath("$.id").value(failed.id()))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andReturn();
        var history = json.readValue(result.getResponse().getContentAsByteArray(), DemoController.Progress.class).events();
        assertThat(history).filteredOn(entry -> entry.hop() == Hop.DELAYED).hasSize(MAX_RETRIES);
        assertThat(history).filteredOn(entry -> entry.hop() == Hop.REDELIVERED).hasSize(MAX_RETRIES);
        assertThat(history.getLast().hop()).isEqualTo(Hop.COMMITTED);
        assertThat(history.getLast().message()).contains("FAILED");
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(failuresBefore);

        consumer.handlePaymentRequest(published.getValue(), deliveryAfter(0));
        mvc.perform(get("/demo/progress").session(session))
                .andExpect(jsonPath("$.id").value(success.id()))
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.events[0].from").value("Checkout"))
                .andExpect(jsonPath("$.events[1].to").value("PostgreSQL"))
                .andExpect(jsonPath("$.events[2].to").value("RabbitMQ"))
                .andExpect(jsonPath("$.events[6].hop").value("APPROVED"))
                .andExpect(jsonPath("$.events[7].hop").value("COMMITTED"));
        assertThat(submit(visitor, "FAILURE").status()).isEqualTo("FAILED");
        verify(broker, times(2)).convertAndSend(eq(PAYMENT_EXCHANGE), eq(PAYMENT_ROUTING_KEY), any(PaymentRequestedEvent.class));
    }

    private Message deliveryAfter(int rejections) {
        var delivery = MessageBuilder.withBody(new byte[0]);
        if (rejections > 0) {
            delivery.setHeader("x-death", List.of(Map.of(
                    "queue", PAYMENT_QUEUE, "reason", "rejected", "count", (long) rejections)));
        }
        return delivery.build();
    }

    private static MockHttpSession sessionOf(MvcResult visitor) {
        return (MockHttpSession) Objects.requireNonNull(visitor.getRequest().getSession(false),
                "The demo session endpoint must create a session");
    }

    private MvcResult openSession() throws Exception {
        return mvc.perform(get("/demo/session")).andExpect(status().isOk()).andReturn();
    }

    private OrderResponse submit(MvcResult visitor) throws Exception {
        return submit(visitor, "SUCCESS");
    }

    private OrderResponse submit(MvcResult visitor, String scenario) throws Exception {
        var session = sessionOf(visitor);
        String token = visitor.getResponse().getContentAsString();
        var response = mvc.perform(post("/demo/order").session(session).param("scenario", scenario)
                        .header("X-CSRF-TOKEN", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("GBP"))
                .andExpect(jsonPath("$.amount").value(70.77))
                .andReturn().getResponse();
        return json.readValue(response.getContentAsByteArray(), OrderResponse.class);
    }
}
