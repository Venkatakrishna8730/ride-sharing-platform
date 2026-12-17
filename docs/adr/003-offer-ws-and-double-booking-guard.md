# ADR 003: Driver Offers via Location WebSocket & Two-Layer Double-Booking Guard

## Status
Accepted

## Context
During Stage 3 implementation, two critical architectural and correctness questions emerged:
1. **Offer & Acceptance Channel:** Should `Matching` publish ride offers through Kafka → `Notification` → Driver, or through `Driver-Location` over the driver's existing WebSocket?
2. **Concurrency Safety Under Load:** How do we guarantee zero double-booking when 25+ concurrent trip requests compete for the same nearby driver?

## Decisions

### 1. Driver Offers Route Through `Driver-Location` WebSocket + gRPC
- As refined in `docs/ride-platform-1-architecture.png` and `docs/ride-platform-2-ride-flow.png`:
  - **Drivers** maintain one persistent WebSocket to `driver-location` (`/ws/driver/location`), which handles both GPS ingestion and `OFFER` / `ACCEPT` / `DECLINE` frames (communicating with `matching` via gRPC `SendOffer`, `OfferAccepted`, and `OfferDeclined`).
  - **Riders** maintain one persistent WebSocket to `notification` (`/ws/notifications`), receiving durable Kafka `ride.events` (`DRIVER_ASSIGNED`, lifecycle events) and ephemeral Redis Pub/Sub live tracking (`trip:{tripId}:location`).
- **Internal Service Isolation:** `matching` (`:9084`) and `pricing` (`:9085`) expose **no REST endpoints** on `API Gateway`, preserving strict internal gRPC boundaries.

### 2. Two-Layer Double-Booking Guard (Redis Lua Promotion + Conditional SQL Update)
- Testing 25 concurrent trip requests against 1 online driver exposed a **TOCTOU race**: if `matching` deleted `claim:driver:{id}` immediately after `AssignDriver`, a concurrent thread holding a slightly stale `FindNearby` snapshot could acquire `SET claim:driver:{id} ... NX` and dispatch a second offer.
- **Mitigation:**
  1. **Redis Lock Promotion (Lua):** On `AssignDriver` success, `matching` atomically promotes `claim:driver:{driverId}` from `{tripId}` to `ON_TRIP:{tripId}` (`EX 7200`) via a Lua script instead of deleting it. `driver-location` clears `claim:driver:{driverId}` only when `TripService` invokes `UpdateDriverStatus(AVAILABLE)` upon `COMPLETED` or `CANCELLED`.
  2. **Conditional PostgreSQL Guard + Outbox Atomicity:** `TripService.AssignDriver` executes `UPDATE trips SET driver_id = :driverId, status = 'ACCEPTED' ... WHERE id = :tripId AND status IN ('REQUESTED', 'MATCHING')` and inserts `DriverAssigned` into `trip_outbox` (with `idempotency_key`) in the **same transaction**.

## Consequences
- Drivers require only a single WebSocket connection, and `OFFER` delivery latency avoids an extra Kafka hop.
- Under heavy concurrent contention, at most one trip can claim and durably assign a driver even across stale geospatial reads or lock-TTL boundaries.
