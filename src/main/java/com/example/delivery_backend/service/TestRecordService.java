package com.example.delivery_backend.service;

import com.example.delivery_backend.entity.TestRecord;
import com.example.delivery_backend.repository.TestRecordRepository;

import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class TestRecordService {

    private final TestRecordRepository repository;

    public TestRecordService(TestRecordRepository repository) {
        this.repository = repository;
    }

    // Create a record
    public TestRecord createRecord(TestRecord record) {
        return repository.save(record);
    }

    // Retrieve all records
    public List<TestRecord> getAllRecords() {
        return repository.findAll();
    }
}