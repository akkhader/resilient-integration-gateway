package com.khaderbasha.gateway.deadletter;

import java.time.Instant;
import java.util.UUID;

public record DeadLetterResponse(
        UUID id,
        UUID shipmentId,
        String idempotencyKey,
        String reason,
        int failures,
        Instant createdAt,
        Instant updatedAt) {

    static DeadLetterResponse from(DeadLetter deadLetter) {
        return new DeadLetterResponse(
                deadLetter.getId(),
                deadLetter.getShipmentId(),
                deadLetter.getIdempotencyKey(),
                deadLetter.getReason(),
                deadLetter.getFailures(),
                deadLetter.getCreatedAt(),
                deadLetter.getUpdatedAt());
    }
}