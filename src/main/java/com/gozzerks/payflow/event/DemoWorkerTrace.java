package com.gozzerks.payflow.event;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.springframework.stereotype.Component;

/** Local demo instrumentation. A session owns its key; expired sessions can be collected. */
@Component
public class DemoWorkerTrace {
    // Three deliveries with three gateway attempts each produce 39 hops, including the final commit.
    private static final int MAX_ENTRIES = 64;

    public enum Hop {
        CHECKOUT("Checkout", "Order API"),
        SAVED("Order API", "PostgreSQL"),
        PUBLISH("Order API", "RabbitMQ"),
        DELIVERED("RabbitMQ", "Payment worker"),
        LOADED("PostgreSQL", "Payment worker"),
        ATTEMPT("Payment worker", "Simulated gateway"),
        APPROVED("Simulated gateway", "Payment worker"),
        ERROR("Simulated gateway", "Payment worker"),
        DELAYED("Payment worker", "RabbitMQ"),
        REDELIVERED("RabbitMQ", "Payment worker"),
        COMMITTED("Payment worker", "PostgreSQL");

        private final String from;
        private final String to;

        Hop(String from, String to) {
            this.from = from;
            this.to = to;
        }
    }

    public record Entry(Instant time, Hop hop, String from, String to, String message) {}

    private final Map<String, List<Entry>> sessions = new WeakHashMap<>();

    public synchronized void watch(String sessionKey) {
        sessions.computeIfAbsent(sessionKey, ignored -> new ArrayList<>());
    }

    public synchronized void record(String key, Hop hop, String message) {
        List<Entry> entries = sessions.get(key);
        int limit = hop == Hop.COMMITTED ? MAX_ENTRIES : MAX_ENTRIES - 1;
        // A late duplicate must not hide the commit marker used by the browser to stop polling.
        if (entries != null && entries.size() < limit && (entries.isEmpty() || entries.getLast().hop() != Hop.COMMITTED)) {
            entries.add(new Entry(Instant.now(), hop, hop.from, hop.to, message));
        }
    }

    public synchronized List<Entry> snapshot(String key) {
        return List.copyOf(sessions.getOrDefault(key, List.of()));
    }
}
