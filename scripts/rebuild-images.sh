#!/usr/bin/env bash
set -euo pipefail

# Clean existing ride-platform/* images (Host + Minikube) and rebuild all service images inside Minikube.
# Usage:
#   ./scripts/rebuild-images.sh             # Clean & rebuild all 7 images in Minikube docker-env
#   ./scripts/rebuild-images.sh --no-cache  # Clean & rebuild without Docker layer cache
#   ./scripts/rebuild-images.sh --deploy    # Also apply Kustomize manifests & restart deployments

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${REPO_ROOT}"

NO_CACHE_FLAG=""
DO_DEPLOY=false

for arg in "$@"; do
  case "${arg}" in
    --no-cache) NO_CACHE_FLAG="--no-cache" ;;
    --deploy) DO_DEPLOY=true ;;
    -h|--help)
      echo "Usage: $0 [--no-cache] [--deploy]"
      exit 0
      ;;
    *)
      echo "Unknown argument: ${arg}"
      echo "Usage: $0 [--no-cache] [--deploy]"
      exit 1
      ;;
  esac
done

SERVICES=(
  "user-auth"
  "trip"
  "gateway"
  "driver-location"
  "pricing"
  "matching"
  "notification"
)

echo "=========================================================="
echo " Ride-Sharing Platform: Clean & Rebuild Service Images"
echo "=========================================================="

# 1. Ensure Minikube is running with enough memory (>= 3584MB recommended for full stack + UI pods)
echo -e "\n[1/5] Checking Minikube status..."
if ! minikube status >/dev/null 2>&1; then
  echo "Minikube is not running. Starting Minikube (memory=3584MB, cpus=2)..."
  minikube start --memory=3584 --cpus=2
fi
minikube status

# Free memory inside Minikube while rebuilding Java images if deployments are currently running
if kubectl get namespace ride-platform >/dev/null 2>&1; then
  echo "Scaling down existing deployments during image build to prevent Minikube OOM..."
  kubectl scale deployment --all --replicas=0 -n ride-platform >/dev/null 2>&1 || true
fi

# 2. Clean Host Docker ride-platform images & dangling layers
echo -e "\n[2/5] Inspecting & cleaning Host Docker images..."
eval "$(minikube docker-env -u)"
docker images --filter "reference=ride-platform/*"
docker images --filter "reference=ride-platform/*" -q | xargs -r docker rmi -f
docker image prune -f
docker builder prune -f

# 3. Clean Minikube docker-env ride-platform images & dangling layers (preserve k8s control-plane images)
echo -e "\n[3/5] Inspecting & cleaning Minikube docker-env images..."
eval "$(minikube docker-env)"
docker images --filter "reference=ride-platform/*"
docker images --filter "reference=ride-platform/*" -q | xargs -r docker rmi -f
docker image prune -f
docker builder prune -f

# 4. Rebuild all 7 service images directly inside Minikube docker-env
echo -e "\n[4/5] Building all ${#SERVICES[@]} service images inside Minikube docker-env..."
for svc in "${SERVICES[@]}"; do
  echo -e "\n---> Building ride-platform/${svc}:latest from services/${svc}"
  docker build ${NO_CACHE_FLAG} -t "ride-platform/${svc}:latest" "services/${svc}"
done

# 5. Summary of rebuilt images
echo -e "\n[5/5] Rebuilt ride-platform images in Minikube:"
docker images --filter "reference=ride-platform/*"

if [ "${DO_DEPLOY}" = true ]; then
  echo -e "\nApplying Kubernetes manifests and starting pods in staggered waves..."
  kubectl apply -k deploy/k8s/
  kubectl scale deployment --all --replicas=0 -n ride-platform
  kubectl rollout restart statefulset/kafka -n ride-platform >/dev/null 2>&1 || true
  kubectl wait --for=condition=ready pod/postgres-0 pod/redis-0 pod/kafka-0 -n ride-platform --timeout=300s
  kubectl scale deployment api-gateway driver-location-service notification-service adminer redis-commander --replicas=1 -n ride-platform
  kubectl scale deployment user-auth-service trip-service --replicas=1 -n ride-platform
  kubectl wait --for=condition=ready pod -l app.kubernetes.io/name=user-auth-service -n ride-platform --timeout=120s
  kubectl wait --for=condition=ready pod -l app.kubernetes.io/name=trip-service -n ride-platform --timeout=120s
  kubectl scale deployment pricing-service matching-service kafka-ui --replicas=1 -n ride-platform
  kubectl wait --for=condition=ready pod --all -n ride-platform --timeout=180s
  kubectl get pods -n ride-platform
else
  echo -e "\nNext steps to deploy & verify:"
  echo "  kubectl apply -k deploy/k8s/"
  echo "  kubectl rollout restart deployment -n ride-platform"
  echo "  kubectl wait --for=condition=ready pod --all -n ride-platform --timeout=240s"
  echo "  kubectl get pods -n ride-platform"
  echo "  GATEWAY_URL=\$(minikube service api-gateway -n ride-platform --url) ./scripts/test-stage-3-flow.sh"
fi
