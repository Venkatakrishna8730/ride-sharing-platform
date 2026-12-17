package com.rideplatform.pricing.service;

import com.rideplatform.pricing.dto.FareEstimateResponseDto;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class PricingCalculatorServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void calculatesBaseAndSurgeFare() {
        StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("surge:zone:12.97:77.59")).thenReturn(null);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(ops.get("surge:demand:12.97:77.59")).thenReturn("6");

        PricingCalculatorService service = new PricingCalculatorService(
                redis,
                BigDecimal.valueOf(2.50),
                BigDecimal.valueOf(1.75),
                30,
                300
        );

        FareEstimateResponseDto estimate = service.calculateFare(12.9716, 77.5946, 12.9916, 77.6146, "USD", 2);
        assertEquals(1.5, estimate.getSurgeMultiplier());
        assertTrue(estimate.getDistanceKm() > 2.0);
        assertTrue(estimate.getTotalFare().compareTo(estimate.getBaseFare()) > 0);
        assertEquals("12.97:77.59", estimate.getZoneId());
        assertFalse(estimate.isFallbackUsed());
    }

    @Test
    void surgeScalesWithDemandRatioAndClamps() {
        assertEquals(1.0, PricingCalculatorService.computeSurgeFromRatio(0, 5));
        assertEquals(1.0, PricingCalculatorService.computeSurgeFromRatio(2, 2));
        assertEquals(1.25, PricingCalculatorService.computeSurgeFromRatio(3, 2));
        assertEquals(1.5, PricingCalculatorService.computeSurgeFromRatio(6, 2));
        assertEquals(2.0, PricingCalculatorService.computeSurgeFromRatio(8, 2));
        assertEquals(2.5, PricingCalculatorService.computeSurgeFromRatio(50, 2));
    }
}
