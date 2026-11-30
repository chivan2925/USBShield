package com.group.usbshield.server.fileactivity;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@RequiredArgsConstructor
class FileActivityRetention {
    private final FileActivityStore store;
    private final FileActivityService activity;

    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    public void prune() {
        var cutoff = FileActivityService.cutoff();
        store.removeExpiredStates(cutoff);
        for (long workspaceId : store.workspacesWithExpiredEvents(cutoff)) {
            activity.pruneWorkspace(workspaceId, cutoff);
        }
    }
}
