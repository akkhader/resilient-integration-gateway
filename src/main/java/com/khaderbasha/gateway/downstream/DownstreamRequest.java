package com.khaderbasha.gateway.downstream;

import java.math.BigDecimal;
import java.util.UUID;

public record DownstreamRequest(
        UUID shipmentId,
        String reference,
        String origin,
        String destination,
        BigDecimal weightKg) {
}