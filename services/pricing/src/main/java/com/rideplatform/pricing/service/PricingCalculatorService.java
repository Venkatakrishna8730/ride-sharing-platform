package com.rideplatform.pricing.service;

import com.rideplatform.pricing.dto.FareEstimateResponseDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class PricingCalculatorService {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final String SURGE_CACHE_PREFIX = "surge:zone:";
    private static final String SURGE_DEMAND_PREFIX = "surge:demand:";
    private static final String SURGE_LOCK_PREFIX = "surge:lock:";

    private final StringRedisTemplate redisTemplate;
    private final BigDecimal baseFare;
    private final BigDecimal perKmRate;
    private final long surgeCacheTtlSec;
    private final long demandWindowSec;

    // In-JVM single-flight coalescer to prevent cache stampedes on hot surge zones
    private final ConcurrentHashMap<String, CompletableFuture<Double>> inFlightSurgeCalculations = new ConcurrentHashMap<>();

    public PricingCalculatorService(
            StringRedisTemplate redisTemplate,
            @Value("${pricing.base-fare:2.50}") BigDecimal baseFare,
            @Value("${pricing.per-km-rate:1.75}") BigDecimal perKmRate,
            @Value("${pricing.surge-cache-ttl-sec:30}") long surgeCacheTtlSec,
            @Value("${pricing.demand-window-sec:300}") long demandWindowSec) {
        this.redisTemplate = redisTemplate;
        this.baseFare = baseFare;
        this.perKmRate = perKmRate;
        this.surgeCacheTtlSec = surgeCacheTtlSec;
        this.demandWindowSec = demandWindowSec;
    }

    public FareEstimateResponseDto calculateFare(
            double pickupLat,
            double pickupLon,
            double dropoffLat,
            double dropoffLon,
            String currency,
            int availableDrivers) {
        double distanceKm = haversineKm(pickupLat, pickupLon, dropoffLat, dropoffLon);
        String zoneId = toZoneId(pickupLat, pickupLon);
        double surge = getSurgeMultiplier(zoneId, availableDrivers);

        BigDecimal distanceFare = perKmRate.multiply(BigDecimal.valueOf(distanceKm))
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal subtotal = baseFare.add(distanceFare);
        BigDecimal totalFare = subtotal.multiply(BigDecimal.valueOf(surge))
                .setScale(2, RoundingMode.HALF_UP);

        return FareEstimateResponseDto.builder()
                .baseFare(baseFare.setScale(2, RoundingMode.HALF_UP))
                .distanceKm(Math.round(distanceKm * 100.0) / 100.0)
                .distanceFare(distanceFare)
                .surgeMultiplier(surge)
                .totalFare(totalFare)
                .currency(currency != null && !currency.isBlank() ? currency : "USD")
                .zoneId(zoneId)
                .fallbackUsed(false)
                .build();
    }

    public void recordDemand(double lat, double lon) {
        String zoneId = toZoneId(lat, lon);
        String demandKey = SURGE_DEMAND_PREFIX + zoneId;
        try {
            Long count = redisTemplate.opsForValue().increment(demandKey);
            if (count != null && count == 1L) {
                redisTemplate.expire(demandKey, Duration.ofSeconds(demandWindowSec));
            }
            // Invalidate cached surge so elevated demand reflects promptly
            redisTemplate.delete(SURGE_CACHE_PREFIX + zoneId);
        } catch (Exception ex) {
            log.warn("Failed to record demand in Redis for zone {}: {}", zoneId, ex.getMessage());
        }
    }

    public double getSurgeMultiplier(String zoneId, int availableDrivers) {
        String cacheKey = SURGE_CACHE_PREFIX + zoneId;
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null) {
                return Double.parseDouble(cached);
            }
        } catch (Exception ex) {
            log.warn("Redis cache read failed for zone {}, defaulting surge to 1.0: {}", zoneId, ex.getMessage());
            return 1.0;
        }

        // Single-flight coalescing within this JVM instance
        CompletableFuture<Double> newFuture = new CompletableFuture<>();
        CompletableFuture<Double> existing = inFlightSurgeCalculations.putIfAbsent(zoneId, newFuture);
        if (existing != null) {
            return existing.join();
        }
        try {
            double computed = computeAndCacheSurge(zoneId, availableDrivers);
            newFuture.complete(computed);
            return computed;
        } catch (Exception e) {
            newFuture.complete(1.0);
            return 1.0;
        } finally {
            inFlightSurgeCalculations.remove(zoneId, newFuture);
        }
    }

    private double computeAndCacheSurge(String zoneId, int availableDrivers) {
        String cacheKey = SURGE_CACHE_PREFIX + zoneId;
        String lockKey = SURGE_LOCK_PREFIX + zoneId;

        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, "1", Duration.ofSeconds(2));
        if (Boolean.FALSE.equals(acquired)) {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null) {
                return Double.parseDouble(cached);
            }
        }

        try {
            String rawDemand = redisTemplate.opsForValue().get(SURGE_DEMAND_PREFIX + zoneId);
            long demand = rawDemand != null ? Long.parseLong(rawDemand) : 0L;
            double multiplier = computeSurgeFromRatio(demand, availableDrivers);
            redisTemplate.opsForValue().set(cacheKey, String.valueOf(multiplier), Duration.ofSeconds(surgeCacheTtlSec));
            return multiplier;
        } finally {
            if (Boolean.TRUE.equals(acquired)) {
                redisTemplate.delete(lockKey);
            }
        }
    }

    public static double computeSurgeFromRatio(long demand, int availableDrivers) {
        if (demand <= 0) {
            return 1.0;
        }
        int supply = Math.max(availableDrivers, 1);
        double ratio = (double) demand / supply;
        if (ratio <= 1.0) return 1.0;
        if (ratio <= 2.0) return 1.25;
        if (ratio <= 3.0) return 1.5;
        if (ratio <= 5.0) return 2.0;
        return 2.5;
    }

    public static String toZoneId(double lat, double lon) {
        double latBucket = Math.round(lat * 100.0) / 100.0;
        double lonBucket = Math.round(lon * 100.0) / 100.0;
        return String.format(Locale.US, "%.2f:%.2f", latBucket, lonBucket);
    }

    public static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }
}
