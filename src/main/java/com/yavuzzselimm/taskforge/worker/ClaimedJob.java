package com.yavuzzselimm.taskforge.worker;

import java.time.Duration;
import java.util.UUID;

/** Worker'ın sahiplendiği işi çalıştırmak için gereken bilgiler. */
public record ClaimedJob(
        UUID id,
        String jobType,
        String payload,
        int attempt,
        int maxAttempts,
        Duration queueWait
) {
}