package com.yavuzzselimm.taskforge.retention;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Bitmiş işleri ve uzun süredir sesi çıkmayan worker kayıtlarını siler.
 * Birden fazla process aynı anda çalıştırabilir: SKIP LOCKED sayesinde
 * birbirlerinin satırlarına dokunmazlar, silinmiş satırı tekrar silmek de zararsız.
 */
@Component
@ConditionalOnProperty(prefix = "taskforge.retention", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class RetentionTask implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RetentionTask.class);

    private final RetentionRepository repository;
    private final Duration interval;
    private final Duration finishedRetention;
    private final Duration deadRetention;
    private final Duration workerRetention;
    private final int batchSize;
    private final Counter deletedJobs;
    private final Counter deletedWorkers;

    private volatile boolean running;
    private ScheduledExecutorService scheduler;

    public RetentionTask(RetentionRepository repository,
                         MeterRegistry meterRegistry,
                         @Value("${taskforge.retention.interval:1h}") Duration interval,
                         @Value("${taskforge.retention.finished-jobs:7d}") Duration finishedRetention,
                         @Value("${taskforge.retention.dead-jobs:30d}") Duration deadRetention,
                         @Value("${taskforge.retention.workers:1d}") Duration workerRetention,
                         @Value("${taskforge.retention.batch-size:1000}") int batchSize) {
        if (deadRetention.compareTo(finishedRetention) < 0) {
            throw new IllegalStateException("taskforge.retention.dead-jobs must not be shorter than finished-jobs");
        }
        this.repository = repository;
        this.interval = interval;
        this.finishedRetention = finishedRetention;
        this.deadRetention = deadRetention;
        this.workerRetention = workerRetention;
        this.batchSize = batchSize;
        this.deletedJobs = Counter.builder("retention.deleted").tag("table", "jobs").register(meterRegistry);
        this.deletedWorkers = Counter.builder("retention.deleted").tag("table", "workers").register(meterRegistry);
    }

    @Override
    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("retention").factory());
        long ms = interval.toMillis();
        scheduler.scheduleWithFixedDelay(this::purgeSafely, ms, ms, TimeUnit.MILLISECONDS);
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        scheduler.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void purgeSafely() {
        try {
            purge();
        } catch (RuntimeException e) {
            log.error("Retention run failed, will retry in {}", interval, e);
        }
    }

    void purge() {
        // Küçük parçalar halinde siliyoruz; tek dev DELETE uzun süre kilit tutar ve WAL'ı şişirir.
        int total = 0;
        int deleted;
        do {
            deleted = repository.deleteFinishedJobs(finishedRetention, deadRetention, batchSize);
            total += deleted;
            deletedJobs.increment(deleted);
        } while (deleted == batchSize && running);

        int workers = repository.deleteSilentWorkers(workerRetention);
        deletedWorkers.increment(workers);

        if (total > 0 || workers > 0) {
            log.info("Retention removed {} finished jobs and {} stale workers", total, workers);
        }
    }
}
