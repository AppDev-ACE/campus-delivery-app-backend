package com.example.delivery_backend.me;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UserRowTest {

    private static String registerNo(String email) {
        return new UserRow(null, null, null, email, null, false, null, null, null, null, null, null, 0, null, null)
                .registerNo();
    }

    @Test
    void registerNumberComesFromTheCollegeEmail() {
        assertEquals("127000001", registerNo("127000001@sastra.ac.in"));
    }

    @Test
    void otherAddressesHaveNoRegisterNumber() {
        assertNull(registerNo("asha@sastra.ac.in"));
        assertNull(registerNo("deleted-01938000-0000-7000-8000-000000000001@deleted.invalid"));
        assertNull(registerNo(null));
    }
}
