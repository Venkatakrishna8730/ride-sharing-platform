# Ride-Sharing Platform: Detailed Architecture & Implementation Reference

**Scope:** Ground-truth technical reference covering implemented services (Stages 0–3), internal/external contracts, datastore schemas, Redis keys, Kafka topics, and architectural boundaries for upcoming stages (Stage 4+: Payment Saga, GraphQL BFF, React UI, Observability, Load & Chaos testing).

**Source Architecture Diagrams:**
- [System Architecture & Communication Links](ride-platform-1-architecture.png)
- [Ride Flow Sequence Diagram (Setup, Matching, Assignment, Live Streaming)](ride-platform-2-ride-flow.png)
- [High-Level System Design](design.md)
- [ADRs](adr/001-polyglot-language-split.md)

---

## 1. Service Boundaries & Port Matrix

Every service runs in Kubernetes namespace `ride-platform`. Internal service-to-service synchronous calls use **gRPC**; asynchronous domain events use **Kafka**; edge-to-client communication uses **REST**, **GraphQL**, or **WebSockets** exclusively through the **API Gateway**.

| Service | Stack | HTTP / WS Port | gRPC Port | Datastores Owned | Exposure Rule (per Architecture Diagram) | Status |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **API Gateway** | Node.js | `8080` (NodePort `30080`) | — | In-memory buckets *(target: Redis)* | Public Edge Entrypoint | Stage 1–3 |
| **User/Auth** | Spring Boot 3.3.4 (Java 21) | `8082` | — | PostgreSQL (`users`) | Via Gateway REST (`/api/v1/auth`, `/api/v1/users`) | Stage 1 |
| **Trip** | Spring Boot 3.3.4 (Java 21) | `8083` | `9083` | PostgreSQL (`trips`, `trip_outbox`) | Via Gateway REST (`/api/v1/trips`) + Internal gRPC (`9083`) | Stage 1 & 3 |
| **Driver-Location** | Node.js (`ws`) | `8081` | `9081` | Redis (`GEO`, TTL presence, meta, Pub/Sub) | Via Gateway WS (`/ws/driver`), HTTP (`/api/v1/drivers`, `/map`), Internal gRPC (`9081`) | Stage 2 & 3 |
| **Matching** | Spring Boot 3.3.4 (Java 21) | `8084` *(Actuator)* | `9084` | Redis (`claim:driver:*`, match state) | **Internal gRPC Only** | Stage 3 |
| **Pricing** | Spring Boot 3.3.4 (Java 21) | `8085` *(Actuator)* | `9085` | Redis (`surge:*` counters & cache) | **Internal gRPC + Kafka Consumer Only** | Stage 3 |
| **Notification** | Node.js (`ws`) | `8087` | — | Redis (`conn:*`, dedup, trip-rider map) | Via Gateway WS (`/ws/notifications`) | Stage 3 |
| **Payment** *(Planned)* | Spring Boot (Java 21) | `8086` | `9086` | PostgreSQL (`payments`, `receipts`, Saga state) | Internal gRPC (from Trip) + Kafka (`ride.events` / saga) | Stage 4 |
| **GraphQL BFF** *(Planned)* | Node.js (Apollo Server) | `4000` | — | CQRS Read Model (from Kafka + DB replicas) | Via Gateway GraphQL (`/graphql`) | Stage 4 |

---

## 2. Infrastructure & Messaging Topology

### 2.1 Kubernetes Infrastructure (`deploy/k8s/infrastructure/`)
- **PostgreSQL 16:** `postgres.ride-platform.svc.cluster.local:5432`, database `ride_platform`.
  - Flyway migration histories are isolated per service (`spring.flyway.table`):
    - `user-auth`: `flyway_auth_history`
    - `trip`: `flyway_trip_history`
    - *(Planned `payment`)*: `flyway_payment_history`
- **Redis 7.2:** `redis.ride-platform.svc.cluster.local:6379`.
  - Treated as disposable state: rebuilt from PostgreSQL, Kafka, or the next driver GPS heartbeat.
- **Apache Kafka 3.8 (KRaft mode):** `kafka.ride-platform.svc.cluster.local:9092` (3 partitions default, single-node KRaft controller/broker).

### 2.2 Kafka Topics & Consumer Groups

| Topic | Partition Key | Producer(s) | Consumer Group(s) | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| `ride.events` | `tripId` (`aggregate_id`) | `trip-service` (`OutboxRelayScheduler`) | `notification-service`, `pricing-service`, *(future: `payment-service`, `graphql-bff`)* | Strict per-trip ordered lifecycle events from transactional outbox |
| `driver.location` | `driverId` | `driver-location-service` | *(future: archival / analytics / `graphql-bff`)* | High-volume raw driver telemetry history stream |
| `ride.events.dlq` *(Planned)* | `tripId` | Consumer retry/DLQ handlers | Ops / replay tooling | Dead-letter topic for poisoned messages |

---

## 3. Authentication, Security & Gateway Rules

### 3.1 JWT Contract (`services/user-auth` → `services/gateway` / WS Services)
- **Algorithm:** `HS512` (Gateway & WS services accept `HS256`, `HS384`, `HS512` via shared `JWT_SECRET`).
- **Expiration:** `86400000 ms` (24 hours).
- **Claims:**
  - `sub`: User UUID (`users.id`)
  - `email`: User email
  - `role`: `RIDER` | `DRIVER` | `ADMIN`
  - `name`: Full name
  - `iat`, `exp`

### 3.2 Gateway Header Propagation (`services/gateway`)
For authenticated HTTP routes, `gateway` validates the `Authorization: Bearer <token>` header and injects:
- `X-User-Id`: `claims.sub` (UUID)
- `X-User-Role`: `claims.role` (defaults to `RIDER`)
- `X-User-Email`: `claims.email`
- `X-Request-Id`: `req.headers['x-request-id']` or generated `crypto.randomUUID()`

### 3.3 Public vs Protected Routes at Gateway
- **Public HTTP prefixes:** `/health`, `/api/v1/auth/register`, `/api/v1/auth/login`, `/api/v1/drivers`, `/map`.
- **Protected HTTP routes:** `/api/v1/users/**`, `/api/v1/trips/**` (plus planned `/graphql`).
- **WebSocket Upgrade routes (JWT verified at upstream service via `?token=` query param):**
  - `/ws/driver/location` → `driver-location-service:8081`
  - `/ws/notifications` → `notification-service:8087`

---

## 4. Database Schemas (PostgreSQL)

### 4.1 `users` (`services/user-auth`, Flyway `V1__create_users_table.sql`)
- `id UUID PRIMARY KEY`
- `email VARCHAR(255) NOT NULL UNIQUE`
- `password_hash VARCHAR(255) NOT NULL` (BCrypt strength 12)
- `full_name VARCHAR(255) NOT NULL`
- `phone_number VARCHAR(50)`
- `role VARCHAR(50) NOT NULL` (`RIDER`, `DRIVER`, `ADMIN`)
- `status VARCHAR(50) NOT NULL DEFAULT 'ACTIVE'`
- `created_at`, `updated_at` (`TIMESTAMPTZ`)
- Indexes: `idx_users_email`, `idx_users_role`, `idx_users_phone`.

### 4.2 `trips` (`services/trip`, Flyway `V1__create_trips_table.sql`)
- `id UUID PRIMARY KEY`
- `rider_id UUID NOT NULL`
- `driver_id UUID` *(nullable until assigned)*
- `status VARCHAR(50) NOT NULL`
- `pickup_latitude`, `pickup_longitude` (`DOUBLE PRECISION NOT NULL`), `pickup_address TEXT`
- `dropoff_latitude`, `dropoff_longitude` (`DOUBLE PRECISION NOT NULL`), `dropoff_address TEXT`
- `fare_estimate NUMERIC(10, 2) NOT NULL`, `actual_fare NUMERIC(10, 2)`, `currency VARCHAR(10) NOT NULL DEFAULT 'USD'`
- `cancellation_reason TEXT`, `cancelled_by VARCHAR(50)`
- `created_at`, `updated_at` (`TIMESTAMPTZ`)
- Indexes: `idx_trips_rider_history(rider_id, created_at DESC)`, `idx_trips_driver(driver_id)`, `idx_trips_status(status)`.

### 4.3 `trip_outbox` (`services/trip`, Flyway `V2__create_trip_outbox_table.sql`)
- `id UUID PRIMARY KEY` (also used as `eventId` in JSON payload)
- `aggregate_type VARCHAR(50) NOT NULL` (`'TRIP'`)
- `aggregate_id UUID NOT NULL` (`trip_id` — Kafka partition key)
- `event_type VARCHAR(100) NOT NULL` (`TripEventType` enum: `TRIP_REQUESTED`, `TRIP_MATCHING_STARTED`, `DRIVER_ASSIGNED`, `TRIP_ARRIVING`, `TRIP_STARTED`, `TRIP_COMPLETED`, `TRIP_CANCELLED`, `NO_DRIVERS_AVAILABLE`)
- `payload TEXT NOT NULL` (JSON envelope)
- `status VARCHAR(20) NOT NULL DEFAULT 'PENDING'` (`PENDING`, `PUBLISHED`)
- `idempotency_key VARCHAR(255)`
- `created_at TIMESTAMPTZ`, `published_at TIMESTAMPTZ`
- Indexes: `idx_trip_outbox_pending(status, created_at)`, unique partial `idx_trip_outbox_idempotency(idempotency_key) WHERE idempotency_key IS NOT NULL`.

---

## 5. Redis Keyspace & Pub/Sub Reference

| Key / Channel Pattern | Type | TTL | Owner | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| `drivers:available` | GEO Sorted Set | None *(lazy-evicted on query)* | `driver-location` | Active driver coordinates (`GEOADD` / `GEOSEARCH`) |
| `driver:presence:{driverId}` | String (`"1"`) | `10s` (`PRESENCE_TTL_SEC`) | `driver-location` | Liveness flag; auto-expires disconnected drivers |
| `driver:meta:{driverId}` | JSON String | `10s` (`PRESENCE_TTL_SEC`) | `driver-location` | `{ bearing, speed, status, activeTripId, updatedAt }` |
| `driver:active_trip:{driverId}` | String (`tripId`) | `7200s` | `driver-location` | Tracks active trip across GPS pings so `ON_TRIP` & `tripId` persist |
| `claim:driver:{driverId}` | String (`tripId`) | `15000ms` (`NX PX`) | `matching` | Mutual exclusion lock during 15s offer window (Lua-verified unlock) |
| `match:offer:{tripId}` | String (`driverId`) | `15000ms` | `matching` | Tracks currently offered driver (Lua atomic consume on accept/decline/timeout) |
| `match:ctx:{tripId}` | JSON String | `600s` | `matching` | Cached pickup/dropoff/fare/surge context for cascade retries |
| `trip:rejected:{tripId}` | Set (`driverId`) | `600s` | `matching` | Drivers who declined, timed out, or failed WS delivery for this trip |
| `surge:demand:{zoneId}` | Counter (Integer) | `300s` | `pricing` | Sliding-window demand per ~1km grid cell (`lat:lon` rounded to 2 decimals) |
| `surge:zone:{zoneId}` | String (Double) | `30s` | `pricing` | Cached surge multiplier (`1.0`–`2.5`) |
| `surge:lock:{zoneId}` | String (`"1"`) | `2000ms` (`NX PX`) | `pricing` | Distributed stampede lock (paired with in-JVM `CompletableFuture` coalescer) |
| `conn:{userId}` | String (`instanceId`) | `60s` (`CONN_TTL_SEC`) | `notification` | Active Rider/User WebSocket connection presence (refreshed on pong) |
| `notif:dedup:{eventId}` | String (`"1"`) | `3600s` (`NX EX`) | `notification` | Idempotent Kafka consumer deduplication |
| `trip:rider:{tripId}` | String (`riderId`) | `7200s` | `notification` | Maps `tripId` → `riderId` for Redis Pub/Sub live tracking fan-out |
| `trip:{tripId}:location` | **Pub/Sub Channel** | Ephemeral | `driver-location` → `notification` | Real-time driver coordinates pushed to Rider WS during an active trip |

---

## 6. Trip Lifecycle State Machine (`TripStatus.java`)

```
REQUESTED ──▶ MATCHING ──▶ ACCEPTED ──▶ ARRIVING ──▶ IN_PROGRESS ──▶ COMPLETED (terminal)
    │            │            │            │
    ├────────────┴────────────┴────────────┴──▶ CANCELLED (terminal)
    │            │
    └────────────┴──▶ NO_DRIVERS_AVAILABLE (terminal)
    │
    └──(direct gRPC AssignDriver)──▶ ACCEPTED
```

- **Allowed transitions:**
  - `REQUESTED` → `MATCHING`, `ACCEPTED`, `NO_DRIVERS_AVAILABLE`, `CANCELLED`
  - `MATCHING` → `ACCEPTED`, `NO_DRIVERS_AVAILABLE`, `CANCELLED`
  - `ACCEPTED` → `ARRIVING`, `CANCELLED`
  - `ARRIVING` → `IN_PROGRESS`, `CANCELLED`
  - `IN_PROGRESS` → `COMPLETED`
  - `COMPLETED`, `CANCELLED`, `NO_DRIVERS_AVAILABLE` → `{}` (terminal)
- **Step 14 Concurrency Guard (`TripRepository.assignDriverConditionally`):**
  Native SQL `UPDATE trips SET driver_id = :driverId, status = 'ACCEPTED', fare_estimate = ... WHERE id = :tripId AND status IN ('REQUESTED', 'MATCHING')` runs inside the same `@Transactional` block as inserting `DriverAssigned` into `trip_outbox`. Together with Redis `claim:driver:{driverId}` (`NX PX 15000`), this prevents double-booking even if a Redis lock expires right at a boundary.

---

## 7. End-to-End Contract Flows

### 7.1 Internal gRPC Contracts (`proto/`)
1. **`proto/matching.proto` (`MatchingService` on `:9084`):**
   - `RequestMatch(trip_id, rider_id, pickup, dropoff, currency)` — called by `trip` after DB commit.
   - `OfferAccepted(trip_id, driver_id)` — called by `driver-location` on Driver WS `ACCEPT`.
   - `OfferDeclined(trip_id, driver_id)` — called by `driver-location` on Driver WS `DECLINE`.
2. **`proto/driver_location.proto` (`DriverLocationService` on `:9081`):**
   - `FindNearby(latitude, longitude, radius_km, limit, only_available)` — called by `matching`.
   - `SendOffer(driver_id, trip_id, rider_id, pickup, dropoff, fare_estimate, currency, surge_multiplier, expires_at_epoch_ms)` — called by `matching` to push `OFFER` down Driver WS.
   - `UpdateDriverStatus(driver_id, status, active_trip_id)` — called by `matching` on assignment (`ON_TRIP`).
3. **`proto/pricing.proto` (`PricingService` on `:9085`):**
   - `GetFare(pickup, dropoff, currency, available_drivers)` — called by `matching` (wrapped in Resilience4j `CircuitBreaker`: failure threshold 50%, sliding window 10, open wait 15s, static fallback `$2.50 + $1.75/km` at `1.0x` surge).
4. **`proto/trip.proto` (`TripService` on `:9083`):**
   - `AssignDriver(trip_id, driver_id, fare_amount, currency, idempotency_key)` — called by `matching` on `OfferAccepted`.
   - `MarkNoDriversAvailable(trip_id, reason)` — called by `matching` when all nearby candidates decline/expire or none exist.

### 7.2 WebSocket Contracts
- **Driver WebSocket (`/ws/driver/location?token=<driverJwt>` → `driver-location:8081`):**
  - Client → Server (Telemetry): `{ latitude, longitude, bearing?, speed?, status?, tripId? }` → Ack `{ ack: true, timestamp }`.
  - Server → Client (Offer): `{ type: "OFFER", tripId, riderId, pickupLatitude, pickupLongitude, pickupAddress, dropoffLatitude, dropoffLongitude, dropoffAddress, fareEstimate, currency, surgeMultiplier, expiresAt }`.
  - Client → Server (Decision): `{ type: "ACCEPT" | "DECLINE", tripId }` → Ack `{ type: "OFFER_ACK", action, tripId, success, message }`.
- **Rider WebSocket (`/ws/notifications?token=<riderJwt>` → `notification:8087`):**
  - Server → Client (Greeting): `{ type: "CONNECTED", userId, role, message }`.
  - Server → Client (Lifecycle from Kafka `ride.events`): `{ type: "DRIVER_ASSIGNED" | "TRIP_ARRIVING" | "TRIP_STARTED" | "TRIP_COMPLETED" | "TRIP_CANCELLED" | "NO_DRIVERS_AVAILABLE", eventId, tripId, riderId, driverId, status, fareEstimate, currency, etaMinutes, occurredAt }`.
  - Server → Client (Live GPS from Redis Pub/Sub): `{ type: "DRIVER_LOCATION", tripId, driverId, latitude, longitude, bearing, speed, timestamp }`.

---

## 8. Resolved Refinements & Remaining Notes (Before Stage 4)

The following Stage 3 alignment refinements have been completed:
- **Removed Out-of-Spec Edge REST Routes:** Deleted `MatchingController`, `PricingController`, and Gateway `/api/v1/matches` & `/api/v1/pricing` proxy routes so `Matching` and `Pricing` remain strictly internal gRPC / Kafka services per [ride-platform-1-architecture.png](ride-platform-1-architecture.png).
- **Unified Canonical `TripEventType` Enum:** `TripService` (`TripEventType` Java enum), `PricingService` (`DemandKafkaConsumer`), and `NotificationService` (`TRIP_EVENT_TYPES` constants) all use identical `UPPER_SNAKE_CASE` names (`TRIP_REQUESTED`, `DRIVER_ASSIGNED`, `TRIP_ARRIVING`, `TRIP_STARTED`, `TRIP_COMPLETED`, `TRIP_CANCELLED`, `NO_DRIVERS_AVAILABLE`), removing any cross-service translation map.
- **Driver Reset on Trip Completion/Cancellation:** `TripServiceImpl` invokes `DriverLocationGrpcClient.markDriverAvailable(driverId)` after commit whenever an assigned trip transitions to `COMPLETED` or `CANCELLED`.

Remaining items to address in Stage 4+:
1. **Gateway Rate Limiter Storage (`services/gateway/src/rateLimiter.js`):**
   - Currently uses an in-process JS `Map` instead of Redis token buckets (`ride-platform-1-architecture.png` specifies `rate limiting (Redis token bucket)`), which only enforces per-pod limits when scaled to `replicas > 1`.
2. **Driver Simulator ID Format (`scripts/simulator/driver-simulator.js`):**
   - Uses string IDs (`driver-0042`), whereas PostgreSQL `trips.driver_id` is `UUID`. Any end-to-end matching test that persists assignments to `trips` must use valid `UUID` driver IDs (as done in [stage3-e2e.py](scripts/stage3-e2e.py)).

---

## 9. Planned Contracts for Next Stages (Stage 4+)

To prevent drift when implementing Stages 4 and 5:
- **Stage 4A — `services/payment` (Spring Boot, HTTP `:8086`, gRPC `:9086`):**
  - Owns PostgreSQL `payments` and `receipts` tables (`flyway_payment_history`) with `idempotency_key` unique constraints.
  - Communicates via **gRPC** with `Trip Service` (Saga step on `COMPLETED`) and **Kafka** (`ride.events` saga events + compensating transaction on failure). **No direct Gateway REST route** in the architecture diagram (receipts can be surfaced via `Trip` or `GraphQL BFF`).
- **Stage 4B — `services/graphql-bff` (Node.js Apollo Server, `:4000`):**
  - Exposed via **Gateway** at `/graphql` for Rider/Driver history and Admin dashboard (`trips, drivers, earnings`).
  - Consumes Kafka `ride.events` to maintain a CQRS read model and uses **DataLoader** batching to prevent N+1 queries.
- **Stage 5 — `web/`, `loadtest/`, `chaos/`, Observability:**
  - React + Leaflet frontend (`web/`) for Rider, Driver, and Admin views using only Gateway REST, GraphQL, and the two WebSocket endpoints.
  - k6 load tests (`loadtest/`), chaos scripts (`chaos/`), OpenTelemetry/Jaeger tracing (`traceparent`), and Prometheus/Grafana metrics.
