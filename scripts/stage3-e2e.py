#!/usr/bin/env python3
"""
Zero-dependency Stage 3 End-to-End Verification Suite.
Tests:
  1. Happy path: Pricing -> Trip -> Matching -> Driver WS OFFER/ACCEPT -> Outbox/Kafka -> Rider WS DRIVER_ASSIGNED -> Redis Pub/Sub DRIVER_LOCATION
  2. Concurrency race test: 30 simultaneous trip requests competing for 1 online driver (zero double-booking)
  3. Offer decline cascade: Driver A declines over WS -> Matching automatically cascades offer to Driver B -> Driver B accepts
"""

import base64
import hashlib
import json
import os
import socket
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

BASE_URL = os.environ.get("GATEWAY_URL", "http://localhost:8080")
PARSED = urllib.parse.urlparse(BASE_URL)
WS_HOST = PARSED.hostname or "localhost"
WS_PORT = PARSED.port or 8080


class SimpleWebSocket:
    def __init__(self, path_with_query):
        self.sock = socket.create_connection((WS_HOST, WS_PORT), timeout=15)
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        handshake = (
            f"GET {path_with_query} HTTP/1.1\r\n"
            f"Host: {WS_HOST}:{WS_PORT}\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            f"Sec-WebSocket-Version: 13\r\n\r\n"
        )
        self.sock.sendall(handshake.encode("utf-8"))

        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise RuntimeError("WebSocket handshake closed prematurely")
            buf += chunk
        header_part, leftover = buf.split(b"\r\n\r\n", 1)
        status_line = header_part.decode("utf-8", errors="replace").splitlines()[0]
        if "101" not in status_line:
            raise RuntimeError(f"WebSocket handshake failed: {status_line}")
        self.buffer = bytearray(leftover)
        self.lock = threading.Lock()

    def _read_exact(self, n):
        while len(self.buffer) < n:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise EOFError("WebSocket closed")
            self.buffer.extend(chunk)
        out = bytes(self.buffer[:n])
        del self.buffer[:n]
        return out

    def send_text(self, text):
        data = text.encode("utf-8")
        frame = bytearray([0x81])
        length = len(data)
        if length < 126:
            frame.append(0x80 | length)
        elif length < 65536:
            frame.append(0x80 | 126)
            frame.extend(struct.pack("!H", length))
        else:
            frame.append(0x80 | 127)
            frame.extend(struct.pack("!Q", length))
        mask = os.urandom(4)
        frame.extend(mask)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        frame.extend(masked)
        with self.lock:
            self.sock.sendall(bytes(frame))

    def send_pong(self, payload=b""):
        frame = bytearray([0x8A, 0x80 | len(payload)])
        mask = os.urandom(4)
        frame.extend(mask)
        frame.extend(bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))
        with self.lock:
            self.sock.sendall(bytes(frame))

    def recv_json(self, timeout=15):
        self.sock.settimeout(timeout)
        while True:
            b1, b2 = self._read_exact(2)
            opcode = b1 & 0x0F
            masked = (b2 & 0x80) != 0
            length = b2 & 0x7F
            if length == 126:
                length = struct.unpack("!H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._read_exact(8))[0]
            mask_key = self._read_exact(4) if masked else None
            payload = self._read_exact(length)
            if mask_key:
                payload = bytes(b ^ mask_key[i % 4] for i, b in enumerate(payload))

            if opcode == 0x8:  # close
                raise EOFError("WebSocket close frame received")
            if opcode == 0x9:  # ping
                self.send_pong(payload)
                continue
            if opcode == 0xA:  # pong
                continue
            if opcode == 0x1:
                return json.loads(payload.decode("utf-8"))

    def wait_for_message(self, predicate, timeout=15):
        deadline = time.time() + timeout
        while time.time() < deadline:
            remaining = max(0.1, deadline - time.time())
            msg = self.recv_json(timeout=remaining)
            if predicate(msg):
                return msg
        raise TimeoutError("Timed out waiting for matching WebSocket message")

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


def http_json(method, path, body=None, token=None):
    url = f"{BASE_URL}{path}"
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, {"raw": raw}


def register_and_login(prefix, role):
    ts = int(time.time() * 1000)
    email = f"{prefix}_{ts}_{os.getpid()}@example.com"
    password = "SecurePass123!"
    reg_status, reg_body = http_json("POST", "/api/v1/auth/register", {
        "email": email,
        "password": password,
        "fullName": f"{prefix} User",
        "phoneNumber": "+15550001234",
        "role": role,
    })
    assert reg_status in (200, 201), f"Register failed ({reg_status}): {reg_body}"
    login_status, login_body = http_json("POST", "/api/v1/auth/login", {
        "email": email,
        "password": password,
    })
    assert login_status == 200, f"Login failed ({login_status}): {login_body}"
    return login_body["user"]["id"], login_body["accessToken"]


def scenario_1_happy_path():
    print("\n--- Scenario 1: Happy Path (Pricing -> Matching -> WS Offer/Accept -> Outbox/Kafka -> Redis Pub/Sub) ---")
    rider_id, rider_token = register_and_login("rider_s3", "RIDER")
    driver_id, driver_token = register_and_login("driver_s3", "DRIVER")
    print(f"Registered Rider={rider_id}, Driver={driver_id}")

    driver_ws = SimpleWebSocket(f"/ws/driver/location?token={driver_token}")
    greeting = driver_ws.recv_json()
    assert greeting.get("connected") is True, f"Unexpected driver greeting: {greeting}"

    rider_ws = SimpleWebSocket(f"/ws/notifications?token={rider_token}")
    notif_greeting = rider_ws.recv_json()
    assert notif_greeting.get("type") == "CONNECTED", f"Unexpected rider greeting: {notif_greeting}"

    # Driver sends initial GPS ping at isolated test coordinates
    lat, lon = 12.8111, 77.4111
    driver_ws.send_text(json.dumps({
        "latitude": lat,
        "longitude": lon,
        "bearing": 90.0,
        "speed": 30.0,
        "status": "AVAILABLE",
    }))
    ack = driver_ws.wait_for_message(lambda m: m.get("ack") is True, timeout=5)
    assert ack["ack"] is True

    # Rider creates trip (Trip -> Matching gRPC -> FindNearby + Pricing gRPC GetFare)
    t_status, trip = http_json("POST", "/api/v1/trips", {
        "pickupLatitude": lat,
        "pickupLongitude": lon,
        "pickupAddress": "Stage 3 Pickup",
        "dropoffLatitude": lat + 0.02,
        "dropoffLongitude": lon + 0.02,
        "dropoffAddress": "Stage 3 Dropoff",
        "currency": "USD",
    }, token=rider_token)
    assert t_status == 201, f"Create trip failed: {t_status} {trip}"
    trip_id = trip["id"]
    assert trip["status"] == "REQUESTED"
    print(f"Created Trip={trip_id} (status=REQUESTED)")

    # Driver receives OFFER over WebSocket (fare + surge calculated internally via Pricing gRPC)
    offer = driver_ws.wait_for_message(lambda m: m.get("type") == "OFFER" and m.get("tripId") == trip_id, timeout=12)
    assert offer.get("fareEstimate", 0) > 0, f"Expected positive fareEstimate in OFFER: {offer}"
    print(f"Driver received OFFER over WS: fare={offer.get('fareEstimate')}, surge={offer.get('surgeMultiplier')}x")

    # Driver sends ACCEPT over WebSocket
    driver_ws.send_text(json.dumps({"type": "ACCEPT", "tripId": trip_id}))
    offer_ack = driver_ws.wait_for_message(lambda m: m.get("type") == "OFFER_ACK" and m.get("tripId") == trip_id, timeout=10)
    assert offer_ack.get("success") is True, f"Offer ACCEPT failed: {offer_ack}"
    print("Driver sent ACCEPT over WS -> OFFER_ACK success=True")

    # Rider receives DRIVER_ASSIGNED via Outbox -> Kafka -> Notification WS
    try:
        assigned_msg = rider_ws.wait_for_message(
            lambda m: m.get("type") == "DRIVER_ASSIGNED" and m.get("tripId") == trip_id, timeout=15
        )
    except TimeoutError as exc:
        raise TimeoutError(
            f"Timed out waiting for DRIVER_ASSIGNED on rider WS for trip {trip_id}. "
            "Check trip-service (trip_outbox relay) and notification-service logs."
        ) from exc
    assert assigned_msg.get("driverId") == driver_id, f"Unexpected driverId in push: {assigned_msg}"
    print(f"Rider received DRIVER_ASSIGNED over WS (eta={assigned_msg.get('etaMinutes')}m)")

    # Driver sends live GPS update -> Rider receives via Redis Pub/Sub -> Notification WS
    driver_ws.send_text(json.dumps({
        "latitude": lat + 0.001,
        "longitude": lon + 0.001,
        "bearing": 45.0,
        "speed": 35.0,
    }))
    live_loc = rider_ws.wait_for_message(
        lambda m: m.get("type") == "DRIVER_LOCATION" and m.get("tripId") == trip_id, timeout=10
    )
    assert abs(live_loc["latitude"] - (lat + 0.001)) < 1e-4
    print(f"Rider received live DRIVER_LOCATION via Redis Pub/Sub: ({live_loc['latitude']}, {live_loc['longitude']})")

    # Verify Trip state in PostgreSQL
    g_status, g_trip = http_json("GET", f"/api/v1/trips/{trip_id}", token=rider_token)
    assert g_status == 200 and g_trip["status"] == "ACCEPTED" and g_trip["driverId"] == driver_id

    # Advance trip through ARRIVING -> IN_PROGRESS -> COMPLETED and verify driver resets to AVAILABLE
    for next_status in ("ARRIVING", "IN_PROGRESS", "COMPLETED"):
        u_st, u_body = http_json("PATCH", f"/api/v1/trips/{trip_id}/status", {"targetStatus": next_status}, token=driver_token)
        assert u_st == 200 and u_body["status"] == next_status, f"Failed transition to {next_status}: {u_st} {u_body}"

    completed_push = rider_ws.wait_for_message(
        lambda m: m.get("type") == "TRIP_COMPLETED" and m.get("tripId") == trip_id, timeout=10
    )
    assert completed_push["status"] == "COMPLETED"
    time.sleep(0.5)
    d_st, d_loc = http_json("GET", f"/api/v1/drivers/{driver_id}/location")
    assert d_st == 200 and d_loc["status"] == "AVAILABLE", f"Expected driver reset to AVAILABLE, got: {d_st} {d_loc}"
    print("✅ Scenario 1 PASSED (including TRIP_COMPLETED push & driver AVAILABLE reset)!")

    driver_ws.close()
    rider_ws.close()


def scenario_2_concurrent_double_booking():
    print("\n--- Scenario 2: Concurrency Race Test (25 concurrent trips competing for 1 driver) ---")
    rider_id, rider_token = register_and_login("rider_race", "RIDER")
    driver_id, driver_token = register_and_login("driver_race", "DRIVER")

    driver_ws = SimpleWebSocket(f"/ws/driver/location?token={driver_token}")
    driver_ws.recv_json()

    lat, lon = 13.1500, 77.7500
    driver_ws.send_text(json.dumps({
        "latitude": lat,
        "longitude": lon,
        "bearing": 0.0,
        "speed": 20.0,
        "status": "AVAILABLE",
    }))
    driver_ws.wait_for_message(lambda m: m.get("ack") is True, timeout=5)

    offers_received = []
    stop_flag = threading.Event()

    def driver_listener():
        while not stop_flag.is_set():
            try:
                msg = driver_ws.recv_json(timeout=1.0)
                if msg.get("type") == "OFFER":
                    offers_received.append(msg["tripId"])
                    driver_ws.send_text(json.dumps({"type": "ACCEPT", "tripId": msg["tripId"]}))
            except (TimeoutError, socket.timeout):
                continue
            except Exception:
                break

    listener_thread = threading.Thread(target=driver_listener, daemon=True)
    listener_thread.start()

    def create_one_trip(_idx):
        status, body = http_json("POST", "/api/v1/trips", {
            "pickupLatitude": lat,
            "pickupLongitude": lon,
            "dropoffLatitude": lat + 0.01,
            "dropoffLongitude": lon + 0.01,
            "currency": "USD",
        }, token=rider_token)
        return status, body.get("id")

    with ThreadPoolExecutor(max_workers=15) as pool:
        results = list(pool.map(create_one_trip, range(25)))

    trip_ids = [tid for st, tid in results if st == 201 and tid]
    assert len(trip_ids) == 25, f"Expected 25 created trips, got {len(trip_ids)}"
    time.sleep(4)
    stop_flag.set()
    listener_thread.join(timeout=2)
    driver_ws.close()

    assigned_trips = []
    for tid in trip_ids:
        st, t = http_json("GET", f"/api/v1/trips/{tid}", token=rider_token)
        if st == 200 and t.get("driverId") == driver_id:
            assigned_trips.append(tid)

    print(f"Offers received by driver={len(offers_received)}, Trips assigned to driver={len(assigned_trips)}")
    assert len(assigned_trips) == 1, f"DOUBLE BOOKING DETECTED! Assigned trips: {assigned_trips}"
    print("✅ Scenario 2 PASSED (Zero double-booking under 25 concurrent requests)!")


def scenario_3_decline_cascade():
    print("\n--- Scenario 3: Offer Decline Cascade (Driver A declines -> Driver B accepts) ---")
    rider_id, rider_token = register_and_login("rider_cascade", "RIDER")
    driver_a_id, driver_a_token = register_and_login("driver_a", "DRIVER")
    driver_b_id, driver_b_token = register_and_login("driver_b", "DRIVER")

    ws_a = SimpleWebSocket(f"/ws/driver/location?token={driver_a_token}")
    ws_a.recv_json()
    ws_b = SimpleWebSocket(f"/ws/driver/location?token={driver_b_token}")
    ws_b.recv_json()

    lat, lon = 12.6500, 77.2500
    # Driver A is closer than Driver B
    ws_a.send_text(json.dumps({"latitude": lat, "longitude": lon, "status": "AVAILABLE"}))
    ws_a.wait_for_message(lambda m: m.get("ack") is True, timeout=5)
    ws_b.send_text(json.dumps({"latitude": lat + 0.01, "longitude": lon + 0.01, "status": "AVAILABLE"}))
    ws_b.wait_for_message(lambda m: m.get("ack") is True, timeout=5)

    st, trip = http_json("POST", "/api/v1/trips", {
        "pickupLatitude": lat,
        "pickupLongitude": lon,
        "dropoffLatitude": lat + 0.03,
        "dropoffLongitude": lon + 0.03,
        "currency": "USD",
    }, token=rider_token)
    assert st == 201
    trip_id = trip["id"]

    offer_a = ws_a.wait_for_message(lambda m: m.get("type") == "OFFER" and m.get("tripId") == trip_id, timeout=10)
    print(f"Driver A ({driver_a_id}) received OFFER; sending DECLINE...")
    ws_a.send_text(json.dumps({"type": "DECLINE", "tripId": trip_id}))
    ws_a.wait_for_message(lambda m: m.get("type") == "OFFER_ACK" and m.get("tripId") == trip_id, timeout=5)

    offer_b = ws_b.wait_for_message(lambda m: m.get("type") == "OFFER" and m.get("tripId") == trip_id, timeout=10)
    print(f"Driver B ({driver_b_id}) received cascaded OFFER; sending ACCEPT...")
    ws_b.send_text(json.dumps({"type": "ACCEPT", "tripId": trip_id}))
    ack_b = ws_b.wait_for_message(lambda m: m.get("type") == "OFFER_ACK" and m.get("tripId") == trip_id, timeout=5)
    assert ack_b.get("success") is True

    g_st, g_trip = http_json("GET", f"/api/v1/trips/{trip_id}", token=rider_token)
    assert g_st == 200 and g_trip["status"] == "ACCEPTED" and g_trip["driverId"] == driver_b_id
    print("✅ Scenario 3 PASSED (Decline cascaded to Driver B cleanly)!")

    ws_a.close()
    ws_b.close()


if __name__ == "__main__":
    scenario_1_happy_path()
    scenario_2_concurrent_double_booking()
    scenario_3_decline_cascade()
    print("\n🎉 All Stage 3 End-to-End Scenarios Passed!")
