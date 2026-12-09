package com.khaderbasha.gateway.observability;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Business-level signals that survive a change of resilience library: how many submissions the
 * gateway accepted or parked, and how much of the latency budget a downstream attempt consumed.
 * Resilience4j publishes its own decorator metrics as well; these counters answer product-level
 * questions that decorator metrics cannot.
 */
@Component
public class GatewayMetrics {

    private final MeterRegistry registry;
    private final Counter attempts;
    private final Counter successes;
    private final Timer latency;

    public GatewayMetrics(MeterRegistry registry, CircuitBreakerRegistry circuitBreakers) {
        this.registry = registry;
        this.attempts = Counter.builder("gateway.downstream.attempts")
                .description("Downstream HTTP attempts, including retries")
                .register(registry);
        this.successes = Counter.builder("gateway.downstream.successes")
                .description("Downstream attempts that returned a usable acknowledgement")
                .register(registry);
        this.latency = Timer.builder("gateway.downstream.latency")
                .description("Wall time of a single downstream HTTP attempt")
                .register(registry);

        CircuitBreaker breaker = circuitBreakers.circuitBreaker("downstream");
        Gauge.builder("gateway.downstream.circuit.state", breaker, GatewayMetrics::stateValue)
                .description("0=closed, 1=half-open, 2=open, 3=disabled or metrics-only, 4=forced open")
                .register(registry);
    }

    public void downstreamAttempt() {
        attempts.increment();
    }

    public void downstreamSuccess() {
        successes.increment();
    }

    public void submission(String outcome) {
        registry.counter("gateway.shipments.submitted", "outcome", outcome).increment();
    }

    public void downstreamFailure(String category) {
        registry.counter("gateway.downstream.failures", "reason", category).increment();
    }

    public <T> T recordDownstreamLatency(Supplier<T> call) {
        return latency.record(call);
    }

    private static double stateValue(CircuitBreaker breaker) {
        return switch (breaker.getState()) {
            case CLOSED -> 0;
            case HALF_OPEN -> 1;
            case OPEN -> 2;
            case FORCED_OPEN -> 4;
            default -> 3;
        };
    }
}