package com.rideplatform.trip.service.impl;

import com.rideplatform.grpc.trip.AssignDriverResponse;
import com.rideplatform.grpc.trip.NoDriversResponse;
import com.rideplatform.trip.domain.entity.Trip;
import com.rideplatform.trip.domain.entity.TripOutboxEvent;
import com.rideplatform.trip.domain.enums.TripEventType;
import com.rideplatform.trip.domain.enums.TripStatus;
import com.rideplatform.trip.domain.valueobject.GeoLocation;
import com.rideplatform.trip.domain.valueobject.Money;
import com.rideplatform.trip.dto.CreateTripRequest;
import com.rideplatform.trip.dto.PageResponse;
import com.rideplatform.trip.dto.TripResponse;
import com.rideplatform.trip.dto.UpdateTripStatusRequest;
import com.rideplatform.trip.exception.TripNotFoundException;
import com.rideplatform.trip.grpc.DriverLocationGrpcClient;
import com.rideplatform.trip.grpc.MatchingGrpcClient;
import com.rideplatform.trip.repository.TripOutboxRepository;
import com.rideplatform.trip.repository.TripRepository;
import com.rideplatform.trip.service.OutboxService;
import com.rideplatform.trip.service.TripService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class TripServiceImpl implements TripService {

    private static final BigDecimal BASE_FARE = BigDecimal.valueOf(2.50);
    private static final BigDecimal PER_KM_RATE = BigDecimal.valueOf(1.75);

    private final TripRepository tripRepository;
    private final TripOutboxRepository outboxRepository;
    private final OutboxService outboxService;
    private final MatchingGrpcClient matchingGrpcClient;
    private final DriverLocationGrpcClient driverLocationGrpcClient;

    @Override
    @Transactional
    public TripResponse createTrip(UUID riderId, CreateTripRequest request) {
        log.info("Creating new trip for rider ID: {}", riderId);

        GeoLocation pickup = new GeoLocation(request.getPickupLatitude(), request.getPickupLongitude());
        GeoLocation dropoff = new GeoLocation(request.getDropoffLatitude(), request.getDropoffLongitude());

        double distanceKm = pickup.distanceTo(dropoff);
        log.debug("Calculated trip distance: {} km", distanceKm);

        BigDecimal fareAmount = request.getFareEstimate();
        if (fareAmount == null || fareAmount.compareTo(BigDecimal.ZERO) <= 0) {
            fareAmount = BASE_FARE.add(PER_KM_RATE.multiply(BigDecimal.valueOf(distanceKm)))
                    .setScale(2, RoundingMode.HALF_UP);
        }

        Money fareEstimate = new Money(fareAmount, request.getCurrency());

        Trip trip = Trip.builder()
                .riderId(riderId)
                .status(TripStatus.REQUESTED)
                .pickupLocation(pickup)
                .pickupAddress(request.getPickupAddress())
                .dropoffLocation(dropoff)
                .dropoffAddress(request.getDropoffAddress())
                .fareEstimate(fareEstimate)
                .build();

        Trip savedTrip = tripRepository.save(trip);
        outboxService.recordTripEvent(savedTrip, TripEventType.TRIP_REQUESTED, null);
        log.info("Created trip with ID: {} in status: {}", savedTrip.getId(), savedTrip.getStatus());

        runAfterCommit(() -> matchingGrpcClient.requestMatch(savedTrip));

        return TripResponse.fromEntity(savedTrip);
    }

    @Override
    @Transactional(readOnly = true)
    public TripResponse getTripById(UUID tripId) {
        log.debug("Fetching trip with ID: {}", tripId);
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
        return TripResponse.fromEntity(trip);
    }

    @Override
    @Transactional
    public TripResponse updateTripStatus(UUID tripId, UpdateTripStatusRequest request, String callerRole, String callerId) {
        log.info("Updating trip ID: {} to status: {} by caller role: {}", tripId, request.getTargetStatus(), callerRole);

        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));

        TripStatus target = request.getTargetStatus();

        TripEventType eventType = switch (target) {
            case MATCHING -> {
                trip.toMatching();
                yield TripEventType.TRIP_MATCHING_STARTED;
            }
            case ACCEPTED -> {
                trip.accept(request.getDriverId());
                yield TripEventType.DRIVER_ASSIGNED;
            }
            case ARRIVING -> {
                trip.arrive();
                yield TripEventType.TRIP_ARRIVING;
            }
            case IN_PROGRESS -> {
                trip.startTrip();
                yield TripEventType.TRIP_STARTED;
            }
            case COMPLETED -> {
                trip.complete();
                yield TripEventType.TRIP_COMPLETED;
            }
            case CANCELLED -> {
                trip.cancel(request.getCancellationReason(), callerRole);
                yield TripEventType.TRIP_CANCELLED;
            }
            case NO_DRIVERS_AVAILABLE -> {
                trip.markNoDriversAvailable(request.getCancellationReason());
                yield TripEventType.NO_DRIVERS_AVAILABLE;
            }
            default -> throw new IllegalArgumentException("Unsupported target status: " + target);
        };

        Trip updatedTrip = tripRepository.save(trip);
        outboxService.recordTripEvent(updatedTrip, eventType, null);

        if ((target == TripStatus.COMPLETED || target == TripStatus.CANCELLED) && updatedTrip.getDriverId() != null) {
            UUID assignedDriverId = updatedTrip.getDriverId();
            runAfterCommit(() -> driverLocationGrpcClient.markDriverAvailable(assignedDriverId));
        }

        log.info("Successfully updated trip ID: {} to status: {}", updatedTrip.getId(), updatedTrip.getStatus());

        return TripResponse.fromEntity(updatedTrip);
    }

    /**
     * Step 14: Single atomic DB transaction with conditional status guard + idempotent outbox insert.
     */
    @Override
    @Transactional
    public AssignDriverResponse assignDriver(
            UUID tripId,
            UUID driverId,
            BigDecimal fareAmount,
            String currency,
            String idempotencyKey) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            Optional<TripOutboxEvent> existing = outboxRepository.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                log.info("Idempotent replay detected for key {} on trip {}", idempotencyKey, tripId);
                return AssignDriverResponse.newBuilder()
                        .setAssigned(true)
                        .setIdempotentReplay(true)
                        .setCurrentStatus(TripStatus.ACCEPTED.name())
                        .setMessage("Driver already assigned (idempotent replay)")
                        .build();
            }
        }

        int updatedRows = tripRepository.assignDriverConditionally(tripId, driverId, fareAmount);
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));

        if (updatedRows == 1) {
            outboxService.recordTripEvent(trip, TripEventType.DRIVER_ASSIGNED, idempotencyKey);
            log.info("Atomically assigned driver {} to trip {} and recorded DRIVER_ASSIGNED outbox event", driverId, tripId);
            return AssignDriverResponse.newBuilder()
                    .setAssigned(true)
                    .setIdempotentReplay(false)
                    .setCurrentStatus(trip.getStatus().name())
                    .setMessage("Driver assigned successfully")
                    .build();
        }

        if (trip.getStatus() == TripStatus.ACCEPTED && driverId.equals(trip.getDriverId())) {
            return AssignDriverResponse.newBuilder()
                    .setAssigned(true)
                    .setIdempotentReplay(true)
                    .setCurrentStatus(trip.getStatus().name())
                    .setMessage("Driver already assigned to this trip")
                    .build();
        }

        log.warn("Conditional AssignDriver rejected for trip {} (current status={}, existing driver={})",
                tripId, trip.getStatus(), trip.getDriverId());
        return AssignDriverResponse.newBuilder()
                .setAssigned(false)
                .setIdempotentReplay(false)
                .setCurrentStatus(trip.getStatus().name())
                .setMessage("Trip is no longer in REQUESTED/MATCHING state (current=" + trip.getStatus() + ")")
                .build();
    }

    @Override
    @Transactional
    public NoDriversResponse markNoDriversAvailable(UUID tripId, String reason) {
        Trip trip = tripRepository.findById(tripId).orElse(null);
        if (trip == null) {
            return NoDriversResponse.newBuilder()
                    .setUpdated(false)
                    .setCurrentStatus("NOT_FOUND")
                    .build();
        }

        if (trip.getStatus() != TripStatus.REQUESTED && trip.getStatus() != TripStatus.MATCHING) {
            return NoDriversResponse.newBuilder()
                    .setUpdated(false)
                    .setCurrentStatus(trip.getStatus().name())
                    .build();
        }

        trip.markNoDriversAvailable(reason);
        Trip saved = tripRepository.save(trip);
        outboxService.recordTripEvent(saved, TripEventType.NO_DRIVERS_AVAILABLE, null);

        return NoDriversResponse.newBuilder()
                .setUpdated(true)
                .setCurrentStatus(saved.getStatus().name())
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<TripResponse> getTripsByRider(UUID riderId, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<Trip> tripPage = tripRepository.findByRiderIdOrderByCreatedAtDesc(riderId, pageRequest);
        return PageResponse.fromPage(tripPage.map(TripResponse::fromEntity));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<TripResponse> getTripsByDriver(UUID driverId, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<Trip> tripPage = tripRepository.findByDriverIdOrderByCreatedAtDesc(driverId, pageRequest);
        return PageResponse.fromPage(tripPage.map(TripResponse::fromEntity));
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
