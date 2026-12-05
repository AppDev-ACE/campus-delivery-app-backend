package com.example.delivery_backend.service;

import com.example.delivery_backend.dto.LoginRequest;
import com.example.delivery_backend.dto.SastraEmail;
import com.example.delivery_backend.dto.SignupRequest;
import com.example.delivery_backend.entity.User;
import com.example.delivery_backend.exception.AuthException;
import com.example.delivery_backend.repository.UserRepository;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private final UserRepository repository;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    public AuthService(UserRepository repository) {
        this.repository = repository;
    }

    public User signup(SignupRequest request) {
        String email = requireSastraEmail(request.email());

        if (repository.existsByEmail(email)) {
            throw new AuthException(HttpStatus.CONFLICT, "An account with this email already exists");
        }

        User user = new User();
        user.setName(request.name().trim());
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        return repository.save(user);
    }

    public User login(LoginRequest request) {
        String email = requireSastraEmail(request.email());

        return repository.findByEmail(email)
                .filter(user -> passwordEncoder.matches(request.password(), user.getPasswordHash()))
                .orElseThrow(() -> new AuthException(HttpStatus.UNAUTHORIZED, "Invalid email or password"));
    }

    // Defense in depth: the DTOs already validate the domain, but the service must not rely on callers.
    private String requireSastraEmail(String rawEmail) {
        String email = SastraEmail.normalize(rawEmail);
        if (!email.matches(SastraEmail.REGEX)) {
            throw new AuthException(HttpStatus.FORBIDDEN, SastraEmail.MESSAGE);
        }
        return email;
    }
}
