package com.lycurg.metavisionfor1c;

import java.util.Locale;

public enum EngineType {
    JAVA,
    RUST;

    public static EngineType fromString(String value) {
        if (value == null || value.isBlank()) {
            return JAVA;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "java" -> JAVA;
            case "rust" -> RUST;
            default -> throw new IllegalArgumentException("Unknown analysis engine: " + value);
        };
    }

    public String cliName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
