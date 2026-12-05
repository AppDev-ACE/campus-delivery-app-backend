package com.example.delivery_backend.controller;

import com.example.delivery_backend.dto.AuthResponse;
import com.example.delivery_backend.dto.LoginRequest;
import com.example.delivery_backend.dto.SignupRequest;
import com.example.delivery_backend.entity.User;
import com.example.delivery_backend.service.AuthService;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService service;

    public AuthController(AuthService service) {
        this.service = service;
    }

    @PostMapping("/signup")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthResponse signup(@Valid @RequestBody SignupRequest request) {
        return toResponse(service.signup(request), "Signup successful");
    }

    @PostMapping("/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest request) {
        return toResponse(service.login(request), "Login successful");
    }

    private AuthResponse toResponse(User user, String message) {
        return new AuthResponse(user.getId(), user.getName(), user.getEmail(), message);
    }
}
