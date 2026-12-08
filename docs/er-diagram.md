# TaskForge data model

The schema is owned by Flyway (`src/main/resources/db/migration`, V1–V4); Hibernate only validates it.
GitHub renders the Mermaid blocks below.

## Entity relationships

```mermaid
erDiagram
    JOBS ||--o{ JOB_ATTEMPTS : "has attempts"
    WORKERS |o--o{ JOB_ATTEMPTS : "executed (worker_id)"
    WORKERS |o--o{ JOBS : "currently holds (locked_by)"

    JOBS {
        uuid id PK
        varchar job_type
        jsonb payload
        varchar status "READY, RUNNING, RETRY_WAIT, COMPLETED, DEAD, CANCELLED"
        smallint priority
        timestamptz scheduled_at "what the client asked for, never changes"
        int attempt_count
        int max_attempts
        timestamptz available_at "when the job may be claimed next"
        varchar locked_by "logical ref to WORKERS.worker_id"
        timestamptz lease_until
        timestamptz heartbeat_at
        varchar idempotency_key UK
        timestamptz created_at
        timestamptz updated_at
        text last_error
    }

    JOB_ATTEMPTS {
        bigint id PK
        uuid job_id FK "ON DELETE CASCADE"
        int attempt_no
        varchar worker_id "logical ref to WORKERS.worker_id"
        timestamptz started_at
        timestamptz finished_at
        varchar outcome "SUCCESS, TRANSIENT_FAILURE, PERMANENT_FAILURE, LEASE_EXPIRED"
        text error_summary
    }

    WORKERS {
        varchar worker_id PK
        varchar status "RUNNING, STOPPED"
        int capacity
        timestamptz started_at
        timestamptz last_heartbeat_at
    }
```

## Job state machine

```mermaid
stateDiagram-v2
    [*] --> READY : submitted
    READY --> RUNNING : claim when available_at has passed
    RETRY_WAIT --> RUNNING : claim after backoff
    RUNNING --> COMPLETED : handler succeeded
    RUNNING --> RETRY_WAIT : transient failure, attempts left
    RUNNING --> DEAD : permanent failure or no attempts left
    RUNNING --> RETRY_WAIT : lease expired, attempts left
    RUNNING --> DEAD : lease expired, no attempts left
    READY --> CANCELLED : cancel
    RETRY_WAIT --> CANCELLED : cancel
    COMPLETED --> [*] : retention (7 days)
    CANCELLED --> [*] : retention (7 days)
    DEAD --> [*] : retention (30 days)
```

`DEAD` is the dead letter queue: those jobs stay queryable (`GET /api/v1/jobs?status=DEAD`) together
with their attempt history until retention removes them.

## Notes

- Idempotency is a `UNIQUE (idempotency_key)` constraint on `jobs`; there is no separate table.
- `locked_by` and `job_attempts.worker_id` are logical references, not foreign keys, so a job's
  history survives when retention removes a worker row.
- Deleting a job deletes its attempts (`ON DELETE CASCADE`).
- `UNIQUE (job_id, attempt_no)` prevents duplicate attempt rows.
- CHECK constraints: allowed status values, `attempt_count >= 0`, `max_attempts > 0`, a `RUNNING`
  job must have `locked_by` and `lease_until`, an attempt is finished exactly when it has an outcome.
- Partial indexes, each covering only the rows one query needs:
  - `idx_jobs_claimable (priority DESC, available_at) WHERE status IN ('READY','RETRY_WAIT')` for claiming
  - `idx_jobs_running_lease (lease_until) WHERE status = 'RUNNING'` for lease recovery
  - `idx_jobs_finished (updated_at) WHERE status IN ('COMPLETED','DEAD','CANCELLED')` for retention
