#!/usr/bin/env bash
set -euo pipefail

# Port-forwards API Gateway + Infrastructure Web UIs (Kafka UI, Redis Commander, Adminer)
# Press Ctrl+C to stop all port-forwards cleanly.

PIDS=()

cleanup() {
  echo -e "\nStopping all port-forwards..."
  for pid in "${PIDS[@]}"; do
    kill "${pid}" 2>/dev/null || true
  done
}
trap cleanup EXIT INT TERM

echo "Starting port-forwards for namespace 'ride-platform'..."

kubectl port-forward svc/api-gateway -n ride-platform 8080:8080 >/tmp/pf-gateway.log 2>&1 &
PIDS+=($!)

kubectl port-forward svc/kafka-ui -n ride-platform 8090:8080 >/tmp/pf-kafka-ui.log 2>&1 &
PIDS+=($!)

kubectl port-forward svc/redis-commander -n ride-platform 8091:8081 >/tmp/pf-redis-ui.log 2>&1 &
PIDS+=($!)

kubectl port-forward svc/adminer -n ride-platform 8092:8080 >/tmp/pf-adminer.log 2>&1 &
PIDS+=($!)

sleep 2

echo "=========================================================="
echo " Port-Forwards Active (Ctrl+C to stop)"
echo "=========================================================="
echo "  API Gateway & Live Map : http://localhost:8080 (Map: /map)"
echo "  Kafka UI (Topics/Msgs) : http://localhost:8090"
echo "  Redis Commander (Keys) : http://localhost:8091"
echo "  Adminer (PostgreSQL)   : http://localhost:8092"
echo "    -> System: PostgreSQL | Server: postgres.ride-platform.svc.cluster.local"
echo "    -> User: postgres | Password: postgrespassword | DB: ride_platform"
echo "=========================================================="

wait
