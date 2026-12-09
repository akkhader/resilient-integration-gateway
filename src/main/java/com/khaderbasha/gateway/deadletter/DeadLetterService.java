package com.khaderbasha.gateway.deadletter;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class DeadLetterService {

    private final DeadLetterRepository repository;

    public DeadLetterService(DeadLetterRepository repository) {
        this.repository = repository;
    }

    /**
     * Upserts by shipment so a shipment that fails, is replayed, and fails again keeps one row with
     * an increasing failure count.
     */
    public void park(UUID shipmentId, String idempotencyKey, String reason) {
        Instant now = Instant.now();
        repository.findByShipmentId(shipmentId).ifPresentOrElse(
                existing -> {
                    existing.recordFailure(reason, now);
                    repository.save(existing);
                },
                () -> repository.save(DeadLetter.first(shipmentId, idempotencyKey, reason, now)));
    }

    public void clear(UUID shipmentId) {
        repository.findByShipmentId(shipmentId).ifPresent(repository::delete);
    }

    public boolean isParked(UUID shipmentId) {
        return repository.findByShipmentId(shipmentId).isPresent();
    }

    public List<DeadLetterResponse> list() {
        return repository.findAll().stream()
                .sorted((left, right) -> right.getUpdatedAt().compareTo(left.getUpdatedAt()))
                .map(DeadLetterResponse::from)
                .toList();
    }
}