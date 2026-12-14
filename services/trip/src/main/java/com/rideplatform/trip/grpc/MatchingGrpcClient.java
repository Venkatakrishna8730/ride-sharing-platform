package com.rideplatform.trip.grpc;

import com.rideplatform.grpc.matching.MatchingServiceGrpc;
import com.rideplatform.grpc.matching.RequestMatchRequest;
import com.rideplatform.grpc.matching.RequestMatchResponse;
import com.rideplatform.trip.domain.entity.Trip;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class MatchingGrpcClient {

    private final ManagedChannel channel;
    private final MatchingServiceGrpc.MatchingServiceBlockingStub stub;

    public MatchingGrpcClient(
            @Value("${grpc.clients.matching.host:localhost}") String host,
            @Value("${grpc.clients.matching.port:9084}") int port) {
        this.channel = ManagedChannelBuilder.forAddress(host, port)
                .usePlaintext()
                .build();
        this.stub = MatchingServiceGrpc.newBlockingStub(this.channel);
        log.info("[gRPC Client] MatchingGrpcClient configured for {}:{}", host, port);
    }

    public void requestMatch(Trip trip) {
        try {
            RequestMatchRequest request = RequestMatchRequest.newBuilder()
                    .setTripId(trip.getId().toString())
                    .setRiderId(trip.getRiderId().toString())
                    .setPickupLatitude(trip.getPickupLocation().getLatitude())
                    .setPickupLongitude(trip.getPickupLocation().getLongitude())
                    .setPickupAddress(trip.getPickupAddress() != null ? trip.getPickupAddress() : "")
                    .setDropoffLatitude(trip.getDropoffLocation().getLatitude())
                    .setDropoffLongitude(trip.getDropoffLocation().getLongitude())
                    .setDropoffAddress(trip.getDropoffAddress() != null ? trip.getDropoffAddress() : "")
                    .setCurrency(trip.getFareEstimate() != null ? trip.getFareEstimate().getCurrency() : "USD")
                    .build();

            RequestMatchResponse response = stub.withDeadlineAfter(3, TimeUnit.SECONDS).requestMatch(request);
            log.info("MatchingService RequestMatch response for trip {}: accepted={}", trip.getId(), response.getAccepted());
        } catch (Exception ex) {
            log.warn("Failed to invoke MatchingService RequestMatch for trip {}: {}", trip.getId(), ex.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        channel.shutdown();
    }
}
