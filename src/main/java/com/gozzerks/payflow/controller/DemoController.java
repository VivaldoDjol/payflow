package com.gozzerks.payflow.controller;

import com.gozzerks.payflow.dto.CreateOrderRequest;
import com.gozzerks.payflow.dto.OrderResponse;
import com.gozzerks.payflow.event.DemoWorkerTrace;
import com.gozzerks.payflow.event.DemoWorkerTrace.Hop;
import com.gozzerks.payflow.event.PaymentRequestedEvent.DemoScenario;
import com.gozzerks.payflow.service.OrderService;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.WebUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@RestController
public class DemoController {
    private static final CreateOrderRequest SAMPLE_ORDER = new CreateOrderRequest(new BigDecimal("70.77"), "GBP");
    private static final String ORDER_KEY = "demoOrderKey.";
    private static final String ORDER_ID = "demoOrderId.";

    private final OrderService orders;
    private final DemoWorkerTrace trace;

    public DemoController(OrderService orders, DemoWorkerTrace trace) {
        this.trace = trace;
        this.orders = orders;
    }

    @GetMapping(value = "/demo", produces = MediaType.TEXT_HTML_VALUE)
    public ClassPathResource page() {
        return new ClassPathResource("demo/index.html");
    }

    @GetMapping("/demo/session")
    public String csrfToken(CsrfToken csrfToken) {
        return csrfToken.getToken();
    }

    @PostMapping("/demo/order")
    @RateLimiter(name = "createOrder")
    public OrderResponse submit(HttpSession session, @RequestParam(defaultValue = "SUCCESS") DemoScenario scenario) {
        String key;
        synchronized (WebUtils.getSessionMutex(session)) {
            key = (String) session.getAttribute(ORDER_KEY + scenario);
            if (key == null) {
                key = UUID.randomUUID().toString();
                trace.watch(key);
                trace.record(key, Hop.CHECKOUT, "Received the £70.77 order request.");
                session.setAttribute(ORDER_KEY + scenario, key);
            }
        }
        OrderResponse result = orders.createOrder(SAMPLE_ORDER, key, scenario);
        session.setAttribute(ORDER_ID + scenario, result.id());
        return result;
    }

    public record Progress(Long id, String status, List<DemoWorkerTrace.Entry> events) {}

    @GetMapping("/demo/progress")
    public ResponseEntity<Progress> progress(HttpServletRequest request,
                                            @RequestParam(defaultValue = "SUCCESS") DemoScenario scenario) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(ORDER_ID + scenario) instanceof Long id)) {
            return ResponseEntity.notFound().build();
        }
        OrderResponse order = orders.getOrderById(id);
        return ResponseEntity.ok(new Progress(id, order.status(), trace.snapshot(order.idempotencyKey())));
    }
}
