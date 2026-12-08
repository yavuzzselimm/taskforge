package com.yavuzzselimm.taskforge.retention;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;

@Repository
public class RetentionRepository {

    private final JdbcClient jdbc;

    public RetentionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // job_attempts satırları ON DELETE CASCADE ile birlikte gider.
    public int deleteFinishedJobs(Duration finishedRetention, Duration deadRetention, int limit) {
        return jdbc.sql("""
                        DELETE FROM jobs
                        WHERE id IN (
                            SELECT id FROM jobs
                            WHERE status IN ('COMPLETED', 'DEAD', 'CANCELLED')
                              AND updated_at < now() - make_interval(secs => :finishedSecs)
                              AND (status <> 'DEAD' OR updated_at < now() - make_interval(secs => :deadSecs))
                            ORDER BY updated_at
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        """)
                .param("finishedSecs", finishedRetention.toSeconds())
                .param("deadSecs", deadRetention.toSeconds())
                .param("limit", limit)
                .update();
    }

    // Canlı worker her heartbeat'te last_heartbeat_at'i yeniler; buraya yalnızca
    // durmuş veya kill edilmiş worker'lar düşer.
    public int deleteSilentWorkers(Duration workerRetention) {
        return jdbc.sql("""
                        DELETE FROM workers
                        WHERE last_heartbeat_at < now() - make_interval(secs => :secs)
                        """)
                .param("secs", workerRetention.toSeconds())
                .update();
    }
}
