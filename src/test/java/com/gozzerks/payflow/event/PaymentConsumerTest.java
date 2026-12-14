package com.gozzerks.payflow.event;

import com.gozzerks.payflow.config.RabbitMQConfig;
import com.gozzerks.payflow.exception.PaymentGatewayException;
import com.gozzerks.payflow.service.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentConsumer Tests")
class PaymentConsumerTest {

    @Mock
    private PaymentService paymentService;

    @Mock
    private DemoWorkerTrace trace;

    private PaymentConsumer paymentConsumer;

    @BeforeEach
    void setUp() {
        paymentConsumer = new PaymentConsumer(paymentService, trace);
    }

    @Test
    @DisplayName("Should process payment request successfully")
    void shouldProcessPaymentRequestSuccessfully() {
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                1L, new BigDecimal("29.99"), "GBP", "test-key-123");
        Message message = MessageBuilder.withBody(new byte[0]).build();

        doNothing().when(paymentService).processPayment(event);

        paymentConsumer.handlePaymentRequest(event, message);

        verify(paymentService, times(1)).processPayment(event);
    }

    @Test
    @DisplayName("Should handle payment processing failure and route to DLQ")
    void shouldHandlePaymentProcessingFailure() {
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                1L, new BigDecimal("29.99"), "GBP", "test-key-123");
        Message message = MessageBuilder.withBody(new byte[0]).build();

        doThrow(new PaymentGatewayException("Payment gateway error"))
                .when(paymentService).processPayment(event);

        assertThatThrownBy(() -> paymentConsumer.handlePaymentRequest(event, message))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class)
                .hasCauseInstanceOf(PaymentGatewayException.class)
                .cause().hasMessageContaining("Payment gateway error");

        verify(paymentService, times(1)).processPayment(event);
    }

    @Test
    @DisplayName("Should extract correct order ID from event")
    void shouldExtractCorrectOrderIdFromEvent() {
        Long expectedOrderId = 42L;
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                expectedOrderId, new BigDecimal("100.00"), "USD", "test-key-456");
        Message message = MessageBuilder.withBody(new byte[0]).build();

        doNothing().when(paymentService).processPayment(event);

        paymentConsumer.handlePaymentRequest(event, message);

        verify(paymentService).processPayment(event);
        verifyNoMoreInteractions(paymentService);
    }

    @Test
    @DisplayName("Should wrap PaymentGatewayException with cause in AmqpRejectAndDontRequeueException")
    void shouldWrapExceptionWithCause() {
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                1L, new BigDecimal("29.99"), "GBP", "test-key-123");
        Message message = MessageBuilder.withBody(new byte[0]).build();
        Throwable cause = new RuntimeException("upstream error");

        doThrow(new PaymentGatewayException("Payment gateway error", cause))
                .when(paymentService).processPayment(event);

        assertThatThrownBy(() -> paymentConsumer.handlePaymentRequest(event, message))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class)
                .hasCauseInstanceOf(PaymentGatewayException.class);

        verify(paymentService).processPayment(event);
    }

    @Test
    @DisplayName("Should treat x-death entry with null count as zero retries")
    void shouldTreatNullCountInXDeathAsZeroRetries() {
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                1L, new BigDecimal("29.99"), "GBP", "test-key-123");
        Message message = MessageBuilder.withBody(new byte[0]).build();
        Map<String, Object> entry = new java.util.HashMap<>();
        entry.put("queue", RabbitMQConfig.PAYMENT_QUEUE);
        entry.put("reason", "rejected");
        entry.put("count", null);
        message.getMessageProperties().getHeaders().put("x-death", List.of(entry));

        paymentConsumer.handlePaymentRequest(event, message);

        verify(paymentService).processPayment(event);
    }

    @Test
    @DisplayName("Should treat non-null but empty x-death list as zero retries")
    void shouldTreatEmptyXDeathAsZeroRetries() {
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                1L, new BigDecimal("29.99"), "GBP", "test-key-123");
        Message message = MessageBuilder.withBody(new byte[0]).build();
        message.getMessageProperties().getHeaders().put("x-death", List.of());

        paymentConsumer.handlePaymentRequest(event, message);

        verify(paymentService).processPayment(event);
    }

    @Test
    @DisplayName("Should mark order as FAILED after max retries exceeded")
    void shouldMarkAsFailedAfterMaxRetries() {
        PaymentRequestedEvent event = new PaymentRequestedEvent(
                1L, new BigDecimal("29.99"), "GBP", "test-key-123");

        Message message = MessageBuilder.withBody(new byte[0]).build();
        message.getMessageProperties().getHeaders().put("x-death", List.of(
                Map.of("queue", RabbitMQConfig.PAYMENT_QUEUE,
                        "reason", "rejected",
                        "count", (long) RabbitMQConfig.MAX_RETRIES)
        ));

        paymentConsumer.handlePaymentRequest(event, message);

        verify(paymentService).markAsFailed(event);
        verify(paymentService, never()).processPayment(any());
    }
}
