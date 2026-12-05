package com.example.delivery_backend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record LoginRequest(

    @NotBlank(message = "Email cannot be empty")
    @Pattern(regexp = SastraEmail.REGEX, message = SastraEmail.MESSAGE)
    String email,

    @NotBlank(message = "Password cannot be empty")
    String password

) {}
