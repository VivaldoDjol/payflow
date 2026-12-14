package com.gozzerks.payflow.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@Tag(name = "Home", description = "Application root endpoint")
public class HomeController {

    @GetMapping("/")
    @Operation(summary = "Application root endpoint", description = "Returns welcome message and API information")
    @ApiResponse(responseCode = "200", description = "Successful response")
    public Map<String, String> home() {
        return Map.ofEntries(
                Map.entry("demo", "/demo"),
                Map.entry("message", "Welcome to PayFlow API"),
                Map.entry("documentation", "/swagger-ui/index.html"),
                Map.entry("api-docs", "/v3/api-docs"),
                Map.entry("health", "/actuator/health"),
                Map.entry("metrics", "/actuator/metrics"),
                Map.entry("circuitbreakers", "/actuator/circuitbreakers"),
                Map.entry("ratelimiters", "/actuator/ratelimiters"),
                Map.entry("retries", "/actuator/retries"),
                Map.entry("rabbitmq", "http://localhost:15672"),
                Map.entry("zipkin", "http://localhost:9411")
        );
    }
}