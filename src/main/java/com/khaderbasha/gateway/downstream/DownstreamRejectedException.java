package com.khaderbasha.gateway.downstream;

/**
 * The partner understood the request and refused it (4xx). Repeating the same payload cannot
 * change the outcome, so retries are skipped and the submission is dead-lettered immediately.
 */
public class DownstreamRejectedException extends RuntimeException {

    public DownstreamRejectedException(String message) {
        super(message);
    }
}