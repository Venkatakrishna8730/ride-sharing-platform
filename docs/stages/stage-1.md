# Stage 1: Core Services, JWT Gateway & Trip Lifecycle State Machine

**Milestone Tag:** `stage-1` (`778701e`)  
**Goal:** Stand up the edge API Gateway, User/Auth service, and Trip Lifecycle service with strict state-machine integrity and isolated Flyway migrations.

---

## What Was Built

- **API Gateway (`services/gateway`, Node.js `:8080`):**
  - HS512/HS256 JWT validation (`src/jwt.js`), token-bucket rate limiter (`src/rateLimiter.js`), streaming reverse proxy (`src/proxy.js`), and trusted context propagation (`X-User-Id`, `X-User-Role`, `X-User-Email`, `X-Request-Id`).
- **User/Auth Service (`services/user-auth`, Spring Boot `:8082`):**
  - Registration & login (`RIDER`, `DRIVER`, `ADMIN`), BCrypt(12) password hashing, JWT issuance (`JwtTokenProvider`), PostgreSQL `users` table (`V1__create_users_table.sql`).
- **Trip Service (`services/trip`, Spring Boot `:8083`):**
  - `Trip` aggregate with embedded `GeoLocation` (Haversine distance) & `Money` value objects, PostgreSQL `trips` table (`V1__create_trips_table.sql`), and REST endpoints (`/api/v1/trips`).
  - Declarative `TripStatus` enum transition matrix enforcing strict state transitions and returning `409 Conflict` on invalid jumps (e.g., `REQUESTED -> COMPLETED`).
- **API Docs & Tests:** [api-reference.md](../api/api-reference.md), [postman_collection.json](../api/postman_collection.json), and [test-stage-1-flow.sh](../../scripts/test-stage-1-flow.sh).

---

## Key Engineering Lessons & Fixes

1. **Declarative State Matrix (`9e648dc`):** Replaced verbose per-state boilerplate classes with a concise `Map<TripStatus, Set<TripStatus>>` inside `TripStatus`, keeping transition rules auditable in one place.
2. **Multi-Service Flyway Isolation (`9ce542a`):** Because `user-auth` and `trip` share the `ride_platform` PostgreSQL database, each service uses an isolated `spring.flyway.table` (`flyway_auth_history`, `flyway_trip_history`) with `baseline-on-migrate: true`.
3. **JVM Startup Probes (`d597f25`):** Added `/actuator/health` and Kubernetes `startupProbe` grace periods so slow cold Spring Boot boots on 2 CPUs aren't killed prematurely by `livenessProbe`.

---

## Verify Stage 1

```bash
./scripts/test-stage-1-flow.sh
```
