package com.rideplatform.matching.service;

import com.rideplatform.grpc.location.NearbyDriver;
import com.rideplatform.grpc.location.SendOfferRequest;
import com.rideplatform.grpc.location.SendOfferResponse;
import com.rideplatform.grpc.matching.OfferDecisionResponse;
import com.rideplatform.grpc.pricing.GetFareResponse;
import com.rideplatform.grpc.trip.AssignDriverResponse;
import com.rideplatform.matching.grpc.DriverLocationGrpcClient;
import com.rideplatform.matching.grpc.PricingGrpcClient;
import com.rideplatform.matching.grpc.TripGrpcClient;
import com.rideplatform.matching.model.MatchContext;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MatchingOrchestratorServiceTest {

    @Test
    void skipsAlreadyClaimedDriverAndOffersSecondCandidate() {
        RedisClaimService claimService = Mockito.mock(RedisClaimService.class);
        DriverLocationGrpcClient locationClient = Mockito.mock(DriverLocationGrpcClient.class);
        PricingGrpcClient pricingClient = Mockito.mock(PricingGrpcClient.class);
        TripGrpcClient tripClient = Mockito.mock(TripGrpcClient.class);

        NearbyDriver d1 = NearbyDriver.newBuilder().setDriverId("driver-1").setDistanceKm(0.5).build();
        NearbyDriver d2 = NearbyDriver.newBuilder().setDriverId("driver-2").setDistanceKm(1.2).build();

        when(locationClient.findNearby(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of(d1, d2));
        when(pricingClient.getFare(anyDouble(), anyDouble(), anyDouble(), anyDouble(), anyString(), anyInt()))
                .thenReturn(GetFareResponse.newBuilder().setTotalFare(12.50).setSurgeMultiplier(1.25).build());

        when(claimService.isDriverRejected(anyString(), anyString())).thenReturn(false);
        when(claimService.tryClaimDriver("driver-1", "trip-1", 15000)).thenReturn(false);
        when(claimService.tryClaimDriver("driver-2", "trip-1", 15000)).thenReturn(true);
        when(locationClient.sendOffer(any(SendOfferRequest.class)))
                .thenReturn(SendOfferResponse.newBuilder().setDelivered(true).build());

        MatchingOrchestratorService service = new MatchingOrchestratorService(
                claimService, locationClient, pricingClient, tripClient, 15000, 0, 5.0, 15.0, 10
        );

        MatchContext ctx = MatchContext.builder()
                .tripId("trip-1")
                .riderId("rider-1")
                .pickupLatitude(12.97)
                .pickupLongitude(77.59)
                .dropoffLatitude(12.99)
                .dropoffLongitude(77.61)
                .currency("USD")
                .build();

        service.dispatchNextCandidate(ctx);

        verify(claimService).setActiveOffer("trip-1", "driver-2", 20000);
        verify(locationClient, times(1)).sendOffer(argThat(req -> "driver-2".equals(req.getDriverId())));
        verifyNoInteractions(tripClient);
    }

    @Test
    void assignsDriverAndMarksOnTripWhenOfferAccepted() {
        RedisClaimService claimService = Mockito.mock(RedisClaimService.class);
        DriverLocationGrpcClient locationClient = Mockito.mock(DriverLocationGrpcClient.class);
        PricingGrpcClient pricingClient = Mockito.mock(PricingGrpcClient.class);
        TripGrpcClient tripClient = Mockito.mock(TripGrpcClient.class);

        when(claimService.consumeActiveOffer("trip-1", "driver-2")).thenReturn(true);
        when(claimService.getClaimOwner("driver-2")).thenReturn("trip-1");
        when(claimService.getMatchContext("trip-1")).thenReturn(
                MatchContext.builder().tripId("trip-1").fareEstimate(15.0).currency("USD").build()
        );
        when(tripClient.assignDriver("trip-1", "driver-2", 15.0, "USD", "assign:trip-1:driver-2"))
                .thenReturn(AssignDriverResponse.newBuilder()
                        .setAssigned(true)
                        .setCurrentStatus("ACCEPTED")
                        .setMessage("Assigned")
                        .build());

        MatchingOrchestratorService service = new MatchingOrchestratorService(
                claimService, locationClient, pricingClient, tripClient, 15000, 0, 5.0, 15.0, 10
        );

        OfferDecisionResponse resp = service.handleOfferAccepted("trip-1", "driver-2");

        assertTrue(resp.getSuccess());
        verify(claimService).promoteClaimToOnTrip("driver-2", "trip-1", 7200);
        verify(locationClient).updateDriverStatus("driver-2", "ON_TRIP", "trip-1");
    }
}
