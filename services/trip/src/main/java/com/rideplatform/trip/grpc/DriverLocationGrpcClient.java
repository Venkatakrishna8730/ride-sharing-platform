package com.rideplatform.trip.grpc;

import com.rideplatform.grpc.location.DriverLocationServiceGrpc;
import com.rideplatform.grpc.location.UpdateDriverStatusRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;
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

    public void markDriverAvailable(UUID driverId) {
        if (driverId == null) {
            return;
        }
        try {
            stub.withDeadlineAfter(3, TimeUnit.SECONDS)
                    .updateDriverStatus(UpdateDriverStatusRequest.newBuilder()
                            .setDriverId(driverId.toString())
                            .setStatus("AVAILABLE")
                            .setActiveTripId("")
                            .build());
            log.info("Reset driver {} status to AVAILABLE via gRPC", driverId);
        } catch (Exception ex) {
            log.warn("Failed to reset driver {} status to AVAILABLE: {}", driverId, ex.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        channel.shutdown();
    }
}
