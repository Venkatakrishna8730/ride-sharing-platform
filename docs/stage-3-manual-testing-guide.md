# Stage 3 Manual Testing & Cluster Inspection Guide

This guide walks through testing the complete **Stages 1–3 ride flow** manually using **Postman (REST + WebSocket + gRPC)** and inspecting live state inside **Redis**, **Kafka**, and **PostgreSQL** pods in Minikube.

> **Why `Get Nearby Drivers` returns `count: 0` initially:**
> Registering a `DRIVER` via `/api/v1/auth/register` only creates the user in PostgreSQL. A driver becomes discoverable in Redis (`drivers:available`) only while connected over `/ws/driver/location` and sending GPS coordinates at least once every **10 seconds** (`PRESENCE_TTL_SEC=10`).

---

## 0. Port-Forward Gateway & Infrastructure UIs

Run the helper script to expose the API Gateway alongside the **Kafka UI**, **Redis Commander**, and **Adminer (PostgreSQL UI)** pods:

```bash
./scripts/port-forward-all.sh
```

| UI / Service | Local URL | Credentials / Notes |
| :--- | :--- | :--- |
| **API Gateway** | `http://localhost:8080` | Live Fleet Map at `http://localhost:8080/map` |
| **Kafka UI** | `http://localhost:8090` | Browse `ride.events`, `driver.location`, partitions, and consumer groups (`notification-service`, `pricing-service`) |
| **Redis Commander** | `http://localhost:8091` | Browse `drivers:available`, `driver:presence:*`, `claim:driver:*`, `conn:*`, `surge:*` |
| **Adminer (PostgreSQL)** | `http://localhost:8092` | System: `PostgreSQL`, Server: `postgres.ride-platform.svc.cluster.local`, User: `postgres`, Password: `postgrespassword`, Database: `ride_platform` |

Verify Gateway health:
```bash
curl -s http://localhost:8080/health
```

---

## 1. Postman Setup (REST + WebSocket)

Import [postman_collection.json](api/postman_collection.json). Note that Postman Collection v2.1 JSON only stores HTTP requests — **WebSocket** and **gRPC** tabs are created separately inside Postman (`New` → `WebSocket` / `gRPC`).

### Step 1 — Register & Login Rider + Driver (Postman HTTP)
Run these 4 requests from folder **1. Authentication & Users**:
1. **Register Rider** → **Login Rider** *(automatically saves `{{riderToken}}` and `{{riderId}}`)*
2. **Register Driver** → **Login Driver** *(automatically saves `{{driverToken}}` and `{{driverId}}`)*

### Step 2 — Connect Driver WebSocket (Postman `New -> WebSocket`)
- **URL:** `ws://localhost:8080/ws/driver/location?token={{driverToken}}`
- Click **Connect**. You should receive:
  ```json
  { "connected": true, "driverId": "<driverId>", "message": "Driver location stream active" }
  ```
- Send a GPS ping (re-send every ~5–8 seconds to keep the 10s Redis TTL alive before creating the trip):
  ```json
  {
    "latitude": 12.9716,
    "longitude": 77.5946,
    "bearing": 90.0,
    "speed": 32.0,
    "status": "AVAILABLE"
  }
  ```
- You should receive `{ "ack": true, "timestamp": ... }`.

### Step 3 — Verify Nearby Driver Discovery (Postman HTTP)
Run **3. Driver Location & Telemetry → Get Nearby Drivers** (`latitude=12.9716&longitude=77.5946&radiusKm=10`).
You will now see your logged-in `driverId` with `"status": "AVAILABLE"` and `"distanceKm": 0`.
*(Note: You can also view moving pins at `http://localhost:8080/map` or run `node scripts/simulator/driver-simulator.js` for bulk fleet simulation.)*

### Step 4 — Connect Rider Notification WebSocket (Postman `New -> WebSocket`)
- **URL:** `ws://localhost:8080/ws/notifications?token={{riderToken}}`
- Click **Connect**. You should receive:
  ```json
  { "type": "CONNECTED", "userId": "<riderId>", "role": "RIDER", "message": "Notification stream active" }
  ```

### Step 5 — Request a Ride & Watch Matching (Postman HTTP → Driver WS)
- Keep the Driver sending a GPS ping within the last 10 seconds, then run **2. Trips & Lifecycle → Create Ride Request (Triggers Matching)**.
- Look at the **Driver WebSocket** tab — within ~1 second you will receive:
  ```json
  {
    "type": "OFFER",
    "tripId": "<tripId>",
    "riderId": "<riderId>",
    "pickupLatitude": 12.9716,
    "pickupLongitude": 77.5946,
    "fareEstimate": 7.94,
    "currency": "USD",
    "surgeMultiplier": 1,
    "expiresAt": 1797082000000
  }
  ```

### Step 6 — Accept (or Decline) Offer over Driver WebSocket
Within **15 seconds** of receiving `OFFER`, send on the **Driver WebSocket** tab *(tip: keep this template ready in Postman so you only paste `tripId` — if you take >15s, `OFFER_ACK` will return `"success": false, "message": "Offer expired..."` and `DRIVER_ASSIGNED` will not be emitted; for slower manual testing you can temporarily set `MATCHING_OFFER_TIMEOUT_MS=60000` on `deployment/matching-service`)*:
```json
{
  "type": "ACCEPT",
  "tripId": "<tripId>"
}
```
*(Or send `"type": "DECLINE"` to test cascading to a second online driver.)*

Expected results:
- **Driver WebSocket** receives: `{ "type": "OFFER_ACK", "action": "ACCEPT", "tripId": "<tripId>", "success": true, "message": "Driver assigned successfully" }`
- **Rider Notification WebSocket** receives (via `trip_outbox` → Kafka `ride.events` → `notification-service`):
  ```json
  {
    "type": "DRIVER_ASSIGNED",
    "eventId": "...",
    "tripId": "<tripId>",
    "driverId": "<driverId>",
    "status": "ACCEPTED",
    "fareEstimate": 7.94,
    "etaMinutes": 4
  }
  ```

### Step 7 — Live GPS Tracking & Trip Completion
1. Send another GPS ping on the **Driver WebSocket** (e.g., `"latitude": 12.9725, "longitude": 77.5955`).
   - **Rider Notification WebSocket** immediately receives `{ "type": "DRIVER_LOCATION", "tripId": "<tripId>", ... }` via Redis Pub/Sub (`trip:{tripId}:location`).
2. Run **Transition to ARRIVING**, **Transition to IN_PROGRESS**, and **Transition to COMPLETED** in Postman.
   - Rider WebSocket receives `TRIP_ARRIVING`, `TRIP_STARTED`, and `TRIP_COMPLETED`.
   - Driver status automatically resets back to `AVAILABLE`.

---

## 2. Testing Internal gRPC Services in Postman (`New -> gRPC`)

Because `driver-location`, `pricing`, `matching`, and `trip` gRPC ports are internal `ClusterIP` services, port-forward the service you want to test:

```bash
kubectl port-forward svc/driver-location-service -n ride-platform 9081:9081
kubectl port-forward svc/trip-service            -n ride-platform 9083:9083
kubectl port-forward svc/matching-service        -n ride-platform 9084:9084
kubectl port-forward svc/pricing-service         -n ride-platform 9085:9085
```

In Postman, click **New → gRPC**:
1. Enter server URL (e.g. `localhost:9085`).
2. Under **Service definition**, click **Import a .proto file** and select the matching file from `proto/`:
   - `proto/pricing.proto` → `PricingService / GetFare`:
     ```json
     {
       "pickup_latitude": 12.9716,
       "pickup_longitude": 77.5946,
       "dropoff_latitude": 12.9916,
       "dropoff_longitude": 77.6146,
       "currency": "USD",
       "available_drivers": 2
     }
     ```
   - `proto/driver_location.proto` → `DriverLocationService / FindNearby`:
     ```json
     {
       "latitude": 12.9716,
       "longitude": 77.5946,
       "radius_km": 10,
       "limit": 10,
       "only_available": true
     }
     ```
   - `proto/matching.proto` → `MatchingService / RequestMatch`
   - `proto/trip.proto` → `TripService / AssignDriver`

*(Tip: `proto/` files are in the repo root; if Postman complains about imports, none of our `.proto` files depend on external imports except `proto3` built-in types.)*

---

## 3. Inspecting Live Data Inside Minikube Pods

### 3.1 Redis Pod (`redis-0`)
Open a Redis CLI session:
```bash
kubectl exec -it statefulset/redis -n ride-platform -- redis-cli
```

Useful inspection commands inside `redis-cli`:
```redis
# List all active keys
KEYS *

# View GEO-indexed drivers
ZRANGE drivers:available 0 -1 WITHSCORES
GEOPOS drivers:available <driverId>

# Check driver presence TTL (10s) and metadata (status, activeTripId)
GET driver:presence:<driverId>
TTL driver:presence:<driverId>
GET driver:meta:<driverId>
GET driver:active_trip:<driverId>

# Check 15s atomic driver claim lock during an active offer
GET claim:driver:<driverId>
PTTL claim:driver:<driverId>

# Check Rider WebSocket connection registry and trip->rider cache
GET conn:<riderId>
TTL conn:<riderId>
GET trip:rider:<tripId>

# Check Pricing surge demand counter & cached zone multiplier
GET surge:demand:12.97:77.59
GET surge:zone:12.97:77.59

# Watch live Redis Pub/Sub driver position broadcasts in real time
PSUBSCRIBE trip:*:location
```

---

### 3.2 Kafka Pod (`kafka-0`)
List topics and partitions:
```bash
kubectl exec -it statefulset/kafka -n ride-platform -- \
  /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
```

Consume all **`ride.events`** (with `tripId` partition key and timestamps):
```bash
kubectl exec -it statefulset/kafka -n ride-platform -- \
  /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 \
  --topic ride.events \
  --from-beginning \
  --property print.key=true \
  --property print.timestamp=true
```

Consume **`driver.location`** telemetry history:
```bash
kubectl exec -it statefulset/kafka -n ride-platform -- \
  /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 \
  --topic driver.location \
  --from-beginning \
  --property print.key=true
```

Inspect consumer group offsets & lag (`notification-service` and `pricing-service`):
```bash
kubectl exec -it statefulset/kafka -n ride-platform -- \
  /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 \
  --describe --group notification-service
```

---

### 3.3 PostgreSQL Pod (`postgres-0`)
Open `psql`:
```bash
kubectl exec -it statefulset/postgres -n ride-platform -- \
  psql -U postgres -d ride_platform
```

Useful queries inside `psql`:
```sql
-- Check tables & Flyway histories
\dt

-- Recent registered riders & drivers
SELECT id, email, role, status, created_at
FROM users
ORDER BY created_at DESC
LIMIT 10;

-- Recent trips and assigned drivers
SELECT id, rider_id, driver_id, status, fare_estimate, actual_fare, created_at, updated_at
FROM trips
ORDER BY created_at DESC
LIMIT 10;

-- Transactional Outbox events (verify status = 'PUBLISHED' & idempotency_key)
SELECT id, aggregate_id AS trip_id, event_type, status, idempotency_key, created_at, published_at
FROM trip_outbox
ORDER BY created_at DESC
LIMIT 20;
```

---

### 3.4 Service Logs (For Debugging)
```bash
kubectl logs -f deployment/trip-service -n ride-platform
kubectl logs -f deployment/matching-service -n ride-platform
kubectl logs -f deployment/pricing-service -n ride-platform
kubectl logs -f deployment/driver-location-service -n ride-platform
kubectl logs -f deployment/notification-service -n ride-platform
```
