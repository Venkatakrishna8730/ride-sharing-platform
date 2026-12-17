# Screenshots & Visuals Checklist (`docs/images/`)

Capture the following runtime screenshots from your running Minikube cluster (`./scripts/port-forward-all.sh`) and save them here with these exact filenames so they can be embedded in `README.md`, Medium articles, and LinkedIn posts:

| Filename | What to Capture | Where / How |
| :--- | :--- | :--- |
| `stage-2-live-map.png` | Live moving driver pins & telemetry counter on the Leaflet map | Start `node scripts/simulator/driver-simulator.js` and open `http://localhost:8080/map` |
| `stage-3-e2e-pass.png` | Terminal output of `./scripts/test-stage-3-flow.sh` passing Scenarios 1–3 | Run `./scripts/test-stage-3-flow.sh` |
| `stage-3-k8s-pods.png` | All 13 pods `1/1 Running` (`0` restarts) | Run `kubectl get pods -n ride-platform` |
| `stage-3-kafka-ui.png` | `ride.events` messages keyed by `tripId` (`TRIP_REQUESTED`, `DRIVER_ASSIGNED`, `TRIP_COMPLETED`) | Open `http://localhost:8090` → Topics → `ride.events` → Messages |
| `stage-3-redis-commander.png` | Live keys (`drivers:available`, `driver:presence:*`, `claim:driver:*`, `conn:*`, `surge:*`) | Open `http://localhost:8091` while running a trip/simulator |
| `stage-3-adminer-outbox.png` | `trips` and `trip_outbox` rows (`status = PUBLISHED`, `idempotency_key`) | Open `http://localhost:8092` (Server: `postgres.ride-platform.svc.cluster.local`, DB: `ride_platform`) |
| `stage-3-postman-ws.png` | Split view of Driver WS (`OFFER` / `ACCEPT` / `OFFER_ACK`) + Rider WS (`DRIVER_ASSIGNED` + `DRIVER_LOCATION`) | Follow `docs/stage-3-manual-testing-guide.md` in Postman |
