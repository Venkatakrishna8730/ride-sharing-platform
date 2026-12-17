# Stage 2: Real-Time Driver Location, Redis GEO & Live Moving Map

**Milestone Tag:** `stage-2` (`8a1fbff` / `7a58077`)  
**Goal:** Ingest high-frequency driver GPS streams over WebSockets, index coordinates in Redis GEO with automatic TTL presence eviction, and visualize the live fleet on an interactive map.

---

## What Was Built

- **Driver-Location Service (`services/driver-location`, Node.js `:8081`):**
  - Authenticated WebSocket server (`/ws/driver/location?token=<jwt>`) with ping/pong heartbeat sweep and single-active-socket enforcement per `driverId` (prevents ghost duplicate sessions).
  - Pipelined Redis ingestion (`redis.js`):
    - `GEOADD drivers:available <lon> <lat> <driverId>`
    - `SET driver:presence:{driverId} 1 EX 10`
    - `SET driver:meta:{driverId} <json> EX 10`
  - Proximity lookup (`GET /api/v1/drivers/nearby`) using Redis `GEOSEARCH ... WITHDIST WITHCOORD ASC` + batched `MGET` presence validation + lazy `ZREM` eviction of expired drivers.
- **API Gateway WebSocket Tunneling (`services/gateway/src/proxy.js`):**
  - Added raw HTTP `101 Switching Protocols` upgrade forwarding for `/ws/driver`.
- **Fleet Simulator & Moving Map UI:**
  - [driver-simulator.js](../../scripts/simulator/driver-simulator.js): Concurrent WebSocket driver simulator moving drivers smoothly across Bengaluru coordinates.
  - Interactive Leaflet + OpenStreetMap fleet viewer served at `http://localhost:8080/map`.
  - [test-stage-2-flow.sh](../../scripts/test-stage-2-flow.sh): Verifies 300 concurrent streaming drivers, sub-10ms geospatial query latency, and automatic 10s TTL eviction after disconnects.

---

## Key Engineering Choices

- **Why Redis GEO + TTL instead of PostgreSQL:** Raw telemetry at metropolitan scale reaches ~2,500–5,000 updates/sec (~7.88 TB/year). Redis pipelines ingest GPS pings in single round-trips and automatically evict stale/crashed drivers after 10 seconds without background cleanup jobs.

---

## Verify Stage 2

```bash
./scripts/test-stage-2-flow.sh
# Open http://localhost:8080/map to watch simulated drivers move in real time
```
