package com.khaderbasha.gateway.deadletter;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeadLetterRepository extends JpaRepository<DeadLetter, UUID> {

    Optional<DeadLetter> findByShipmentId(UUID shipmentId);
}