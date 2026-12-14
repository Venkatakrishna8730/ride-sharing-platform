package com.rideplatform.matching.grpc;

import com.rideplatform.grpc.trip.*;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class TripGrpcClient {

    private final ManagedChannel channel;
    private final TripServiceGrpc.TripServiceBlockingStub stub;

    public TripGrpcClient(
            @Value("${grpc.clients.trip.host:localhost}") String host,
            @Value("${grpc.clients.trip.port:9083}") int port) {
        this.channel = ManagedChannelBuilder.forAddress(host, port)
                .usePlaintext()
                .build();
        this.stub = TripServiceGrpc.newBlockingStub(this.channel);
        log.info("[gRPC Client] TripGrpcClient configured for {}:{}", host, port);
    }

    public AssignDriverResponse assignDriver(
            String tripId,
            String driverId,
            double fareAmount,
            String currency,
            String idempotencyKey) {
        return stub.withDeadlineAfter(5, TimeUnit.SECONDS)
                .assignDriver(AssignDriverRequest.newBuilder()
                        .setTripId(tripId)
                        .setDriverId(driverId)
                        .setFareAmount(fareAmount)
                        .setCurrency(currency != null ? currency : "USD")
                        .setIdempotencyKey(idempotencyKey)
                        .build());
    }

    public NoDriversResponse markNoDriversAvailable(String tripId, String reason) {
        try {
            return stub.withDeadlineAfter(3, TimeUnit.SECONDS)
                    .markNoDriversAvailable(NoDriversRequest.newBuilder()
                            .setTripId(tripId)
                            .setReason(reason)
                            .build());
        } catch (Exception ex) {
            log.error("MarkNoDriversAvailable gRPC failed for trip {}: {}", tripId, ex.getMessage());
            return NoDriversResponse.newBuilder().setUpdated(false).build();
        }
    }

    @PreDestroy
    public void shutdown() {
        channel.shutdown();
    }
}
