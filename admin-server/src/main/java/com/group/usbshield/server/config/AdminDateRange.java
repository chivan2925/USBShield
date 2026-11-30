package com.group.usbshield.server.config;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

public final class AdminDateRange {
    private AdminDateRange() {}

    public static void validate(Instant from, Instant before) {
        if (from != null && before != null && !from.isBefore(before)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid date range");
        }
    }
}
