package com.example.delivery_backend.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record SignupRequest(

    @NotBlank(message = "Name cannot be empty")
    @Size(max = 100, message = "Name cannot exceed 100 characters")
    String name,

    @NotBlank(message = "Email cannot be empty")
    @Email(message = "Email must be valid")
    @Pattern(regexp = SastraEmail.REGEX, message = SastraEmail.MESSAGE)
    String email,

    @NotBlank(message = "Password cannot be empty")
    @Size(min = 8, max = 72, message = "Password must be 8 to 72 characters")
    String password

) {}
