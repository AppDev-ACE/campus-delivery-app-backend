package com.example.delivery_backend.dto;

import java.time.Instant;
import java.util.UUID;

public record TestRecordResponse(
    UUID id,
    String name,
    String description,
    Instant createdAt,
    Instant updatedAt
) {}