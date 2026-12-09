package com.khaderbasha.gateway.shipment;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

public record SubmitShipmentRequest(
        @NotBlank @Size(max = 64) String reference,
        @NotBlank @Size(max = 64) String origin,
        @NotBlank @Size(max = 64) String destination,
        @NotNull @DecimalMin("0.001") @DecimalMax("1000000") @Digits(integer = 9, fraction = 3)
        BigDecimal weightKg) {
}