package com.peergrab.web.config;

import com.peergrab.core.integration.storage.LocalFileStorageAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
public class FileOrphanSweep {
    private static final Logger log = LoggerFactory.getLogger(FileOrphanSweep.class);
    private final LocalFileStorageAdapter storage;

    public FileOrphanSweep(LocalFileStorageAdapter storage) {
        this.storage = storage;
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000, scheduler = "fileMaintenanceScheduler")
    public void sweep() {
        int removed = storage.sweepOrphans(Instant.now().minus(Duration.ofDays(1)), 250);
        if (removed > 0) log.info("已清理无元数据及业务引用的上传文件 count={}", removed);
    }
}
