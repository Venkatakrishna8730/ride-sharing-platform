# Flagship Ride-Sharing Platform (Build in Public)

A polyglot microservices ride-hailing platform engineered on **Kubernetes (Minikube)** with **Spring Boot (Java 21)**, **Node.js**, **gRPC**, **WebSockets**, **Apache Kafka (KRaft)**, **Redis GEO & Pub/Sub**, and **PostgreSQL**, built stage-by-stage in public.

![System Architecture](docs/ride-platform-1-architecture.png)

---

## Build-in-Public Stage Progress

| Stage | Scope | Key Distributed Systems Patterns | Tag / Status | Walkthrough |
| :--- | :--- | :--- | :--- | :--- |
| **Stage 0** | Foundations, Design & K8s Infra | Polyglot split, capacity math, Kafka KRaft, Kustomize | `stage-0` ✅ | [docs/stages/stage-0.md](docs/stages/stage-0.md) |
| **Stage 1** | Gateway, User/Auth & Trip Service | JWT propagation, token-bucket rate limit, declarative FSM, isolated Flyway | `stage-1` ✅ | [docs/stages/stage-1.md](docs/stages/stage-1.md) |
| **Stage 2** | Real-Time Driver Location & Fleet Map | WebSocket GPS streaming, Redis `GEOADD`/`GEOSEARCH`, 10s presence TTL, Leaflet `/map` | `stage-2` ✅ | [docs/stages/stage-2.md](docs/stages/stage-2.md) |
| **Stage 3** | Pricing, Atomic Matching, Outbox & Notifications | gRPC contracts, Redis Lua `claim:driver:*` locks, Resilience4j fallback, Transactional Outbox (`SKIP LOCKED`), Kafka `ride.events`, Redis Pub/Sub live tracking | `stage-3` ✅ | [docs/stages/stage-3.md](docs/stages/stage-3.md) |
| **Stage 4** | Payment Saga & GraphQL BFF | Idempotent payments, Saga compensation, Apollo DataLoader CQRS read model | Planned 🔜 | — |
| **Stage 5** | React UI, Observability, Load & Chaos | Rider/Driver/Admin UI (`web/`), k6 load tests, chaos engineering, OpenTelemetry | Planned 🔜 | — |

---

## Architecture & Ride Flow

![Ride Flow Sequence](docs/ride-platform-2-ride-flow.png)

- **System Design & Capacity Math:** [docs/design.md](docs/design.md)
- **Implementation Reference (Ports, Schemas, Redis Keys, Kafka Topics):** [docs/implementation-reference.md](docs/implementation-reference.md)
- **ADRs:**
  - [ADR 001: Polyglot Language Split](docs/adr/001-polyglot-language-split.md)
  - [ADR 002: Datastores & Kafka KRaft](docs/adr/002-datastores-and-messaging.md)
  - [ADR 003: Driver Offers over Location WS & Two-Layer Double-Booking Guard](docs/adr/003-offer-ws-and-double-booking-guard.md)
- **API & Testing Guides:** [docs/api/api-reference.md](docs/api/api-reference.md) · [docs/stage-3-manual-testing-guide.md](docs/stage-3-manual-testing-guide.md) · [docs/api/postman_collection.json](docs/api/postman_collection.json)
- **Screenshots Checklist:** [docs/images/README.md](docs/images/README.md)

---

## Quickstart (Minikube)

### 1. Prerequisites
- `minikube` (`>= 3584 MB` RAM recommended for all 13 pods including observability UIs) & `kubectl >= v1.28`
- Docker, Java 21, Node.js `>= 20`, Python 3 (for Stage 3 E2E verification)

### 2. Build All Images & Deploy Full Stack
```bash
minikube start --memory=3584 --cpus=2
./scripts/rebuild-images.sh --deploy
```

### 3. Port-Forward API Gateway & Observability UIs
```bash
./scripts/port-forward-all.sh
```
- **API Gateway & Live Fleet Map:** `http://localhost:8080` (`http://localhost:8080/map`)
- **Kafka UI:** `http://localhost:8090`
- **Redis Commander:** `http://localhost:8091`
- **Adminer (PostgreSQL):** `http://localhost:8092` (Server: `postgres.ride-platform.svc.cluster.local`, User: `postgres`, Password: `postgrespassword`, DB: `ride_platform`)

### 4. Run End-to-End Verifications
```bash
./scripts/test-stage-1-flow.sh
./scripts/test-stage-2-flow.sh
./scripts/test-stage-3-flow.sh
```
