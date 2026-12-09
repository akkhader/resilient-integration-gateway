package com.khaderbasha.gateway.deadletter;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;

/**
 * One row per shipment, not one row per failed attempt: the operator needs the current reason and
 * a count, not an unbounded attempt log. An attempt log belongs in a broker, which this demo
 * deliberately does not have.
 */
@Entity
@Table(name = "dead_letter",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_dead_letter_shipment",
                columnNames = "shipment_id"))
public class DeadLetter {

    @Id
    private UUID id;

    @Column(name = "shipment_id", nullable = false, updatable = false)
    private UUID shipmentId;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = 128)
    private String idempotencyKey;

    @Column(nullable = false, length = 512)
    private String reason;

    @Column(nullable = false)
    private int failures;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected DeadLetter() {
        // for JPA
    }

    private DeadLetter(UUID shipmentId, String idempotencyKey, String reason, Instant now) {
        this.id = UUID.randomUUID();
        this.shipmentId = shipmentId;
        this.idempotencyKey = idempotencyKey;
        this.reason = reason;
        this.failures = 1;
        this.createdAt = now;
        this.updatedAt = now;
    }

    static DeadLetter first(UUID shipmentId, String idempotencyKey, String reason, Instant now) {
        return new DeadLetter(shipmentId, idempotencyKey, reason, now);
    }

    void recordFailure(String reason, Instant now) {
        this.reason = reason;
        this.failures++;
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getShipmentId() {
        return shipmentId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getReason() {
        return reason;
    }

    public int getFailures() {
        return failures;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}