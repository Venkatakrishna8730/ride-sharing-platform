package com.rideplatform.matching.service;

import com.rideplatform.grpc.location.NearbyDriver;
import com.rideplatform.grpc.location.SendOfferRequest;
import com.rideplatform.grpc.location.SendOfferResponse;
import com.rideplatform.grpc.matching.OfferDecisionResponse;
import com.rideplatform.grpc.matching.RequestMatchRequest;
import com.rideplatform.grpc.pricing.GetFareResponse;
import com.rideplatform.grpc.trip.AssignDriverResponse;
import com.rideplatform.matching.grpc.DriverLocationGrpcClient;
import com.rideplatform.matching.grpc.PricingGrpcClient;
import com.rideplatform.matching.grpc.TripGrpcClient;
import com.rideplatform.matching.model.MatchContext;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.*;

@Slf4j
@Service
public class MatchingOrchestratorService {

    private final RedisClaimService claimService;
    private final DriverLocationGrpcClient driverLocationClient;
    private final PricingGrpcClient pricingClient;
    private final TripGrpcClient tripClient;
    private final long offerTimeoutMs;
    private final long emptyRetryDelayMs;
    private final double searchRadiusKm;
    private final double expandedRadiusKm;
    private final int maxCandidates;

    private final ExecutorService matchExecutor = Executors.newFixedThreadPool(16);
    private final ScheduledExecutorService timeoutScheduler = Executors.newScheduledThreadPool(4);
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pendingTimeouts = new ConcurrentHashMap<>();

    public MatchingOrchestratorService(
            RedisClaimService claimService,
            DriverLocationGrpcClient driverLocationClient,
            PricingGrpcClient pricingClient,
            TripGrpcClient tripClient,
            @Value("${matching.offer-timeout-ms:15000}") long offerTimeoutMs,
            @Value("${matching.empty-retry-delay-ms:3000}") long emptyRetryDelayMs,
            @Value("${matching.search-radius-km:5.0}") double searchRadiusKm,
            @Value("${matching.expanded-radius-km:15.0}") double expandedRadiusKm,
            @Value("${matching.max-candidates:15}") int maxCandidates) {
        this.claimService = claimService;
        this.driverLocationClient = driverLocationClient;
        this.pricingClient = pricingClient;
        this.tripClient = tripClient;
        this.offerTimeoutMs = offerTimeoutMs;
        this.emptyRetryDelayMs = emptyRetryDelayMs;
        this.searchRadiusKm = searchRadiusKm;
        this.expandedRadiusKm = expandedRadiusKm;
        this.maxCandidates = maxCandidates;
    }

    public void initiateMatch(RequestMatchRequest request) {
        MatchContext context = MatchContext.builder()
                .tripId(request.getTripId())
                .riderId(request.getRiderId())
                .pickupLatitude(request.getPickupLatitude())
                .pickupLongitude(request.getPickupLongitude())
                .pickupAddress(request.getPickupAddress())
                .dropoffLatitude(request.getDropoffLatitude())
                .dropoffLongitude(request.getDropoffLongitude())
                .dropoffAddress(request.getDropoffAddress())
                .currency(request.getCurrency().isBlank() ? "USD" : request.getCurrency())
                .build();

        claimService.saveMatchContext(context);
        matchExecutor.submit(() -> dispatchNextCandidate(context, true));
    }

    public void dispatchNextCandidate(MatchContext context) {
        dispatchNextCandidate(context, false);
    }

    public void dispatchNextCandidate(MatchContext context, boolean allowEmptyRetry) {
        String tripId = context.getTripId();
        try {
            // Step 5-6: FindNearby available drivers
            List<NearbyDriver> candidates = driverLocationClient.findNearby(
                    context.getPickupLatitude(),
                    context.getPickupLongitude(),
                    searchRadiusKm,
                    maxCandidates
            );
            if (candidates.isEmpty()) {
                candidates = driverLocationClient.findNearby(
                        context.getPickupLatitude(),
                        context.getPickupLongitude(),
                        expandedRadiusKm,
                        maxCandidates
                );
            }

            if (candidates.isEmpty() && allowEmptyRetry && emptyRetryDelayMs > 0) {
                log.debug("No drivers found initially for trip {}; retrying search in {}ms", tripId, emptyRetryDelayMs);
                timeoutScheduler.schedule(
                        () -> matchExecutor.submit(() -> dispatchNextCandidate(context, false)),
                        emptyRetryDelayMs,
                        TimeUnit.MILLISECONDS
                );
                return;
            }

            // Step 7: GetFare (surge) with Resilience4j fallback
            if (context.getFareEstimate() <= 0) {
                GetFareResponse fareResp = pricingClient.getFare(
                        context.getPickupLatitude(),
                        context.getPickupLongitude(),
                        context.getDropoffLatitude(),
                        context.getDropoffLongitude(),
                        context.getCurrency(),
                        candidates.size()
                );
                context.setFareEstimate(fareResp.getTotalFare());
                context.setSurgeMultiplier(fareResp.getSurgeMultiplier());
                context.setFallbackPricingUsed(fareResp.getFallbackUsed());
            }

            for (NearbyDriver candidate : candidates) {
                String driverId = candidate.getDriverId();
                if (claimService.isDriverRejected(tripId, driverId)) {
                    continue;
                }

                // Step 8: Atomic claim lock SET claim:driver:{id} {tripId} NX PX 15000
                boolean claimed = claimService.tryClaimDriver(driverId, tripId, offerTimeoutMs);
                if (!claimed) {
                    log.debug("Driver {} already claimed by another match; skipping for trip {}", driverId, tripId);
                    continue;
                }

                long expiresAt = System.currentTimeMillis() + offerTimeoutMs;
                context.setCurrentOfferedDriverId(driverId);
                context.setOfferExpiresAtEpochMs(expiresAt);
                // Keep Redis offer key 5s longer than timer so timeoutScheduler can atomically consume and cascade
                claimService.setActiveOffer(tripId, driverId, offerTimeoutMs + 5000);
                claimService.saveMatchContext(context);

                // Step 9-10: SendOffer over gRPC to Driver-Location -> WS OFFER push
                SendOfferResponse offerResp = driverLocationClient.sendOffer(
                        SendOfferRequest.newBuilder()
                                .setDriverId(driverId)
                                .setTripId(tripId)
                                .setRiderId(context.getRiderId())
                                .setPickupLatitude(context.getPickupLatitude())
                                .setPickupLongitude(context.getPickupLongitude())
                                .setPickupAddress(nullSafe(context.getPickupAddress()))
                                .setDropoffLatitude(context.getDropoffLatitude())
                                .setDropoffLongitude(context.getDropoffLongitude())
                                .setDropoffAddress(nullSafe(context.getDropoffAddress()))
                                .setFareEstimate(context.getFareEstimate())
                                .setCurrency(context.getCurrency())
                                .setSurgeMultiplier(context.getSurgeMultiplier())
                                .setExpiresAtEpochMs(expiresAt)
                                .build()
                );

                if (offerResp.getDelivered()) {
                    log.info("Offer delivered to driver {} for trip {} (fare={} {}, surge={}x)",
                            driverId, tripId, context.getFareEstimate(), context.getCurrency(), context.getSurgeMultiplier());
                    scheduleOfferTimeout(tripId, driverId);
                    return;
                }

                // Driver WS disconnected before offer could be delivered
                log.warn("Could not deliver offer to driver {} for trip {}: {}", driverId, tripId, offerResp.getReason());
                claimService.consumeActiveOffer(tripId, driverId);
                claimService.releaseClaim(driverId, tripId);
                claimService.markDriverRejected(tripId, driverId);
            }

            // All candidates tried or none available
            log.info("No available drivers accepted or could be reached for trip {}", tripId);
            tripClient.markNoDriversAvailable(tripId, "No available drivers nearby or all declined");
        } catch (Exception ex) {
            log.error("Matching loop failed for trip {}: {}", tripId, ex.getMessage(), ex);
        }
    }

    public OfferDecisionResponse handleOfferAccepted(String tripId, String driverId) {
        MatchContext context = claimService.getMatchContext(tripId);
        if (context != null && context.getOfferExpiresAtEpochMs() > 0
                && System.currentTimeMillis() > context.getOfferExpiresAtEpochMs()) {
            return OfferDecisionResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("Offer expired for driver " + driverId)
                    .build();
        }

        if (!claimService.consumeActiveOffer(tripId, driverId)) {
            return OfferDecisionResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("Offer expired or no longer active for driver " + driverId)
                    .build();
        }

        cancelPendingTimeout(tripId);

        // Verify claim lock ownership (or re-acquire if right on TTL boundary)
        String owner = claimService.getClaimOwner(driverId);
        if (owner != null && !tripId.equals(owner)) {
            return OfferDecisionResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("Driver claim already held by another trip")
                    .build();
        }
        if (owner == null && !claimService.tryClaimDriver(driverId, tripId, 10000)) {
            return OfferDecisionResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("Driver claim expired and was acquired by another trip")
                    .build();
        }

        double fareAmount = context != null ? context.getFareEstimate() : 0.0;
        String currency = context != null ? context.getCurrency() : "USD";
        String idempotencyKey = "assign:" + tripId + ":" + driverId;

        try {
            // Step 13: gRPC AssignDriver(idempotencyKey) -> Trip Service atomic DB update + outbox
            AssignDriverResponse assignResp = tripClient.assignDriver(
                    tripId,
                    driverId,
                    fareAmount,
                    currency,
                    idempotencyKey
            );

            if (assignResp.getAssigned()) {
                claimService.promoteClaimToOnTrip(driverId, tripId, 7200);
                driverLocationClient.updateDriverStatus(driverId, "ON_TRIP", tripId);
                log.info("Trip {} assigned to driver {} (status={}, replay={})",
                        tripId, driverId, assignResp.getCurrentStatus(), assignResp.getIdempotentReplay());
                return OfferDecisionResponse.newBuilder()
                        .setSuccess(true)
                        .setMessage(assignResp.getMessage())
                        .build();
            } else {
                claimService.releaseClaim(driverId, tripId);
                return OfferDecisionResponse.newBuilder()
                        .setSuccess(false)
                        .setMessage(assignResp.getMessage())
                        .build();
            }
        } catch (Exception ex) {
            claimService.releaseClaim(driverId, tripId);
            log.error("AssignDriver gRPC call failed for trip {} driver {}: {}", tripId, driverId, ex.getMessage());
            return OfferDecisionResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("Failed to assign driver: " + ex.getMessage())
                    .build();
        }
    }

    public OfferDecisionResponse handleOfferDeclined(String tripId, String driverId) {
        if (!claimService.consumeActiveOffer(tripId, driverId)) {
            return OfferDecisionResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("No active offer for driver " + driverId)
                    .build();
        }

        cancelPendingTimeout(tripId);
        claimService.releaseClaim(driverId, tripId);
        claimService.markDriverRejected(tripId, driverId);
        log.info("Driver {} declined offer for trip {}; cascading to next candidate", driverId, tripId);

        MatchContext context = claimService.getMatchContext(tripId);
        if (context != null) {
            matchExecutor.submit(() -> dispatchNextCandidate(context));
        }

        return OfferDecisionResponse.newBuilder()
                .setSuccess(true)
                .setMessage("Offer declined; searching for next driver")
                .build();
    }

    private void scheduleOfferTimeout(String tripId, String driverId) {
        cancelPendingTimeout(tripId);
        ScheduledFuture<?> future = timeoutScheduler.schedule(() -> {
            pendingTimeouts.remove(tripId);
            if (claimService.consumeActiveOffer(tripId, driverId)) {
                log.info("Offer timed out after {}ms for driver {} on trip {}; cascading", offerTimeoutMs, driverId, tripId);
                claimService.releaseClaim(driverId, tripId);
                claimService.markDriverRejected(tripId, driverId);
                MatchContext context = claimService.getMatchContext(tripId);
                if (context != null) {
                    matchExecutor.submit(() -> dispatchNextCandidate(context));
                }
            }
        }, offerTimeoutMs, TimeUnit.MILLISECONDS);
        pendingTimeouts.put(tripId, future);
    }

    private void cancelPendingTimeout(String tripId) {
        ScheduledFuture<?> existing = pendingTimeouts.remove(tripId);
        if (existing != null) {
            existing.cancel(false);
        }
    }

    private static String nullSafe(String s) {
        return s != null ? s : "";
    }

    @PreDestroy
    public void shutdown() {
        matchExecutor.shutdownNow();
        timeoutScheduler.shutdownNow();
    }
}
