package com.khaderbasha.gateway.shipment;

import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/shipments")
public class ShipmentController {

    private final ShipmentService shipments;

    public ShipmentController(ShipmentService shipments) {
        this.shipments = shipments;
    }

    /**
     * 200 for both ACCEPTED and FAILED: the gateway completed its work and the response carries
     * the local outcome. A non-2xx would mean the gateway itself could not decide, which is a
     * different condition. Callers must inspect {@code status}.
     */
    @PostMapping("/submit")
    public ShipmentResponse submit(@RequestHeader("Idempotency-Key") String idempotencyKey,
                                   @Valid @RequestBody SubmitShipmentRequest request) {
        return shipments.submit(request, idempotencyKey);
    }

    @PostMapping("/{id}/replay")
    public ShipmentResponse replay(@PathVariable UUID id) {
        return shipments.replay(id);
    }

    @GetMapping("/{id}")
    public ShipmentResponse get(@PathVariable UUID id) {
        return shipments.get(id);
    }
}