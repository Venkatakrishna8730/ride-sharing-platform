# Stage 3: Dynamic Pricing, Atomic Matching, Transactional Outbox & Notifications

**Milestone Tag:** `stage-3` (`b95f4b6`)  
**Goal:** Complete the end-to-end ride dispatch loop with gRPC service-to-service contracts, surge pricing with Resilience4j fallback, zero-double-booking Redis locks, Transactional Outbox + Kafka, and real-time Rider WebSocket tracking.

---

## What Was Built

- **Shared gRPC Contracts (`proto/`):** `driver_location.proto` (`:9081`), `trip.proto` (`:9083`), `matching.proto` (`:9084`), `pricing.proto` (`:9085`).
- **Pricing Service (`services/pricing`, Spring Boot HTTP `:8085` / gRPC `:9085`):**
  - Haversine distance + ~1 km zone surge multiplier (`1.0x`–`2.5x`), Kafka `ride.events` demand consumer (`DemandKafkaConsumer`), Redis demand counters (`surge:demand:*`), and cache-stampede protection (`CompletableFuture` single-flight coalescer + Redis `surge:lock:*`).
- **Matching Service (`services/matching`, Spring Boot HTTP `:8084` / gRPC `:9084`):**
  - Queries `driver-location` (`FindNearby`), fetches surge fare from `pricing` (`GetFare` wrapped in a Resilience4j `CircuitBreaker` falling back to `$2.50 + $1.75/km`), claims drivers atomically via `SET claim:driver:{id} {tripId} NX PX 15000`, dispatches `OFFER` via `driver-location`, handles 15s offer timeouts & decline cascades, and falls back to `NO_DRIVERS_AVAILABLE` after a 3s empty-search grace retry.
- **Trip Outbox, Kafka Relay & gRPC (`services/trip`):**
  - Added `V2__create_trip_outbox_table.sql`, `OutboxRelayScheduler` (`FOR UPDATE SKIP LOCKED` → Kafka `ride.events` keyed by `tripId`), unified `TripEventType` enum, `TripGrpcServer.AssignDriver` (conditional `UPDATE trips ... WHERE status IN ('REQUESTED','MATCHING')` + idempotency key + outbox row in one transaction), and post-commit `AVAILABLE` driver reset on `COMPLETED` / `CANCELLED`.
- **Notification Service (`services/notification`, Node.js `:8087`):**
  - Authenticated `/ws/notifications` WebSocket server (`conn:{userId}` in Redis), idempotent `ride.events` Kafka consumer (`DRIVER_ASSIGNED`, `TRIP_COMPLETED`, etc.), and Redis `PSUBSCRIBE trip:*:location` live GPS relay.
- **Observability UIs & Tooling:** Deployed `kafka-ui` (`:8090`), `redis-commander` (`:8091`), and `adminer` (`:8092`), plus [port-forward-all.sh](../../scripts/port-forward-all.sh), [rebuild-images.sh](../../scripts/rebuild-images.sh), [implementation-reference.md](../implementation-reference.md), [stage-3-manual-testing-guide.md](../stage-3-manual-testing-guide.md), and [test-stage-3-flow.sh](../../scripts/test-stage-3-flow.sh).

---

## Real Bugs Caught & Fixed

1. **TOCTOU Double-Booking Race:** Caught by the 25-request concurrency test (`stage3-e2e.py`) — releasing `claim:driver:{id}` immediately after `AssignDriver` allowed a concurrent match with an in-flight `FindNearby` snapshot to re-claim the same driver. Fixed by promoting `claim:driver:{id}` to `ON_TRIP:{tripId}` (`EX 7200`) via an atomic Lua script until trip completion/cancellation ([ADR 003](../adr/003-offer-ws-and-double-booking-guard.md)).
2. **Offer Timeout vs Redis TTL Race:** Giving `match:offer:{tripId}` `+5s` over the 15s deadline ensures `timeoutScheduler` can atomically consume and cascade expired offers.
3. **Architecture Boundary Cleanup:** Removed unplanned `MatchingController` / `PricingController` REST routes so `Matching` and `Pricing` remain internal gRPC/Kafka services.
4. **Minikube JVM & Probe Tuning:** Fixed `OutOfMemoryError: Metaspace` (`-Xms48m -Xmx128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=144m`), Kafka `startupProbe` ClusterIP deadlock (`tcpSocket: 9092`), `KAFKA_HEAP_OPTS="-Xmx192m -Xms96m"`, and duplicate pods on rollouts (`strategy: Recreate`).

---

## Verify Stage 3

```bash
./scripts/port-forward-all.sh
./scripts/test-stage-3-flow.sh
```
