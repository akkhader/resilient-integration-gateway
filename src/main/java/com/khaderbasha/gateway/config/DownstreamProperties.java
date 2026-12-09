package com.khaderbasha.gateway.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Timeouts are expressed per attempt, not per user request: the retry policy decides how many
 * attempts an inbound call may consume. Keeping them separate makes the worst-case latency
 * predictable without hiding retries inside one large timeout.
 */
@Validated
@ConfigurationProperties(prefix = "downstream")
public record DownstreamProperties(
        @NotBlank String baseUrl,
        @NotBlank String submissionPath,
        @NotNull Duration connectTimeout,
        @NotNull Duration readTimeout) {
}