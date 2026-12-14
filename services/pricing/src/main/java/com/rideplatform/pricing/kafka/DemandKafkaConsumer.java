package com.rideplatform.pricing.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideplatform.pricing.service.PricingCalculatorService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class DemandKafkaConsumer {

    private static final String EVENT_TRIP_REQUESTED = "TRIP_REQUESTED";
    private static final String EVENT_DRIVER_ASSIGNED = "DRIVER_ASSIGNED";

    private final PricingCalculatorService pricingCalculatorService;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "${pricing.kafka.topic:ride.events}", groupId = "${spring.kafka.consumer.group-id:pricing-service}")
    public void onRideEvent(String message) {
        try {
            JsonNode root = objectMapper.readTree(message);
            String eventType = root.path("eventType").asText("");
            if (EVENT_TRIP_REQUESTED.equals(eventType) || EVENT_DRIVER_ASSIGNED.equals(eventType)) {
                JsonNode latNode = root.path("pickupLatitude");
                JsonNode lonNode = root.path("pickupLongitude");
                if (latNode.isNumber() && lonNode.isNumber()) {
                    pricingCalculatorService.recordDemand(latNode.asDouble(), lonNode.asDouble());
                    log.debug("Recorded demand from Kafka event {} at ({}, {})",
                            eventType, latNode.asDouble(), lonNode.asDouble());
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to parse ride.events message in pricing consumer: {}", ex.getMessage());
        }
    }
}
