package com.example.delivery_backend.controller;

import com.example.delivery_backend.dto.CreateTestRecordRequest;
import com.example.delivery_backend.dto.TestRecordResponse;
import com.example.delivery_backend.entity.TestRecord;
import com.example.delivery_backend.service.TestRecordService;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

import com.example.delivery_backend.exception.ResourceNotFoundException;

@RestController
@RequestMapping("/api/records")
public class TestRecordController {

    private final TestRecordService service;

    public TestRecordController(TestRecordService service) {
        this.service = service;
    }

    // CREATE a record
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TestRecordResponse createRecord(
            @Valid @RequestBody CreateTestRecordRequest request) {

        TestRecord record = new TestRecord();
        record.setName(request.name());
        record.setDescription(request.description());

        TestRecord savedRecord = service.createRecord(record);

        return new TestRecordResponse(
                savedRecord.getId(),
                savedRecord.getName(),
                savedRecord.getDescription(),
                savedRecord.getCreatedAt(),
                savedRecord.getUpdatedAt()
        );
    }

    // GET all records
    @GetMapping
    public List<TestRecordResponse> getAllRecords() {

        return service.getAllRecords()
                .stream()
                .map(record -> new TestRecordResponse(
                        record.getId(),
                        record.getName(),
                        record.getDescription(),
                        record.getCreatedAt(),
                        record.getUpdatedAt()
                ))
                .toList();
    }
}