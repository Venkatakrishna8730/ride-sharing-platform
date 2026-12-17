package com.rideplatform.matching.grpc;

import com.rideplatform.grpc.pricing.GetFareRequest;
import com.rideplatform.grpc.pricing.GetFareResponse;
import com.rideplatform.grpc.pricing.PricingServiceGrpc;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class PricingGrpcClient {

    private static final double EARTH_RADIUS_KM = 6371.0;

    private final ManagedChannel channel;
    private final PricingServiceGrpc.PricingServiceBlockingStub stub;
    private final CircuitBreaker circuitBreaker;

    public PricingGrpcClient(
            @Value("${grpc.clients.pricing.host:localhost}") String host,
            @Value("${grpc.clients.pricing.port:9085}") int port) {
        this.channel = ManagedChannelBuilder.forAddress(host, port)
                .usePlaintext()
                .build();
        this.stub = PricingServiceGrpc.newBlockingStub(this.channel);

        CircuitBreakerConfig cbConfig = CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(3)
                .waitDurationInOpenState(Duration.ofSeconds(15))
                .build();
        this.circuitBreaker = CircuitBreaker.of("pricing-grpc", cbConfig);
        log.info("[gRPC Client] PricingGrpcClient configured for {}:{} with Resilience4j CircuitBreaker", host, port);
    }

    public GetFareResponse getFare(
            double pickupLat,
            double pickupLon,
            double dropoffLat,
            double dropoffLon,
            String currency,
            int availableDrivers) {
        try {
            return circuitBreaker.executeSupplier(() ->
                    stub.withDeadlineAfter(2, TimeUnit.SECONDS)
                            .getFare(GetFareRequest.newBuilder()
                                    .setPickupLatitude(pickupLat)
                                    .setPickupLongitude(pickupLon)
                                    .setDropoffLatitude(dropoffLat)
                                    .setDropoffLongitude(dropoffLon)
                                    .setCurrency(currency != null ? currency : "USD")
                                    .setAvailableDrivers(availableDrivers)
                                    .build())
            );
        } catch (Exception ex) {
            log.warn("[Pricing Fallback] CircuitBreaker/gRPC fallback activated: {}", ex.getMessage());
            return fallbackFare(pickupLat, pickupLon, dropoffLat, dropoffLon, currency);
        }
    }

    public static GetFareResponse fallbackFare(
            double pickupLat,
            double pickupLon,
            double dropoffLat,
            double dropoffLon,
            String currency) {
        double distanceKm = haversineKm(pickupLat, pickupLon, dropoffLat, dropoffLon);
        double baseFare = 2.50;
        double distanceFare = BigDecimal.valueOf(1.75 * distanceKm).setScale(2, RoundingMode.HALF_UP).doubleValue();
        double totalFare = BigDecimal.valueOf(baseFare + distanceFare).setScale(2, RoundingMode.HALF_UP).doubleValue();

        return GetFareResponse.newBuilder()
                .setBaseFare(baseFare)
                .setDistanceKm(Math.round(distanceKm * 100.0) / 100.0)
                .setDistanceFare(distanceFare)
                .setSurgeMultiplier(1.0)
                .setTotalFare(totalFare)
                .setCurrency(currency != null && !currency.isBlank() ? currency : "USD")
                .setZoneId("fallback")
                .setFallbackUsed(true)
                .build();
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return EARTH_RADIUS_KM * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    @PreDestroy
    public void shutdown() {
        channel.shutdown();
    }
}
