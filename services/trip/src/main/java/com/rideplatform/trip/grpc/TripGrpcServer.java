package com.rideplatform.trip.grpc;

import com.rideplatform.grpc.trip.*;
import com.rideplatform.trip.service.TripService;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.UUID;

@Slf4j
@Component
public class TripGrpcServer extends TripServiceGrpc.TripServiceImplBase {

    private final TripService tripService;
    private final int grpcPort;
    private Server server;

    public TripGrpcServer(
            TripService tripService,
            @Value("${grpc.port:9083}") int grpcPort) {
        this.tripService = tripService;
        this.grpcPort = grpcPort;
    }

    @PostConstruct
    public void start() throws IOException {
        this.server = ServerBuilder.forPort(grpcPort)
                .addService(this)
                .build()
                .start();
        log.info("[gRPC Server] TripService started on port {}", grpcPort);
    }

    @PreDestroy
    public void stop() {
        if (this.server != null) {
            this.server.shutdown();
        }
    }

    @Override
    public void assignDriver(AssignDriverRequest request, StreamObserver<AssignDriverResponse> responseObserver) {
        try {
            UUID tripId = UUID.fromString(request.getTripId());
            UUID driverId = UUID.fromString(request.getDriverId());
            BigDecimal fare = request.getFareAmount() > 0 ? BigDecimal.valueOf(request.getFareAmount()) : null;

            AssignDriverResponse response = tripService.assignDriver(
                    tripId,
                    driverId,
                    fare,
                    request.getCurrency(),
                    request.getIdempotencyKey()
            );
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        } catch (IllegalArgumentException ex) {
            responseObserver.onNext(AssignDriverResponse.newBuilder()
                    .setAssigned(false)
                    .setMessage("Invalid UUID format: " + ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("AssignDriver gRPC error: {}", ex.getMessage(), ex);
            responseObserver.onNext(AssignDriverResponse.newBuilder()
                    .setAssigned(false)
                    .setMessage("AssignDriver failed: " + ex.getMessage())
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void markNoDriversAvailable(NoDriversRequest request, StreamObserver<NoDriversResponse> responseObserver) {
        try {
            UUID tripId = UUID.fromString(request.getTripId());
            NoDriversResponse response = tripService.markNoDriversAvailable(tripId, request.getReason());
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        } catch (Exception ex) {
            log.error("MarkNoDriversAvailable gRPC error: {}", ex.getMessage(), ex);
            responseObserver.onNext(NoDriversResponse.newBuilder().setUpdated(false).build());
            responseObserver.onCompleted();
        }
    }
}
