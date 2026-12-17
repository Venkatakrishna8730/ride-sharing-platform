package com.rideplatform.pricing.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FareEstimateResponseDto {
    private BigDecimal baseFare;
    private double distanceKm;
    private BigDecimal distanceFare;
    private double surgeMultiplier;
    private BigDecimal totalFare;
    private String currency;
    private String zoneId;
    private boolean fallbackUsed;
}
