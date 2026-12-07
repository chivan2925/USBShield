package com.group.usbshield.server.agentapi;

import com.group.usbshield.server.agentapi.dto.AgentEnrollmentRequest;
import com.group.usbshield.server.agentapi.dto.AgentEnrollmentResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.InetAddress;
import java.net.UnknownHostException;

@RestController
@RequestMapping("/api/agent/enroll")
@RequiredArgsConstructor
public class AgentEnrollmentController {
    private final EnrollmentService enrollment;

    @PostMapping
    public ResponseEntity<AgentEnrollmentResponse> enroll(@Valid @RequestBody AgentEnrollmentRequest request,
                                                         HttpServletRequest connection) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(enrollment.claim(request, source(connection)));
    }

    static String source(HttpServletRequest connection) {
        String peer = connection.getRemoteAddr();
        String forwarded = connection.getHeader("X-Real-IP");
        if (forwarded == null || !forwarded.matches("[0-9A-Fa-f:.]{1,45}")
                || (forwarded.indexOf('.') < 0 && forwarded.indexOf(':') < 0)) return peer;
        try {
            if (InetAddress.getByName(peer).isLoopbackAddress()) {
                return InetAddress.getByName(forwarded).getHostAddress();
            }
        } catch (UnknownHostException invalidAddress) {
            return peer;
        }
        return peer;
    }
}
