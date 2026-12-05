package com.example.delivery_backend.me;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository("appUserRepository")
public class UserRepository {

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserRow> byFirebaseUid(String uid) {
        return jdbc.sql("SELECT * FROM app_user WHERE firebase_uid = :uid").param("uid", uid)
                .query(UserRow.MAPPER).optional();
    }

    public Optional<UserRow> byId(UUID id) {
        return jdbc.sql("SELECT * FROM app_user WHERE id = :id").param("id", id).query(UserRow.MAPPER).optional();
    }

    public Optional<UserRow> byEmail(String email) {
        return jdbc.sql("SELECT * FROM app_user WHERE email = :email").param("email", email)
                .query(UserRow.MAPPER).optional();
    }
}
