package com.rideplatform.trip.service;

import com.rideplatform.trip.domain.entity.TripOutboxEvent;
import com.rideplatform.trip.repository.TripOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxRelayScheduler {

    private final TripOutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;

    @Value("${outbox.topic:ride.events}")
    private String rideEventsTopic;

    @Scheduled(fixedDelayString = "${outbox.poll-interval-ms:250}")
    @Transactional
    public void relayPendingEvents() {
        List<TripOutboxEvent> pending = outboxRepository.findPendingBatchForPublish();
        if (pending.isEmpty()) {
            return;
        }

        for (TripOutboxEvent event : pending) {
            try {
                // Key by aggregateId (tripId) for strict per-trip Kafka partition ordering
                kafkaTemplate.send(rideEventsTopic, event.getAggregateId().toString(), event.getPayload())
                        .get(5, TimeUnit.SECONDS);

                event.setStatus("PUBLISHED");
                event.setPublishedAt(Instant.now());
                outboxRepository.save(event);
                log.info("Relayed outbox event {} ({}) for trip {}", event.getId(), event.getEventType(), event.getAggregateId());
            } catch (Exception ex) {
                log.warn("Outbox relay failed for event {} (will retry next poll): {}", event.getId(), ex.getMessage());
                break;
            }
        }
    }
}
