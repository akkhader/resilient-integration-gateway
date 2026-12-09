package com.khaderbasha.gateway.shipment;

import com.khaderbasha.gateway.deadletter.DeadLetterService;
import com.khaderbasha.gateway.downstream.DownstreamClient;
import com.khaderbasha.gateway.downstream.DownstreamRejectedException;
import com.khaderbasha.gateway.downstream.DownstreamResponse;
import com.khaderbasha.gateway.downstream.DownstreamUnavailableException;
import com.khaderbasha.gateway.observability.CorrelationIdFilter;
import com.khaderbasha.gateway.observability.GatewayMetrics;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ShipmentService {

    private static final Logger log = LoggerFactory.getLogger(ShipmentService.class);
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private static final int MAX_REASON_LENGTH = 512;

    private final ShipmentRepository shipments;
    private final DeadLetterService deadLetters;
    private final DownstreamClient downstream;
    private final GatewayMetrics metrics;

    public ShipmentService(ShipmentRepository shipments,
                           DeadLetterService deadLetters,
                           DownstreamClient downstream,
                           GatewayMetrics metrics) {
        this.shipments = shipments;
        this.deadLetters = deadLetters;
        this.downstream = downstream;
        this.metrics = metrics;
    }

    /**
     * The insert is the idempotency check. There is no "select, then insert" window for two
     * concurrent callers to both pass through, and no transaction is held open across the HTTP
     * call: the row is committed PENDING first, then the downstream call runs outside a
     * transaction. Holding a database connection while waiting on a partner is how request pools
     * run out of connections.
     */
    public ShipmentResponse submit(SubmitShipmentRequest request, String idempotencyKey) {
        String key = validateKey(idempotencyKey);
        String fingerprint = fingerprint(request);

        Shipment shipment = new Shipment(UUID.randomUUID(), key, fingerprint, request, Instant.now());
        try {
            shipments.saveAndFlush(shipment);
        } catch (DataIntegrityViolationException duplicate) {
            return storedResult(key, fingerprint);
        }
        return dispatch(shipment, CorrelationIdFilter.currentCorrelationId(), false);
    }

    public ShipmentResponse replay(UUID shipmentId) {
        Shipment shipment = shipments.findById(shipmentId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "unknown shipment " + shipmentId));

        if (shipment.getStatus() == ShipmentStatus.ACCEPTED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "shipment was already accepted downstream");
        }
        if (shipment.getStatus() == ShipmentStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "shipment is still being processed");
        }
        if (!deadLetters.isParked(shipmentId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "shipment has no dead-lettered submission to replay");
        }
        log.info("replaying shipment {}", shipmentId);
        return dispatch(shipment, CorrelationIdFilter.currentCorrelationId(), false);
    }

    public ShipmentResponse get(UUID shipmentId) {
        return shipments.findById(shipmentId)
                .map(shipment -> ShipmentResponse.from(shipment, false))
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "unknown shipment " + shipmentId));
    }

    private ShipmentResponse storedResult(String idempotencyKey, String fingerprint) {
        Shipment stored = shipments.findByIdempotencyKey(idempotencyKey)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "a submission with this idempotency key is still being committed; retry"));

        if (!stored.getRequestFingerprint().equals(fingerprint)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "idempotency key was already used with a different payload");
        }
        if (stored.getStatus() == ShipmentStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "a submission with this idempotency key is still in progress");
        }

        metrics.submission("duplicate");
        log.info("idempotent replay of shipment {} (no downstream call)", stored.getId());
        return ShipmentResponse.from(stored, true);
    }

    private ShipmentResponse dispatch(Shipment shipment, String correlationId, boolean duplicate) {
        try {
            DownstreamResponse receipt = submitDownstream(shipment, correlationId);
            shipment.accept(receipt.reference(), Instant.now());
            shipments.save(shipment);
            deadLetters.clear(shipment.getId());
            metrics.submission("accepted");
            log.info("shipment {} accepted by partner as {}", shipment.getId(), receipt.reference());
            return ShipmentResponse.from(shipment, duplicate);
        } catch (RuntimeException failure) {
            Failure classified = classify(failure);
            shipment.fail(classified.reason(), Instant.now());
            shipments.save(shipment);
            deadLetters.park(shipment.getId(), shipment.getIdempotencyKey(), classified.reason());
            metrics.submission("failed");
            metrics.downstreamFailure(classified.category());
            log.warn("shipment {} parked in dead letter: {}", shipment.getId(), classified.reason());
            return ShipmentResponse.from(shipment, duplicate);
        }
    }

    private DownstreamResponse submitDownstream(Shipment shipment, String correlationId) {
        CompletableFuture<DownstreamResponse> pending =
                downstream.submit(shipment.toDownstreamRequest(), shipment.getIdempotencyKey(), correlationId);
        try {
            return pending.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DownstreamUnavailableException("interrupted while waiting for the partner", e);
        } catch (ExecutionException e) {
            throw unwrap(e);
        }
    }

    private static RuntimeException unwrap(ExecutionException e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        if (cause instanceof RuntimeException runtime && !(cause instanceof CompletionException)) {
            return runtime;
        }
        return new DownstreamUnavailableException("downstream future failed: " + cause, cause);
    }

    private static Failure classify(Throwable failure) {
        if (find(failure, CallNotPermittedException.class) != null) {
            return new Failure("circuit_open",
                    "CIRCUIT_OPEN: circuit breaker rejected the call; no downstream request was made");
        }
        if (find(failure, BulkheadFullException.class) != null) {
            return new Failure("concurrency_limit",
                    "CONCURRENCY_LIMIT: no downstream permit was available");
        }
        TimeoutException timeout = find(failure, TimeoutException.class);
        SocketTimeoutException socketTimeout = find(failure, SocketTimeoutException.class);
        if (timeout != null || socketTimeout != null) {
            String detail = timeout != null ? timeout.getMessage() : socketTimeout.getMessage();
            return new Failure("timeout", truncate("TIMEOUT: " + detail));
        }
        DownstreamRejectedException rejected = find(failure, DownstreamRejectedException.class);
        if (rejected != null) {
            return new Failure("rejected", truncate("REJECTED: " + rejected.getMessage()));
        }
        DownstreamUnavailableException unavailable = find(failure, DownstreamUnavailableException.class);
        if (unavailable != null) {
            return new Failure("unavailable", truncate("UNAVAILABLE: " + unavailable.getMessage()));
        }
        return new Failure("unexpected",
                truncate("UNEXPECTED: " + failure.getClass().getSimpleName() + ": " + failure.getMessage()));
    }

    private static <T extends Throwable> T find(Throwable failure, Class<T> type) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
        }
        return null;
    }

    private static String truncate(String reason) {
        return reason.length() <= MAX_REASON_LENGTH ? reason : reason.substring(0, MAX_REASON_LENGTH);
    }

    private static String validateKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key must not be blank");
        }
        String trimmed = idempotencyKey.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Idempotency-Key must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return trimmed;
    }

    private static String fingerprint(SubmitShipmentRequest request) {
        String canonical = String.join("|",
                request.reference().trim(),
                request.origin().trim(),
                request.destination().trim(),
                request.weightKg().stripTrailingZeros().toPlainString());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 must be available on a compliant JVM", e);
        }
    }

    private record Failure(String category, String reason) {
    }
}