package com.group.usbshield.server.fileactivity;

import com.group.usbshield.server.agentapi.AgentIdentity;
import com.group.usbshield.server.auth.AdminIdentity;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import java.time.OffsetDateTime;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "usbshield.file-activity.enabled", havingValue = "true")
class FileActivityEndpoints {
    private final FileActivityService activity;

    @GetMapping("/api/agent/file-activity/checkpoint")
    Map<String, Long> checkpoint(@AuthenticationPrincipal AgentIdentity agent) {
        return Map.of("sequence", activity.checkpoint(agent));
    }

    @PostMapping("/api/agent/file-activity")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void accept(@AuthenticationPrincipal AgentIdentity agent, @RequestHeader("X-File-Activity-Sequence") long sequence,
                @Valid @RequestBody FileActivityEvent event) {
        activity.accept(agent, sequence, event);
    }

    @GetMapping("/api/admin/file-activity")
    FileActivityService.Page list(@AuthenticationPrincipal AdminIdentity admin,
                                  @RequestParam(required = false) String endpointId,
                                  @RequestParam(required = false) String usbHash,
                                  @RequestParam(required = false) Long uid,
                                  @RequestParam(required = false) FileActivityEvent.Direction direction,
                                  @RequestParam(required = false) FileActivityEvent.Result result,
                                  @RequestParam(required = false) String q,
                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime before,
                                  @RequestParam(defaultValue = "0") int page,
                                  @RequestParam(defaultValue = "20") int size) {
        return activity.page(admin.workspaceId(), new FileActivityService.Filter(endpointId, usbHash, uid, direction,
                result, from, before, q), page, size);
    }

    @PostMapping("/api/agent/file-monitor-state")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reportState(@AuthenticationPrincipal AgentIdentity agent, @Valid @RequestBody FileMonitorState state) {
        activity.reportState(agent, state);
    }

    @GetMapping("/api/admin/file-monitor-state")
    FileActivityService.MonitorView state(@AuthenticationPrincipal AdminIdentity admin, @RequestParam String endpointId) {
        return activity.state(admin.workspaceId(), endpointId);
    }
}
