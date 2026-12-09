package com.khaderbasha.gateway.shipment;

import com.khaderbasha.gateway.downstream.DownstreamRequest;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The unique constraint, not application code, decides which of two simultaneous submissions with
 * the same idempotency key wins. The loser reads this row instead of calling the partner.
 */
@Entity
@Table(name = "shipment",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_shipment_idempotency_key",
                columnNames = "idempotency_key"))
public class Shipment {

    @Id
    private UUID id;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = 128)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", nullable = false, updatable = false, length = 64)
    private String requestFingerprint;

    @Column(nullable = false, length = 64)
    private String reference;

    @Column(nullable = false, length = 64)
    private String origin;

    @Column(nullable = false, length = 64)
    private String destination;

    @Column(name = "weight_kg", nullable = false, precision = 12, scale = 3)
    private BigDecimal weightKg;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ShipmentStatus status;

    @Column(name = "downstream_reference", length = 128)
    private String downstreamReference;

    @Column(name = "failure_reason", length = 512)
    private String failureReason;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Shipment() {
        // for JPA
    }

    Shipment(UUID id,
             String idempotencyKey,
             String requestFingerprint,
             SubmitShipmentRequest payload,
             Instant now) {
        this.id = id;
        this.idempotencyKey = idempotencyKey;
        this.requestFingerprint = requestFingerprint;
        this.reference = payload.reference().trim();
        this.origin = payload.origin().trim();
        this.destination = payload.destination().trim();
        this.weightKg = payload.weightKg();
        this.status = ShipmentStatus.PENDING;
        this.createdAt = now;
        this.updatedAt = now;
    }

    void accept(String partnerReference, Instant now) {
        this.status = ShipmentStatus.ACCEPTED;
        this.downstreamReference = partnerReference;
        this.failureReason = null;
        this.updatedAt = now;
    }

    void fail(String reason, Instant now) {
        this.status = ShipmentStatus.FAILED;
        this.downstreamReference = null;
        this.failureReason = reason;
        this.updatedAt = now;
    }

    DownstreamRequest toDownstreamRequest() {
        return new DownstreamRequest(id, reference, origin, destination, weightKg);
    }

    public UUID getId() {
        return id;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public ShipmentStatus getStatus() {
        return status;
    }

    public String getDownstreamReference() {
        return downstreamReference;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}