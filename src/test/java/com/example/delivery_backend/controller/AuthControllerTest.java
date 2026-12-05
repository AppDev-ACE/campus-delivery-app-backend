package com.example.delivery_backend.controller;

import com.example.delivery_backend.entity.User;
import com.example.delivery_backend.repository.UserRepository;
import com.example.delivery_backend.service.AuthService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AuthController.class)
@Import(AuthService.class)
class AuthControllerTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private UserRepository repository;

    private static String signupBody(String email) {
        return """
            {"name":"Test Student","email":"%s","password":"secret123"}
            """.formatted(email);
    }

    private static String loginBody(String email, String password) {
        return """
            {"email":"%s","password":"%s"}
            """.formatted(email, password);
    }

    private User existingUser(String email, String rawPassword) {
        User user = new User();
        user.setId(UUID.randomUUID());
        user.setName("Test Student");
        user.setEmail(email);
        user.setPasswordHash(new BCryptPasswordEncoder().encode(rawPassword));
        return user;
    }

    @Test
    void signupWithSastraEmailSucceedsAndStoresLowercaseEmailAndHashedPassword() throws Exception {
        when(repository.existsByEmail("123@sastra.ac.in")).thenReturn(false);
        when(repository.save(any(User.class))).thenAnswer(inv -> {
            User u = inv.getArgument(0);
            u.setId(UUID.randomUUID());
            return u;
        });

        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody("123@SASTRA.ac.in")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value("123@sastra.ac.in"))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.passwordHash").doesNotExist());

        verify(repository).save(org.mockito.ArgumentMatchers.argThat(u ->
                u.getPasswordHash().startsWith("$2") && !u.getPasswordHash().equals("secret123")));
    }

    @Test
    void signupWithGmailIsRejected() throws Exception {
        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody("someone@gmail.com")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.validationErrors.email")
                        .value("Only @sastra.ac.in email addresses are allowed"));

        verify(repository, never()).save(any());
    }

    @Test
    void lookalikeDomainsAreRejected() throws Exception {
        for (String email : new String[] {
                "a@sastra.ac.in.evil.com", "a@evilsastra.ac.in", "a@sub.sastra.ac.in", "a@sastra.ac.in@gmail.com"}) {
            mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                            .content(signupBody(email)))
                    .andExpect(status().isBadRequest());
        }
        verify(repository, never()).save(any());
    }

    @Test
    void signupWithExistingEmailReturnsConflict() throws Exception {
        when(repository.existsByEmail("123@sastra.ac.in")).thenReturn(true);

        mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(signupBody("123@sastra.ac.in")))
                .andExpect(status().isConflict());
    }

    @Test
    void loginWithCorrectPasswordSucceeds() throws Exception {
        when(repository.findByEmail("123@sastra.ac.in"))
                .thenReturn(Optional.of(existingUser("123@sastra.ac.in", "secret123")));

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("123@sastra.ac.in", "secret123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Login successful"));
    }

    @Test
    void loginWithWrongPasswordIsUnauthorized() throws Exception {
        when(repository.findByEmail("123@sastra.ac.in"))
                .thenReturn(Optional.of(existingUser("123@sastra.ac.in", "secret123")));

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("123@sastra.ac.in", "wrongpass")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginWithUnknownEmailIsUnauthorized() throws Exception {
        when(repository.findByEmail(anyString())).thenReturn(Optional.empty());

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("nobody@sastra.ac.in", "secret123")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginWithGmailIsRejected() throws Exception {
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("someone@gmail.com", "secret123")))
                .andExpect(status().isBadRequest());

        verify(repository, never()).findByEmail(anyString());
    }
}
