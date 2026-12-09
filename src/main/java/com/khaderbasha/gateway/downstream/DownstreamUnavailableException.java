package com.khaderbasha.gateway.downstream;

/**
 * Transient partner failure: connection problems, timeouts, or any 5xx. This is the only
 * exception type the retry policy is allowed to repeat.
 */
public class DownstreamUnavailableException extends RuntimeException {

    public DownstreamUnavailableException(String message) {
        super(message);
    }

    public DownstreamUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}