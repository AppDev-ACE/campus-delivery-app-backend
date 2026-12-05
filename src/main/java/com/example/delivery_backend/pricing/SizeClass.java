package com.example.delivery_backend.pricing;

import java.util.Arrays;
import java.util.List;

public enum SizeClass {
    SMALL, MEDIUM, BULKY;

    public static final List<String> NAMES = Arrays.stream(values()).map(Enum::name).toList();
}
