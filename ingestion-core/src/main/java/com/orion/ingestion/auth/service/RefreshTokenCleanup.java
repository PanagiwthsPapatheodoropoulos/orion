package com.orion.ingestion.auth.service;

import com.orion.ingestion.auth.repository.RefreshTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Service
@RequiredArgsConstructor
public class RefreshTokenCleanup {
    private final RefreshTokenRepository repository;

    @Scheduled(cron = "${orion.jwt.cleanup-cron:0 15 * * * *}")
    @Transactional
    public void purgeExpired() {
        repository.deleteExpired(Instant.now());
    }
}
