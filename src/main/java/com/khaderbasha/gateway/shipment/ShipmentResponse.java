package com.khaderbasha.gateway.shipment;

import java.time.Instant;
import java.util.UUID;

public record ShipmentResponse(
        UUID shipmentId,
        String status,
        String downstreamReference,
        String failureReason,
        boolean duplicate,
        Instant updatedAt) {

    static ShipmentResponse from(Shipment shipment, boolean duplicate) {
        return new ShipmentResponse(
                shipment.getId(),
                shipment.getStatus().name(),
                shipment.getDownstreamReference(),
                shipment.getFailureReason(),
                duplicate,
                shipment.getUpdatedAt());
    }
}