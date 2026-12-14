package com.rideplatform.matching.grpc;

import com.rideplatform.grpc.location.*;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class DriverLocationGrpcClient {

    private final ManagedChannel channel;
    private final DriverLocationServiceGrpc.DriverLocationServiceBlockingStub stub;

    public DriverLocationGrpcClient(
            @Value("${grpc.clients.driver-location.host:localhost}") String host,
            @Value("${grpc.clients.driver-location.port:9081}") int port) {
        this.channel = ManagedChannelBuilder.forAddress(host, port)
                .usePlaintext()
                .build();
        this.stub = DriverLocationServiceGrpc.newBlockingStub(this.channel);
        log.info("[gRPC Client] DriverLocationGrpcClient configured for {}:{}", host, port);
    }

    public List<NearbyDriver> findNearby(double lat, double lon, double radiusKm, int limit) {
        try {
            FindNearbyResponse response = stub.withDeadlineAfter(3, TimeUnit.SECONDS)
                    .findNearby(FindNearbyRequest.newBuilder()
                            .setLatitude(lat)
                            .setLongitude(lon)
                            .setRadiusKm(radiusKm)
                            .setLimit(limit)
                            .setOnlyAvailable(true)
                            .build());
            return response.getDriversList();
        } catch (Exception ex) {
            log.error("FindNearby gRPC failed: {}", ex.getMessage());
            return Collections.emptyList();
        }
    }

    public SendOfferResponse sendOffer(SendOfferRequest request) {
        try {
            return stub.withDeadlineAfter(3, TimeUnit.SECONDS).sendOffer(request);
        } catch (Exception ex) {
            log.error("SendOffer gRPC failed for driver {}: {}", request.getDriverId(), ex.getMessage());
            return SendOfferResponse.newBuilder()
                    .setDelivered(false)
                    .setReason("gRPC error: " + ex.getMessage())
                    .build();
        }
    }

    public void updateDriverStatus(String driverId, String status, String activeTripId) {
        try {
            stub.withDeadlineAfter(3, TimeUnit.SECONDS)
                    .updateDriverStatus(UpdateDriverStatusRequest.newBuilder()
                            .setDriverId(driverId)
                            .setStatus(status)
                            .setActiveTripId(activeTripId != null ? activeTripId : "")
                            .build());
        } catch (Exception ex) {
            log.warn("UpdateDriverStatus gRPC failed for driver {}: {}", driverId, ex.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        channel.shutdown();
    }
}
