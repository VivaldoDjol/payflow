package com.gozzerks.payflow.service;

import com.gozzerks.payflow.exception.OrderNotFoundException;
import com.gozzerks.payflow.exception.PaymentGatewayException;
import com.gozzerks.payflow.event.DemoWorkerTrace;
import com.gozzerks.payflow.event.PaymentRequestedEvent;
import com.gozzerks.payflow.model.Order;
import com.gozzerks.payflow.model.OrderStatus;
import com.gozzerks.payflow.repository.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentService Tests")
class PaymentServiceTest {

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private DemoWorkerTrace trace;

    private PaymentService paymentService;

    @Mock
    private Random mockRandom;

    @BeforeEach
    void setUp() {
        paymentService = new PaymentService(orderRepository, trace, 10, mockRandom);
    }

    @Nested
    @DisplayName("Mark As Failed Tests")
    class MarkAsFailedTests {

        @Test
        @DisplayName("Should permanently mark order as FAILED")
        void shouldMarkOrderAsFailed() {
            Long orderId = 1L;
            Order order = new Order();
            order.setId(orderId);
            order.setAmount(BigDecimal.TEN);
            order.setCurrency("GBP");
            order.setStatus(OrderStatus.PROCESSING);

            var event = new PaymentRequestedEvent(orderId, order.getAmount(), order.getCurrency(), order.getIdempotencyKey());
            when(orderRepository.findForUpdateById(orderId)).thenReturn(Optional.of(order));
            when(orderRepository.save(any(Order.class))).thenReturn(order);

            paymentService.markAsFailed(event);

            assertThat(order.getStatus()).isEqualTo(OrderStatus.FAILED);
            verify(orderRepository).save(order);
        }

        @Test
        @DisplayName("Should throw when order not found for markAsFailed")
        void shouldThrowWhenOrderNotFoundForMarkAsFailed() {
            Long nonExistentId = 999L;
            var event = new PaymentRequestedEvent(nonExistentId, BigDecimal.TEN, "GBP", "missing");
            when(orderRepository.findForUpdateById(nonExistentId)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> paymentService.markAsFailed(event))
                    .isInstanceOf(OrderNotFoundException.class)
                    .hasMessageContaining("Order not found with ID: 999");

            verify(orderRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("Process Payment Tests")
    class ProcessPaymentTests {

        @Test
        @DisplayName("Should mark order as PAID when payment succeeds")
        void shouldMarkOrderAsPaidWhenPaymentSucceeds() {
            // Arrange
            Long orderId = 1L;
            Order order = new Order();
            order.setId(orderId);
            order.setAmount(new BigDecimal("100.0000"));
            order.setCurrency("USD");
            order.setIdempotencyKey("test-key-pay-success");
            order.setStatus(OrderStatus.PROCESSING);

            var event = new PaymentRequestedEvent(orderId, order.getAmount(), order.getCurrency(), order.getIdempotencyKey());
            when(orderRepository.findForUpdateById(orderId)).thenReturn(Optional.of(order));
            when(mockRandom.nextInt(10)).thenReturn(5); // non-zero → success
            when(orderRepository.save(any(Order.class))).thenReturn(order);

            // Act
            paymentService.processPayment(event);

            // Assert
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
            verify(orderRepository).save(order);
        }

        @Test
        @DisplayName("Should throw exception when payment fails — status stays PROCESSING for retry")
        void shouldThrowWhenPaymentFails() {
            // Arrange
            Long orderId = 2L;
            Order order = new Order();
            order.setId(orderId);
            order.setAmount(new BigDecimal("50.0000"));
            order.setCurrency("EUR");
            order.setIdempotencyKey("test-key-pay-fail");
            order.setStatus(OrderStatus.PROCESSING);

            var event = new PaymentRequestedEvent(orderId, order.getAmount(), order.getCurrency(), order.getIdempotencyKey());
            when(orderRepository.findForUpdateById(orderId)).thenReturn(Optional.of(order));
            when(mockRandom.nextInt(10)).thenReturn(0); // zero → failure

            // Act & Assert
            assertThatThrownBy(() -> paymentService.processPayment(event))
                    .isInstanceOf(PaymentGatewayException.class)
                    .hasMessage("Payment gateway error");

            // Status stays PROCESSING — retry mechanism will handle it
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PROCESSING);
        }

        @Test
        @DisplayName("Should throw RuntimeException when order is not found")
        void shouldThrowWhenOrderNotFound() {
            // Arrange
            Long nonExistentId = 999L;
            var event = new PaymentRequestedEvent(nonExistentId, BigDecimal.TEN, "GBP", "missing");
            when(orderRepository.findForUpdateById(nonExistentId)).thenReturn(Optional.empty());

            // Act & Assert
            assertThatThrownBy(() -> paymentService.processPayment(event))
                    .isInstanceOf(OrderNotFoundException.class)
                    .hasMessageContaining("Order not found with ID: 999");

            verify(orderRepository, never()).save(any());
            verifyNoMoreInteractions(mockRandom);
        }
    }
}