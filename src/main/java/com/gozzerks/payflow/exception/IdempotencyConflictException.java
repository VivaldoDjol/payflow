package com.gozzerks.payflow.exception;

public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException() {
        super("This Idempotency-Key was used with a different amount or currency. " +
                "Retry with the original details or use a new key for a new order.");
    }
}
