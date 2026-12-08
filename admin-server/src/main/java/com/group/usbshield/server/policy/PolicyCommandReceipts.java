package com.group.usbshield.server.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import static org.springframework.http.HttpStatus.CONFLICT;

/** Used under the endpoint transaction lock, including for no-op commands. */
@Repository
@RequiredArgsConstructor
public class PolicyCommandReceipts {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    record Receipt(String digest, String response) {}
    record Command(UUID operationId, String action, long target, long revision, String reason) {
        String digest() {
            try {
                String canonical = action + "\n" + target + "\n" + revision + "\n" + reason;
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(canonical.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException("SHA-256 unavailable", unavailable);
            }
        }
    }

    Optional<Receipt> replay(long workspace, String endpoint, Command command) {
        return db.query("""
                SELECT command_digest, response FROM policy_command_receipts
                WHERE workspace_id=? AND endpoint_id=? AND operation_id=?
                """, (rs, row) -> new Receipt(rs.getString(1), rs.getString(2)),
                workspace, endpoint, command.operationId()).stream().findFirst().map(receipt -> {
            if (!receipt.digest().equals(command.digest())) {
                throw new ResponseStatusException(CONFLICT, "Operation ID was already used for a different command");
            }
            return receipt;
        });
    }

    EndpointPolicyService.EntryResponse response(Receipt receipt) {
        return response(receipt, EndpointPolicyService.EntryResponse.class);
    }

    <T> T response(Receipt receipt, Class<T> type) {
        try {
            return json.readValue(receipt.response(), type);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid stored policy response", invalid);
        }
    }

    void save(long workspace, String endpoint, Command command, Object response) {
        try {
            db.update("""
                    INSERT INTO policy_command_receipts
                        (workspace_id, endpoint_id, operation_id, command_digest, response)
                    VALUES (?, ?, ?, ?, CAST(? AS jsonb))
                    """, workspace, endpoint, command.operationId(), command.digest(),
                    response == null ? null : json.writeValueAsString(response));
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot persist policy response", invalid);
        }
    }
}
