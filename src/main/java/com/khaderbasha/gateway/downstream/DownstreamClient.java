package com.khaderbasha.gateway.downstream;

import com.khaderbasha.gateway.config.DownstreamProperties;
import com.khaderbasha.gateway.observability.GatewayMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.github.resilience4j.timelimiter.annotation.TimeLimiter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class DownstreamClient {

    static final String INSTANCE = "downstream";
    private static final Logger log = LoggerFactory.getLogger(DownstreamClient.class);
    private static final int MAX_ERROR_BODY_CHARS = 200;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final Executor executor;
    private final String submissionPath;
    private final GatewayMetrics metrics;

    public DownstreamClient(RestClient downstreamRestClient,
                            ObjectMapper objectMapper,
                            @Qualifier("downstreamExecutor") Executor executor,
                            DownstreamProperties properties,
                            GatewayMetrics metrics) {
        this.restClient = downstreamRestClient;
        this.objectMapper = objectMapper;
        this.executor = executor;
        this.submissionPath = properties.submissionPath();
        this.metrics = metrics;
    }

    /**
     * Returns a future instead of blocking so the time limiter can abandon an attempt while the
     * socket read is still in progress. The blocking HTTP call happens on a bounded worker pool.
     *
     * <p>Annotation order mirrors the aspect order used by resilience4j: retry is outermost and
     * re-enters the circuit breaker, time limiter, and bulkhead for every attempt. A retry is
     * therefore visible to the circuit breaker as a separate downstream call.
     */
    @Retry(name = INSTANCE)
    @CircuitBreaker(name = INSTANCE)
    @TimeLimiter(name = INSTANCE)
    @Bulkhead(name = INSTANCE)
    public CompletableFuture<DownstreamResponse> submit(DownstreamRequest request,
                                                        String idempotencyKey,
                                                        String correlationId) {
        return CompletableFuture.supplyAsync(() -> post(request, idempotencyKey, correlationId), executor);
    }

    private DownstreamResponse post(DownstreamRequest request, String idempotencyKey, String correlationId) {
        metrics.downstreamAttempt();
        return metrics.recordDownstreamLatency(() -> {
            try {
                return restClient.post()
                        .uri(submissionPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", idempotencyKey)
                        .header("X-Correlation-Id", correlationId)
                        .body(request)
                        .exchange((httpRequest, httpResponse) ->
                                toResponse(httpResponse, request.shipmentId()));
            } catch (RestClientException e) {
                throw new DownstreamUnavailableException("partner call failed: " + e.getMessage(), e);
            }
        });
    }

    /**
     * Status handling is explicit rather than delegated to the default 4xx/5xx exceptions: the two
     * cases have opposite retry semantics, and the partner's error body is the only diagnostic an
     * operator gets.
     */
    private DownstreamResponse toResponse(ClientHttpResponse response, UUID shipmentId) throws IOException {
        int status = response.getStatusCode().value();
        String body = StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);

        if (status >= 200 && status < 300) {
            DownstreamResponse parsed;
            try {
                parsed = objectMapper.readValue(body, DownstreamResponse.class);
            } catch (JsonProcessingException e) {
                throw new DownstreamUnavailableException("partner returned an unreadable acknowledgement", e);
            }
            if (parsed.reference() == null || parsed.reference().isBlank()) {
                throw new DownstreamUnavailableException("partner returned no usable acknowledgement");
            }
            metrics.downstreamSuccess();
            log.debug("downstream accepted shipment {}", shipmentId);
            return parsed;
        }

        String detail = describeBody(body);
        if (status >= 400 && status < 500) {
            throw new DownstreamRejectedException("partner rejected the submission: HTTP " + status + detail);
        }
        throw new DownstreamUnavailableException("partner returned HTTP " + status + detail);
    }

    private static String describeBody(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String compact = body.replaceAll("\\s+", " ").trim();
        if (compact.length() > MAX_ERROR_BODY_CHARS) {
            compact = compact.substring(0, MAX_ERROR_BODY_CHARS);
        }
        return " (" + compact + ")";
    }
}