#!/usr/bin/env bash
set -euo pipefail

GATEWAY_URL="${GATEWAY_URL:-http://localhost:8080}"

echo "=========================================================="
echo " Stage 3 Verification Flow"
echo " Target API Gateway: ${GATEWAY_URL}"
echo "=========================================================="

echo -e "\n1. Checking API Gateway Health..."
curl -fsS "${GATEWAY_URL}/health"
echo ""

echo -e "\n2. Running Stage 3 End-to-End & Concurrency Suite..."
GATEWAY_URL="${GATEWAY_URL}" python3 scripts/stage3-e2e.py
