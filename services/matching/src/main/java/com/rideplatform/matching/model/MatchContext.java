package com.rideplatform.matching.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MatchContext {
    private String tripId;
    private String riderId;
    private double pickupLatitude;
    private double pickupLongitude;
    private String pickupAddress;
    private double dropoffLatitude;
    private double dropoffLongitude;
    private String dropoffAddress;
    private String currency;
    private double fareEstimate;
    private double surgeMultiplier;
    private boolean fallbackPricingUsed;
    private String currentOfferedDriverId;
    private long offerExpiresAtEpochMs;
}
