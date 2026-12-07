package com.group.usbshield.server.fileactivity;

import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.policy.UsbHashIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Set;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/admin/file-activity")
class AdminFileActivityController {
    private static final Set<String> DIRECTIONS = Set.of("HOST_TO_USB", "USB_TO_HOST", "READ", "EXEC", "ON_USB");
    private static final Set<String> STATES = Set.of("ACTIVE", "DONE", "INCOMPLETE", "INTERRUPTED", "UNKNOWN");
    private final AdminFileActivityQuery query;

    @GetMapping
    AdminFileActivityQuery.Page list(@AuthenticationPrincipal AdminIdentity admin,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
            @RequestParam(required = false) String endpointId, @RequestParam(required = false) String deviceHash,
            @RequestParam(required = false) String direction, @RequestParam(required = false) String state,
            @RequestParam(required = false) String q) {
        if (page < 0 || page > 100_000 || size < 1 || size > 100 || (q != null && q.length() > 200)
                || (from != null && to != null && from.isAfter(to))
                || (endpointId != null && endpointId.length() > 100)
                || (deviceHash != null && !UsbHashIdentity.valid(deviceHash))
                || (direction != null && !DIRECTIONS.contains(direction)) || (state != null && !STATES.contains(state))) {
            throw new ResponseStatusException(BAD_REQUEST, "Invalid file activity filters");
        }
        return query.list(admin.workspaceId(), new AdminFileActivityQuery.Filter(page, size, from, to, endpointId, deviceHash,
                direction, state, q));
    }

    @GetMapping("/{id}")
    AdminFileActivityQuery.Detail detail(@AuthenticationPrincipal AdminIdentity admin, @PathVariable long id) {
        return query.detail(admin.workspaceId(), id);
    }
}
