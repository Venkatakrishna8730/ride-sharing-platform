package com.rideplatform.trip.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideplatform.trip.domain.entity.Trip;
import com.rideplatform.trip.domain.entity.TripOutboxEvent;
import com.rideplatform.trip.domain.enums.TripEventType;
import com.rideplatform.trip.repository.TripOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxService {

    private final TripOutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;

    public void recordTripEvent(Trip trip, TripEventType eventType, String idempotencyKey) {
        try {
            UUID eventId = UUID.randomUUID();
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("eventId", eventId.toString());
            envelope.put("eventType", eventType.name());
            envelope.put("occurredAt", Instant.now().toString());
            envelope.put("tripId", trip.getId().toString());
            envelope.put("riderId", trip.getRiderId().toString());
            envelope.put("driverId", trip.getDriverId() != null ? trip.getDriverId().toString() : null);
            envelope.put("status", trip.getStatus().name());
            if (trip.getPickupLocation() != null) {
                envelope.put("pickupLatitude", trip.getPickupLocation().getLatitude());
                envelope.put("pickupLongitude", trip.getPickupLocation().getLongitude());
            }
            if (trip.getDropoffLocation() != null) {
                envelope.put("dropoffLatitude", trip.getDropoffLocation().getLatitude());
                envelope.put("dropoffLongitude", trip.getDropoffLocation().getLongitude());
            }
            envelope.put("pickupAddress", trip.getPickupAddress());
            envelope.put("dropoffAddress", trip.getDropoffAddress());
            if (trip.getFareEstimate() != null) {
                envelope.put("fareEstimate", trip.getFareEstimate().getAmount());
                envelope.put("currency", trip.getFareEstimate().getCurrency());
            }
            if (eventType == TripEventType.DRIVER_ASSIGNED) {
                envelope.put("etaMinutes", 4);
            }

            String payload = objectMapper.writeValueAsString(envelope);

            TripOutboxEvent outboxEvent = TripOutboxEvent.builder()
                    .id(eventId)
                    .aggregateType("TRIP")
                    .aggregateId(trip.getId())
                    .eventType(eventType.name())
                    .payload(payload)
                    .status("PENDING")
                    .idempotencyKey(idempotencyKey)
                    .build();

            outboxRepository.save(outboxEvent);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize outbox event " + eventType, ex);
        }
    }
}
