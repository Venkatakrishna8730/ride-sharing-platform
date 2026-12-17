package com.rideplatform.matching.grpc;

import com.rideplatform.grpc.matching.*;
import com.rideplatform.matching.service.MatchingOrchestratorService;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Slf4j
@Component
public class MatchingGrpcServer extends MatchingServiceGrpc.MatchingServiceImplBase {

    private final MatchingOrchestratorService orchestratorService;
    private final int grpcPort;
    private Server server;

    public MatchingGrpcServer(
            MatchingOrchestratorService orchestratorService,
            @Value("${grpc.port:9084}") int grpcPort) {
        this.orchestratorService = orchestratorService;
        this.grpcPort = grpcPort;
    }

    @PostConstruct
    public void start() throws IOException {
        this.server = ServerBuilder.forPort(grpcPort)
                .addService(this)
                .build()
                .start();
        log.info("[gRPC Server] MatchingService started on port {}", grpcPort);
    }

    @PreDestroy
    public void stop() {
        if (this.server != null) {
            this.server.shutdown();
        }
    }

    @Override
    public void requestMatch(RequestMatchRequest request, StreamObserver<RequestMatchResponse> responseObserver) {
        log.info("Received gRPC RequestMatch for trip {}", request.getTripId());
        orchestratorService.initiateMatch(request);

        responseObserver.onNext(RequestMatchResponse.newBuilder()
                .setAccepted(true)
                .setMessage("Matching workflow initiated for trip " + request.getTripId())
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void offerAccepted(OfferDecisionRequest request, StreamObserver<OfferDecisionResponse> responseObserver) {
        log.info("Received gRPC OfferAccepted for trip {} by driver {}", request.getTripId(), request.getDriverId());
        OfferDecisionResponse response = orchestratorService.handleOfferAccepted(request.getTripId(), request.getDriverId());
        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }

    @Override
    public void offerDeclined(OfferDecisionRequest request, StreamObserver<OfferDecisionResponse> responseObserver) {
        log.info("Received gRPC OfferDeclined for trip {} by driver {}", request.getTripId(), request.getDriverId());
        OfferDecisionResponse response = orchestratorService.handleOfferDeclined(request.getTripId(), request.getDriverId());
        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }
}
