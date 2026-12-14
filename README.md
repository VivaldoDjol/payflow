# PayFlow · Asynchronous Payment Processing

[![CI](https://github.com/VivaldoDjol/payflow/actions/workflows/ci.yml/badge.svg)](https://github.com/VivaldoDjol/payflow/actions/workflows/ci.yml)

PayFlow uses **Java 21, Spring Boot, PostgreSQL and RabbitMQ** to process orders in the background. The gateway simulates payment approvals and failures. No real money moves.

You click **Pay** and the connection drops before you see a receipt. Did the order go through? Is it safe to try again?

I built PayFlow to explore how a checkout handles retries at two different points. At the API, an idempotency key lets the client recover the original order. In the worker, a database lock protects the payment decision if RabbitMQ delivers a message twice. The browser demo lets you follow both sides of the checkout, from the first HTTP response to the final database commit.

[Run the demo](#run-the-demo) · [Follow an order](#follow-an-order) · [Use the API](#use-the-api) · [Explore the tests](#testing-and-delivery) · [Limitations](#current-limitations)

## Run the demo

From the repository root, start the application and its dependencies with Docker Compose.

```bash
docker compose up -d --build
```

Once the [health check](http://localhost:8080/actuator/health) reports `UP`, open the [checkout demo](http://localhost:8080/demo). Each browser session gets one £70.77 order per scenario.

1. **Run success.** Watch the API return an order ID while the worker handles the payment. The timeline ends when PostgreSQL commits `PAID`.
2. **Retry the same request.** Compare the order IDs. The API returns the original order without publishing another payment request.
3. **Run failure.** Follow nine gateway attempts across four RabbitMQ deliveries. The last delivery records `FAILED`. Use the replay controls to inspect each step.

The browser scenarios have predictable outcomes and bypass the shared circuit breaker. To try the authenticated API with the breaker enabled, run `./demo.sh --replay-only`. The script uses Bash, curl and Python 3 to fetch a Keycloak token and check three requests.

| Checkout | HTTP response | What to look for |
| --- | --- | --- |
| £70.77 with a fresh key | `201 Created` | A new order ID |
| £70.77 with the same key | `201 Created` | The same ID and creation time, possibly a newer status |
| £77.77 with the same key | `409 Conflict` | The original payment remains unchanged |

## Follow an order

The HTTP endpoint and RabbitMQ listener run in the same Spring Boot application. For a new order, the client waits for the database save and the call to RabbitMQ to return. It can then use `GET /orders/{id}` to check the outcome while the worker handles gateway delays.

```mermaid
flowchart LR
    Client -->|POST /orders| API[Order API]
    API -->|Save PROCESSING| DB[(PostgreSQL)]
    API -->|Publish payment request| Q[[payment.queue]]
    API -.->|201 and order ID| Client
    Q --> Worker[Payment worker]
    Worker -->|Attempt payment| Gateway[Simulated gateway]
    Worker -->|Commit PAID or FAILED| DB
    Worker -->|Reject delivery| Delay[[payment.dlq]]
    Delay -->|After 5 seconds| Q
```

### When two checkouts arrive together

An initial lookup can tell [OrderService](src/main/java/com/gozzerks/payflow/service/OrderService.java) whether a key already exists. Two simultaneous requests can both see an empty result. PostgreSQL resolves the race through a unique constraint on the key.

The request that loses the insert reads the winning row and compares the payment details, just as it would on an ordinary replay. If there is no winning row, the service propagates the database error. This keeps an unrelated integrity failure from looking like a successful checkout.

The [concurrency test](src/test/java/com/gozzerks/payflow/integration/EdgeCaseIntegrationTest.java) sends ten requests with one key, split between £10 and £20. Either amount can win. Five callers should receive the same ID and the other five should receive `409`. **Counting database rows alone would miss a bug that returned nine server errors.**

### When two workers see the same order

Consider a worker approving a payment while another delivery has already exhausted its retries. Both could read `PROCESSING` and reach different decisions. The last write could turn an approved order into a failed one.

[PaymentService](src/main/java/com/gozzerks/payflow/service/PaymentService.java) takes a [row lock](src/main/java/com/gozzerks/payflow/repository/OrderRepository.java) before checking the order. The second worker waits for the first transaction to finish, then skips an order already marked `PAID` or `FAILED`. It also checks the key, currency and amount in case an old message refers to a reused order ID.

Holding a row lock is practical for a short simulation. A slow external gateway would tie up a database connection, and a rollback could never undo a charge the provider had already accepted. A real integration would need provider-side idempotency and a way to reconcile uncertain outcomes.

### Why nine attempts take four deliveries

Resilience4j retries a gateway error up to twice, with 500 ms between attempts. For API orders, the circuit breaker wraps those attempts, so a payment that succeeds on the third try counts as one successful call.

If all three attempts fail, [PaymentConsumer](src/main/java/com/gozzerks/payflow/event/PaymentConsumer.java) rejects the delivery. [RabbitMQ](src/main/java/com/gozzerks/payflow/config/RabbitMQConfig.java) holds it in `payment.dlq` for five seconds before routing it back. The consumer counts rejections from `payment.queue` in the `x-death` history. Expiry in the delay queue does not count as another failure.

| Delivery in the failure demo | Gateway attempts | Outcome |
| --- | --- | --- |
| Initial | 1–3 | Delay for five seconds |
| First redelivery | 4–6 | Delay for five seconds |
| Second redelivery | 7–9 | Delay for five seconds |
| Third redelivery | None | Mark the unfinished order `FAILED` |

If the final database write fails, the worker retries that write after the delay. If the order is missing or its details do not match, the worker logs and acknowledges the message. Repeating the same message cannot repair a missing order.

## Use the API

Spring Security validates bearer tokens issued by the local Keycloak realm. `POST /orders` requires `orders:write` and `GET /orders/{id}` requires `orders:read`. The browser demo uses a separate session and CSRF token.

Generate the **idempotency key before sending the first request** and keep it across timeouts. Omitting it or sending a blank value generates a new UUID on each request. Keys accept up to 64 ASCII letters, digits, underscores or hyphens.

The [request model](src/main/java/com/gozzerks/payflow/dto/CreateOrderRequest.java) accepts amounts from `0.01` to `177777.7777` and three uppercase currency letters. PayFlow rounds amounts to four decimal places with `HALF_UP` before comparison and publication. For example, GBP 70.77004 matches GBP 70.77, while GBP 70.77005 rounds to 70.7701 and conflicts under the same key.

<details>
<summary>Try a checkout from the terminal</summary>

Run these commands in one Bash session against the local Compose stack. The credentials belong to the [seeded development realm](config/keycloak/payflow-realm.json).

```bash
TOKEN=$(curl -fsS http://localhost:8180/realms/payflow/protocol/openid-connect/token \
  -d 'grant_type=password&client_id=payflow-app&client_secret=payflow-dev-secret' \
  -d 'username=testuser&password=testuser123' \
  --data-urlencode 'scope=openid orders:read orders:write' \
  | python3 -c 'import json, sys; print(json.load(sys.stdin)["access_token"])')

KEY=$(python3 -c 'import uuid; print(uuid.uuid4())')

create_order() {
  curl -sS http://localhost:8080/orders \
    -H "Authorization: Bearer $TOKEN" \
    -H "Idempotency-Key: $KEY" \
    -H 'Content-Type: application/json' \
    -d "{\"amount\":$1,\"currency\":\"GBP\"}"
}

ORDER=$(create_order 70.77)
echo "$ORDER" | python3 -m json.tool
ID=$(echo "$ORDER" | python3 -c 'import json, sys; print(json.load(sys.stdin)["id"])')

curl -fsS "http://localhost:8080/orders/$ID" -H "Authorization: Bearer $TOKEN"
```

Run `create_order 70.77` again to retrieve the original order, then `create_order 77.77` to see the conflict. Keep the same `KEY` for both calls.

</details>

The [exception handler](src/main/java/com/gozzerks/payflow/exception/GlobalExceptionHandler.java) returns problem details for application errors, including invalid input (`400`), missing orders (`404`) and key conflicts (`409`). The order creation limit is 50 requests per second per application instance. Excess requests receive `429`. Spring Security handles missing or invalid tokens (`401`) and insufficient scopes (`403`).

## Inspect a running checkout

| Local service | What to inspect |
| --- | --- |
| [Swagger UI](http://localhost:8080/swagger-ui/index.html) · [OpenAPI JSON](http://localhost:8080/v3/api-docs) | Request schemas, authentication and response codes |
| [RabbitMQ management](http://localhost:15672) | Watch a failed delivery move between queues. Sign in with `guest` / `guest` |
| [Zipkin](http://localhost:9411) | Follow a request across HTTP and RabbitMQ. Match trace IDs to structured application logs |
| [Actuator metrics](http://localhost:8080/actuator/metrics) · [Circuit breakers](http://localhost:8080/actuator/circuitbreakers) | Inspect application metrics and the state of `paymentGateway` |
| [Keycloak](http://localhost:8180) | Inspect the `payflow` realm and its scopes. Local admin credentials are `admin` / `admin` |

<details>
<summary>Development setup and failure simulation</summary>

To run the application from your IDE or terminal with JDK 21, start only its dependencies. Leave port 8080 free for the local app.

```bash
docker compose up -d db rabbitmq keycloak zipkin
./mvnw spring-boot:run
```

PostgreSQL listens on host port 5433 and RabbitMQ on 5672. Compare [local settings](src/main/resources/application.yml) with [Compose](docker-compose.yml) for container addresses and tracing configuration.

The regular simulator fails one in every ten attempts on average. Set `PAYMENT_FAILURE_RATE=0` to disable random failures or `1` to fail every attempt. The browser scenarios use their own outcomes.

Run `./demo.sh` to include validation and a burst of requests against the rate limiter. On the full Compose stack, `./demo.sh --dlq-demo` also restarts the app in always-fail mode and restores its normal configuration at the end. If interrupted, run `docker compose up -d --no-deps app` with your usual environment to restore it.

</details>

## Testing and delivery

Run the full suite with JDK 21 and Docker available to Testcontainers.

```bash
./mvnw clean verify
```

- [Service tests](src/test/java/com/gozzerks/payflow/service/OrderServiceEdgeCaseTest.java) use Mockito to force rare paths, including a losing insert and a failed broker publish.
- [Demo tests](src/test/java/com/gozzerks/payflow/controller/DemoControllerTest.java) use H2 and a mocked broker to hold an approval open while a second worker tries to mark the order failed.
- [Integration tests](src/test/java/com/gozzerks/payflow/integration/PaymentFlowIntegrationTest.java) exercise HTTP, PostgreSQL and RabbitMQ. [Testcontainers](src/test/java/com/gozzerks/payflow/config/TestcontainersConfiguration.java) provisions the database and broker.

[GitHub Actions](.github/workflows/ci.yml) runs verification on pushes and pull requests to `master`. JaCoCo enforces 77% line coverage per package and writes the report to `target/site/jacoco/index.html`. After a successful push to `master`, CI publishes the [Docker image](Dockerfile) to GitHub Container Registry with commit and `latest` tags.

## Current limitations

PayFlow is a local simulation. The demo and management endpoints are public, and the stack includes development credentials. Keep it on a trusted development machine.

- **Order ownership.** The API checks JWT scopes, but anyone with read access can retrieve an order by ID. All callers share the same pool of idempotency keys.
- **Event publication.** If the app crashes after saving an order but before publishing its payment request, the order can remain in `PROCESSING`. Retrying with the same key returns the order without sending a new event.
- **Circuit breaker timing.** Each blocked call counts towards the retry limit. An order can reach `FAILED` in about 15 seconds without reaching the gateway, while the circuit breaker stays open for 30 seconds.

Built by [Vivaldo Djol](https://github.com/VivaldoDjol) · [MIT License](LICENSE)
