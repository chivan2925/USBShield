package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.agent.endpoint.PolicyCheckpoint;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FileMonitorCheckpointTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void sameRevisionCanLearnFlagAndRestoreWithoutChangingRuleDigest() throws Exception {
        var old = snapshot("");
        var off = snapshot(",\"fileMonitorContract\":1,\"fileMonitorEnabled\":false");
        assertThat(off.checkpoint()).isNotEqualTo(old.checkpoint());
        assertThat(off.checkpoint().digest()).isEqualTo(old.checkpoint().digest());
        var restored = json.readValue(json.writeValueAsBytes(off.checkpoint()), PolicyCheckpoint.class);
        assertThat(PolicySnapshot.restore("fixture", restored, 8).checkpoint()).isEqualTo(off.checkpoint());
        assertThat(json.readValue(json.writeValueAsBytes(old.checkpoint()), PolicyCheckpoint.class))
                .isEqualTo(old.checkpoint());
    }

    private PolicySnapshot snapshot(String extension) throws Exception {
        return PolicySnapshot.read("fixture", json.readValue(
                "{\"policyVersion\":8,\"whitelistedDevices\":[]" + extension + "}", PolicyResponse.class), 8);
    }
}
