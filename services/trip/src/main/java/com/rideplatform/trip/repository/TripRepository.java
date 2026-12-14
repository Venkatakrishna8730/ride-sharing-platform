package com.rideplatform.trip.repository;

import com.rideplatform.trip.domain.entity.Trip;
import com.rideplatform.trip.domain.enums.TripStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Repository
public interface TripRepository extends JpaRepository<Trip, UUID> {
    Page<Trip> findByRiderIdOrderByCreatedAtDesc(UUID riderId, Pageable pageable);
    Page<Trip> findByDriverIdOrderByCreatedAtDesc(UUID driverId, Pageable pageable);
    List<Trip> findByStatus(TripStatus status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
        value = "UPDATE trips SET driver_id = :driverId, status = 'ACCEPTED', " +
                "fare_estimate = CASE WHEN :fareAmount IS NOT NULL AND :fareAmount > 0 THEN :fareAmount ELSE fare_estimate END, " +
                "updated_at = CURRENT_TIMESTAMP " +
                "WHERE id = :tripId AND status IN ('REQUESTED', 'MATCHING')",
        nativeQuery = true
    )
    int assignDriverConditionally(
            @Param("tripId") UUID tripId,
            @Param("driverId") UUID driverId,
            @Param("fareAmount") BigDecimal fareAmount
    );
}
