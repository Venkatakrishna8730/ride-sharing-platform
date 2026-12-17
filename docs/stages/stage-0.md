# Stage 0: Foundations, Architecture Design & Kubernetes Infrastructure

**Milestone Tag:** `stage-0` (`3c77a59`)  
**Goal:** Establish polyglot monorepo structure, system design & capacity math, Architecture Decision Records (ADRs), and local Kubernetes infrastructure before writing application code.

---

## What Was Built

- **Monorepo Layout:** Service directories under `services/` (`gateway`, `user-auth`, `trip`, `matching`, `pricing`, `payment`, `driver-location`, `notification`, `graphql-bff`), shared `proto/`, `web/`, `loadtest/`, `chaos/`, and CI workflow (`.github/workflows/ci.yml`).
- **System Design & Capacity Math ([`docs/design.md`](../design.md)):**
  - Production city-scale projections: 100k DAR, 10k DAD, ~2,500–5,000 GPS updates/sec, ~4,000 nearby queries/sec, ~7.88 TB/year raw telemetry (motivating Redis GEO + TTL instead of Postgres storage).
  - Laptop simulation target: 500–1,000 simulated drivers and 100 concurrent ride requests within local container limits.
- **Architecture Decision Records:**
  - [ADR 001: Polyglot Language Split](../adr/001-polyglot-language-split.md) — Java (Spring Boot) for ACID & concurrency-heavy domains; Node.js for connection/I/O-heavy WebSocket & edge workloads.
  - [ADR 002: Core Datastores & Event Backbone](../adr/002-datastores-and-messaging.md) — PostgreSQL 16, Redis 7.2, and Apache Kafka 3.8 in **KRaft mode** (no ZooKeeper).
- **Kubernetes Kustomize Infra (`deploy/k8s/`):** Replaced initial `docker-compose.yml` with Kustomize manifests (`namespace.yaml`, `postgres`, `redis`, `kafka` StatefulSets + Services + ConfigMaps/Secrets).

---

## Verify Stage 0

```bash
kubectl apply -k deploy/k8s/
kubectl get pods -n ride-platform
```
