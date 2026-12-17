package com.rideplatform.pricing.grpc;

import com.rideplatform.grpc.pricing.GetFareRequest;
import com.rideplatform.grpc.pricing.GetFareResponse;
import com.rideplatform.grpc.pricing.PricingServiceGrpc;
import com.rideplatform.pricing.dto.FareEstimateResponseDto;
import com.rideplatform.pricing.service.PricingCalculatorService;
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
public class PricingGrpcServer extends PricingServiceGrpc.PricingServiceImplBase {

    private final PricingCalculatorService pricingCalculatorService;
    private final int grpcPort;
    private Server server;

    public PricingGrpcServer(
            PricingCalculatorService pricingCalculatorService,
            @Value("${grpc.port:9085}") int grpcPort) {
        this.pricingCalculatorService = pricingCalculatorService;
        this.grpcPort = grpcPort;
    }

    @PostConstruct
    public void start() throws IOException {
        this.server = ServerBuilder.forPort(grpcPort)
                .addService(this)
                .build()
                .start();
        log.info("[gRPC Server] PricingService started on port {}", grpcPort);
    }

    @PreDestroy
    public void stop() {
        if (this.server != null) {
            this.server.shutdown();
        }
    }

    @Override
    public void getFare(GetFareRequest request, StreamObserver<GetFareResponse> responseObserver) {
        FareEstimateResponseDto result = pricingCalculatorService.calculateFare(
                request.getPickupLatitude(),
                request.getPickupLongitude(),
                request.getDropoffLatitude(),
                request.getDropoffLongitude(),
                request.getCurrency(),
                request.getAvailableDrivers()
        );

        GetFareResponse response = GetFareResponse.newBuilder()
                .setBaseFare(result.getBaseFare().doubleValue())
                .setDistanceKm(result.getDistanceKm())
                .setDistanceFare(result.getDistanceFare().doubleValue())
                .setSurgeMultiplier(result.getSurgeMultiplier())
                .setTotalFare(result.getTotalFare().doubleValue())
                .setCurrency(result.getCurrency())
                .setZoneId(result.getZoneId())
                .setFallbackUsed(false)
                .build();

        responseObserver.onNext(response);
        responseObserver.onCompleted();
    }
}
