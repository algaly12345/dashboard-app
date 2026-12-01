package com.realestate.admin.service;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Runs the smart-match cycle every 10 minutes (first run one minute after startup). */
@Configuration
@EnableScheduling
public class VaultMatchScheduler {

    private final VaultMatchService matches;

    public VaultMatchScheduler(VaultMatchService matches) {
        this.matches = matches;
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 600_000)
    public void tick() {
        matches.runCycle();
    }
}
