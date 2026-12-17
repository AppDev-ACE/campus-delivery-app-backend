package com.example.delivery_backend.college;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

public record Coordinates(
        @NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal lat,
        @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal lng) {

    public double metersTo(Location location) {
        double latitude = Math.toRadians(lat.doubleValue());
        double otherLatitude = Math.toRadians(location.lat().doubleValue());
        double sinLat = Math.sin((latitude - otherLatitude) / 2);
        double sinLng = Math.sin(Math.toRadians(lng.doubleValue() - location.lng().doubleValue()) / 2);
        double a = sinLat * sinLat + Math.cos(latitude) * Math.cos(otherLatitude) * sinLng * sinLng;
        return 12_742_000 * Math.asin(Math.sqrt(Math.min(1, a)));
    }
}
