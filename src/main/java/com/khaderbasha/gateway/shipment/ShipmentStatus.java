package com.khaderbasha.gateway.shipment;

/**
 * PENDING is only visible to a duplicate caller while the first submission is in flight; it is
 * never the final state of a request.
 */
public enum ShipmentStatus {
    PENDING,
    ACCEPTED,
    FAILED
}