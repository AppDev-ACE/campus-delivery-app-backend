package com.example.delivery_backend.pricing;

import java.util.Arrays;
import java.util.List;

public enum Category {
    FOOD, PARCEL, ESSENTIALS, OTHER;

    public static final List<String> NAMES = Arrays.stream(values()).map(Enum::name).toList();

    /** FOOD and ESSENTIALS are bought by the agent: they need an item estimate, a hold and a bill at pickup. */
    public boolean hasItemCost() {
        return this == FOOD || this == ESSENTIALS;
    }
}
