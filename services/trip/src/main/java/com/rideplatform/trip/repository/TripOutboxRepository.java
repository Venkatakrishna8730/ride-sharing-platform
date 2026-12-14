package com.rideplatform.trip.repository;

import com.rideplatform.trip.domain.entity.TripOutboxEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface TripOutboxRepository extends JpaRepository<TripOutboxEvent, UUID> {

    Optional<TripOutboxEvent> findByIdempotencyKey(String idempotencyKey);

    @Query(
        value = "SELECT * FROM trip_outbox WHERE status = 'PENDING' ORDER BY created_at ASC LIMIT 50 FOR UPDATE SKIP LOCKED",
        nativeQuery = true
    )
    List<TripOutboxEvent> findPendingBatchForPublish();
}
