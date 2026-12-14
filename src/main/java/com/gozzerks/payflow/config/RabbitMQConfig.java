package com.gozzerks.payflow.config;

import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitMQConfig {

    public static final String PAYMENT_EXCHANGE = "payment.exchange";
    public static final String PAYMENT_QUEUE = "payment.queue";
    public static final String PAYMENT_DLQ = "payment.dlq";
    public static final String PAYMENT_ROUTING_KEY = "payment.routing.key";
    public static final String DLX = "dlx";

    public static final int MAX_RETRIES = 3;
    public static final int RETRY_DELAY_SECONDS = 5;

    @Bean
    public Queue paymentQueue() {
        return QueueBuilder.durable(PAYMENT_QUEUE)
                .deadLetterExchange(DLX)
                .deadLetterRoutingKey(PAYMENT_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue paymentDlq() {
        return QueueBuilder.durable(PAYMENT_DLQ)
                .deadLetterExchange(PAYMENT_EXCHANGE)
                .deadLetterRoutingKey(PAYMENT_ROUTING_KEY)
                .ttl(RETRY_DELAY_SECONDS * 1000)
                .build();
    }

    @Bean
    public TopicExchange paymentExchange() {
        return new TopicExchange(PAYMENT_EXCHANGE);
    }

    @Bean
    public TopicExchange dlx() {
        return new TopicExchange(DLX);
    }

    @Bean
    public Binding paymentBinding(Queue paymentQueue, TopicExchange paymentExchange) {
        return BindingBuilder.bind(paymentQueue).to(paymentExchange).with(PAYMENT_ROUTING_KEY);
    }

    @Bean
    public Binding dlqBinding(Queue paymentDlq, TopicExchange dlx) {
        return BindingBuilder.bind(paymentDlq).to(dlx).with(PAYMENT_ROUTING_KEY);
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
