package com.yavuzzselimm.taskforge.retention;

import com.yavuzzselimm.taskforge.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "taskforge.worker.enabled=false")
@Import(TestcontainersConfiguration.class)
class RetentionTaskTest {

    @Autowired
    private RetentionTask retentionTask;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void cleanDatabase() {
        jdbc.sql("DELETE FROM jobs").update();
        jdbc.sql("DELETE FROM workers").update();
    }

    @Test
    void finishedJobs_areDeletedAfterTheirRetention() {
        UUID oldCompleted = job("COMPLETED", 8);
        UUID oldCancelled = job("CANCELLED", 8);
        UUID freshCompleted = job("COMPLETED", 1);
        UUID deadInDlq = job("DEAD", 8);
        UUID oldDead = job("DEAD", 31);
        UUID oldReady = job("READY", 60);
        UUID oldRetryWait = job("RETRY_WAIT", 60);

        retentionTask.purge();

        assertThat(exists(oldCompleted)).isFalse();
        assertThat(exists(oldCancelled)).isFalse();
        assertThat(exists(oldDead)).isFalse();
        // süresi dolmamış veya henüz bitmemiş işlere dokunulmaz
        assertThat(exists(freshCompleted)).isTrue();
        assertThat(exists(deadInDlq)).isTrue();
        assertThat(exists(oldReady)).isTrue();
        assertThat(exists(oldRetryWait)).isTrue();
    }

    @Test
    void deletingJob_removesItsAttemptHistory() {
        UUID id = job("COMPLETED", 8);
        jdbc.sql("""
                        INSERT INTO job_attempts (job_id, attempt_no, worker_id, finished_at, outcome)
                        VALUES (:id, 1, 'w-1', now(), 'SUCCESS')
                        """)
                .param("id", id)
                .update();

        retentionTask.purge();

        assertThat(jdbc.sql("SELECT count(*) FROM job_attempts WHERE job_id = :id")
                .param("id", id).query(Long.class).single()).isZero();
    }

    @Test
    void silentWorkers_areDeletedButLiveOnesStay() {
        worker("killed-worker", "RUNNING", 25);
        worker("stopped-worker", "STOPPED", 30);
        worker("live-worker", "RUNNING", 0);

        retentionTask.purge();

        assertThat(jdbc.sql("SELECT worker_id FROM workers").query(String.class).list())
                .containsExactly("live-worker");
    }

    @Test
    void deletedRows_areCounted() {
        double before = deletedCount("jobs");
        job("COMPLETED", 8);
        job("COMPLETED", 9);

        retentionTask.purge();

        assertThat(deletedCount("jobs") - before).isEqualTo(2.0);
    }

    private UUID job(String status, int daysAgo) {
        return jdbc.sql("""
                        INSERT INTO jobs (job_type, payload, status, updated_at)
                        VALUES ('SEND_ORDER_EMAIL', '{}'::jsonb, :status, now() - make_interval(days => :days))
                        RETURNING id
                        """)
                .param("status", status)
                .param("days", daysAgo)
                .query(UUID.class)
                .single();
    }

    private void worker(String id, String status, int hoursAgo) {
        jdbc.sql("""
                        INSERT INTO workers (worker_id, status, capacity, last_heartbeat_at)
                        VALUES (:id, :status, 4, now() - make_interval(hours => :hours))
                        """)
                .param("id", id)
                .param("status", status)
                .param("hours", hoursAgo)
                .update();
    }

    private boolean exists(UUID id) {
        return jdbc.sql("SELECT count(*) FROM jobs WHERE id = :id")
                .param("id", id).query(Long.class).single() == 1;
    }

    private double deletedCount(String table) {
        return meterRegistry.get("retention.deleted").tag("table", table).counter().count();
    }
}
