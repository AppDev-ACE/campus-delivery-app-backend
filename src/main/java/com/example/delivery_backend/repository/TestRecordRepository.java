package com.example.delivery_backend.repository;

import com.example.delivery_backend.entity.TestRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface TestRecordRepository
        extends JpaRepository<TestRecord, UUID> {

}