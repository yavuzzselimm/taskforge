# TaskForge

A background job processing platform built on Java 21, Spring Boot 4 and PostgreSQL. The API accepts
jobs and answers `202 Accepted` right away; worker processes claim them from a PostgreSQL-backed queue
and run them. Jobs survive restarts, are shared safely between many workers, are retried with backoff,
and end up in a dead letter queue when they keep failing. A worker that crashes in the middle of a job
does not lose it.

I built it as a learning project: instead of using a ready-made library, the queue core (claiming,
leases, retries, recovery) is written by hand so every decision can be explained and measured. The
decisions are recorded in [ADRs](docs/adr), and the claims below are backed by tests, a recorded crash
demo and a load test.

![Grafana dashboard during a load test](docs/screenshots/grafana-dashboard.jpg)

## Features

- **Durable queue in PostgreSQL**: jobs are rows; no extra broker to run.
- **Safe concurrent claiming**: `FOR UPDATE SKIP LOCKED`; tests run 8 competing claimers over 200
  jobs and several workers side by side, and no job is claimed twice. Live, three worker containers
  shared 300 jobs 96/102/102.
- **Leases and heartbeats**: a worker that dies loses its jobs after the lease expires, and recovery
  gives them to another worker.
- **Late-writer protection**: result writes are conditional on owner and attempt number, so a worker
  whose lease already expired cannot overwrite the newer result.
- **Retries** with exponential backoff and jitter, permanent vs transient failures, `DEAD` as the DLQ.
- **Idempotent submission** (`Idempotency-Key` header) and idempotent handlers for at-least-once
  execution.
- **Scheduling, priorities, cancel, attempt history, filtered listing.**
- **Separate API and worker containers**, scale workers with one command, graceful shutdown on SIGTERM.
- **Metrics** in Prometheus format and a provisioned Grafana dashboard.
- **API key protection**, **retention** of finished jobs, **load test** with a written report.

## Architecture

```mermaid
flowchart LR
    client([Client]) -- "POST /api/v1/jobs<br/>X-API-Key" --> api[API container<br/>Spring MVC]
    api -- "INSERT job<br/>(READY)" --> db[(PostgreSQL<br/>jobs, job_attempts, workers)]
    subgraph workers [Worker containers, scale 1..N]
        w1[Worker 1<br/>poller + thread pool]
        w2[Worker 2<br/>poller + thread pool]
    end
    w1 -- "claim / heartbeat / result" --> db
    w2 -- "claim / heartbeat / result" --> db
    prom[Prometheus] -- "scrape /actuator/prometheus" --> api
    prom -- "DNS discovery" --> workers
    grafana[Grafana] --> prom
```

The API and the workers are the same Spring Boot application started with different profiles:
`api` (web endpoints, no worker) and `worker` (no public API, actuator only). PostgreSQL is the only
shared state.

### How a job is processed

1. `POST /api/v1/jobs` validates the request, stores the job as `READY` and returns `202` with a
   `Location` header.
2. Each worker has one poller thread and a fixed thread pool. The poller claims a job only when a thread
   is free ([ADR-0003](docs/adr/0003-capacity-aware-claiming.md)), using a single statement in a short
   transaction ([ADR-0002](docs/adr/0002-atomic-claim-with-skip-locked.md)):

   ```sql
   UPDATE jobs SET status = 'RUNNING', locked_by = :worker, lease_until = now() + :lease,
                   attempt_count = attempt_count + 1, ...
   WHERE id = (SELECT id FROM jobs
               WHERE status IN ('READY', 'RETRY_WAIT') AND available_at <= now()
               ORDER BY priority DESC, available_at
               LIMIT 1
               FOR UPDATE SKIP LOCKED)
   RETURNING ...
   ```

3. The handler runs **outside** any database transaction, so no row lock or connection is held while
   it works. While it runs, the worker's heartbeat keeps extending the lease of every job it holds.
4. The result is written only if the worker still owns that attempt
   (`WHERE id = ? AND status = 'RUNNING' AND locked_by = ? AND attempt_count = ?`). If the update
   matches no row, the result is dropped and counted as a stale write.
5. On failure the job goes to `RETRY_WAIT` with
   `delay = min(max, base * 2^(attempt-1)) + jitter`, or to `DEAD` when the error is permanent or no
   attempts are left ([ADR-0004](docs/adr/0004-retry-semantics.md)).
6. Lease recovery runs in every worker and returns jobs whose lease expired
   ([ADR-0005](docs/adr/0005-lease-heartbeat-recovery.md)).

```mermaid
stateDiagram-v2
    [*] --> READY
    READY --> RUNNING : claim
    RETRY_WAIT --> RUNNING : claim after backoff
    RUNNING --> COMPLETED : success
    RUNNING --> RETRY_WAIT : failure or lease expired, attempts left
    RUNNING --> DEAD : permanent failure or no attempts left
    READY --> CANCELLED : cancel
    RETRY_WAIT --> CANCELLED : cancel
```

The full data model and state machine are in [docs/er-diagram.md](docs/er-diagram.md).

### Delivery guarantee

Execution is **at-least-once**. A worker can finish the side effect and crash before it records the
result; the job then runs again. Handlers are therefore written to be idempotent: the email handler
sends `order-email-<jobId>` as the idempotency key to the (fake) provider, so a second attempt does not
send a second email. The key deliberately does not contain the attempt number
([ADR-0006](docs/adr/0006-at-least-once-and-idempotent-handlers.md)).

## Quick start

Requirements: Docker with Compose. JDK 21 or newer is only needed to run the tests or the app outside
Docker.

```bash
git clone https://github.com/yavuzzselimm/taskforge.git
cd taskforge
cp .env.example .env
# put a random key into .env, for example: openssl rand -hex 24
docker compose up -d --build
```

This starts PostgreSQL, the API, two workers, Prometheus and Grafana:

| Service | URL |
|---|---|
| API | http://localhost:8080 |
| Prometheus | http://localhost:9090 |
| Grafana (anonymous viewer) | http://localhost:3000 |
| PostgreSQL | localhost:5433 (`taskforge` / `taskforge`, local only) |

Change the number of workers while jobs are running:

```bash
docker compose up -d --scale worker=4
```

Run the tests (Testcontainers starts its own PostgreSQL, Docker must be running):

```bash
./mvnw test
```

To run the application from the IDE or with `./mvnw spring-boot:run`, start only the database with
`docker compose up -d postgres` and set `TASKFORGE_SECURITY_API_KEY` (at least 16 characters).

## API

Every endpoint except `/actuator/health` needs the `X-API-Key` header. Errors use
[RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem details.

```bash
export TASKFORGE_API_KEY=...   # the value from .env
```

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/v1/jobs` | Submit a job (`202`, optional `Idempotency-Key` header) |
| `GET` | `/api/v1/jobs/{id}` | Job status and details |
| `GET` | `/api/v1/jobs?status=DEAD&type=...&page=0&size=20` | List and filter (no payloads, max 100 per page) |
| `GET` | `/api/v1/jobs/{id}/attempts` | Attempt history |
| `POST` | `/api/v1/jobs/{id}/cancel` | Cancel a `READY` or `RETRY_WAIT` job |

**Submit a job**

```bash
curl -i -X POST localhost:8080/api/v1/jobs \
  -H "X-API-Key: $TASKFORGE_API_KEY" \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-8421-email' \
  -d '{"type":"SEND_ORDER_EMAIL","payload":{"orderId":"ORD-8421"},"priority":5,"maxAttempts":3}'
```

```
HTTP/1.1 202
Location: /api/v1/jobs/91658eb4-00f7-47c7-97a8-6351407366a8
Idempotent-Replayed: false

{"jobId":"91658eb4-00f7-47c7-97a8-6351407366a8","status":"READY"}
```

Sending the same request again with the same key returns the existing job with
`Idempotent-Replayed: true`; no second job is created. Optional fields: `priority` (0–10),
`scheduledAt` (ISO-8601 instant), `maxAttempts` (1–20, default 5). The payload must be a JSON object of
at most 64 KB, and the type must have a registered handler.

**Check it**

```bash
curl -s localhost:8080/api/v1/jobs/91658eb4-00f7-47c7-97a8-6351407366a8 -H "X-API-Key: $TASKFORGE_API_KEY"
```

```json
{
  "id": "91658eb4-00f7-47c7-97a8-6351407366a8",
  "type": "SEND_ORDER_EMAIL",
  "payload": {"orderId": "ORD-8421"},
  "status": "COMPLETED",
  "priority": 5,
  "attemptCount": 1,
  "maxAttempts": 3,
  "scheduledAt": null,
  "availableAt": "2026-12-08T21:13:36.448318Z",
  "createdAt": "2026-12-08T21:13:36.448573Z",
  "updatedAt": "2026-12-08T21:13:37.154783Z",
  "lastError": null
}
```

**Attempt history**

```bash
curl -s localhost:8080/api/v1/jobs/91658eb4-00f7-47c7-97a8-6351407366a8/attempts -H "X-API-Key: $TASKFORGE_API_KEY"
```

```json
[
  {
    "attemptNo": 1,
    "workerId": "82ecc864825d-1-69affc1a",
    "startedAt": "2026-12-08T21:13:36.948434Z",
    "finishedAt": "2026-12-08T21:13:37.154783Z",
    "outcome": "SUCCESS",
    "errorSummary": null
  }
]
```

The worker id is `<container id>-<pid>-<random>`, so it can be traced to a container.

**Errors**

```json
{"type":"about:blank","title":"Unauthorized","status":401,"detail":"Missing or invalid X-API-Key header"}
```

```json
{"title":"Invalid job request","status":400,
 "detail":"Unsupported job type: SEND_SMS. Supported types: [FLAKY, GENERATE_REPORT, SEND_ORDER_EMAIL]"}
```

```json
{"title":"Job cannot be cancelled","status":409,"jobStatus":"COMPLETED",
 "detail":"Job 91658eb4-... is COMPLETED; only READY or RETRY_WAIT jobs can be cancelled"}
```

### Job types

| Type | What it does | Payload |
|---|---|---|
| `SEND_ORDER_EMAIL` | Sends an order email through a fake provider (200 ms) with an idempotency key | `{"orderId": "ORD-1"}` |
| `GENERATE_REPORT` | Long-running job that can outlive the 30 s lease; the heartbeat keeps it from being recovered | `{"reportType": "monthly", "durationSeconds": 30}` |
| `FLAKY` | Fault injection for demos and tests; enabled with `TASKFORGE_HANDLERS_FLAKY_ENABLED=true` | `{"failureRate": 0.3, "failTimes": 2, "permanent": false, "sleepMs": 300}` |

A new job type is a new Spring bean implementing `JobHandler`; the core does not know any job type.
Handlers receive a `JobContext` (id, type, payload, attempt), never the entity.

## Configuration

Set in `application.yml`, overridable with environment variables (`taskforge.worker.threads` becomes
`TASKFORGE_WORKER_THREADS`).

| Property | Default | Meaning |
|---|---|---|
| `taskforge.worker.threads` | 4 | Handler threads per worker |
| `taskforge.worker.poll-interval-ms` / `poll-jitter-ms` | 1000 / 200 | Sleep when the queue is empty |
| `taskforge.worker.lease-seconds` | 30 | Lease length; heartbeats extend it |
| `taskforge.worker.heartbeat-interval-ms` | 10000 | Heartbeat period |
| `taskforge.worker.shutdown-timeout-seconds` | 20 | How long running jobs may finish on shutdown |
| `taskforge.retry.base-delay-ms` / `max-delay-ms` | 1000 / 300000 | Backoff bounds |
| `taskforge.recovery.interval-ms` | 5000 | Lease recovery period |
| `taskforge.retention.finished-jobs` / `dead-jobs` / `workers` | 7d / 30d / 1d | How long rows are kept |
| `taskforge.security.api-key` | none | Required, at least 16 characters |

## Observability

`/actuator/prometheus` exposes, per job type:

| Metric | Meaning |
|---|---|
| `jobs_submitted_total`, `jobs_completed_total`, `jobs_failed_total` | Volume and outcome |
| `job_retries_total`, `expired_leases_total`, `stale_result_writes_total` | Reliability events |
| `job_queue_wait_seconds` | Time from `available_at` to claim (histogram) |
| `job_execution_seconds` | Handler time, tagged with outcome (histogram) |
| `queue_depth` | Waiting jobs by status and type, read from the database |
| `worker_active_threads`, `worker_threads` | Worker utilisation |
| `retention_deleted_total` | Rows removed by retention |

Prometheus finds workers through Docker DNS, so scaled-up workers are scraped automatically. The
Grafana dashboard is provisioned from [`ops/grafana`](ops/grafana). Two details that matter when
querying: `queue_depth` is reported by every process from the same table, so it is combined with
`max`, not `sum`; and counters are registered at zero on startup so that `increase()` does not miss the
first event.

## Testing and results

- **79 tests** with JUnit 5 and Testcontainers against a real PostgreSQL 17: API validation and
  errors, idempotency under concurrent requests, claim races, cancel racing with claim, retries and
  backoff, lease recovery, late-writer rejection, multi-process workers, metrics and API key checks.
- **Crash demo** ([docs/demo/worker-kill.md](docs/demo/worker-kill.md),
  [`scripts/demo-worker-kill.sh`](scripts/demo-worker-kill.sh)): 1000 jobs, the busiest worker is
  killed with SIGKILL, its jobs are recovered after the lease expires and complete on attempt 2; all
  1000 jobs complete and an idempotent replay creates no duplicate.
- **Load test** ([docs/load-test.md](docs/load-test.md),
  [`scripts/load-test.sh`](scripts/load-test.sh)), one worker, 200 ms job:

  | threads | jobs/s | ceiling | queue wait p95 (600-job burst) |
  |---:|---:|---:|---:|
  | 1 | 4.8 | 5 | 118.5 s |
  | 2 | 9.7 | 10 | 58.1 s |
  | 4 | 19.2 | 20 | 29.7 s |
  | 8 | 38.3 | 40 | 14.2 s |

  Throughput stays at 92–97 % of the theoretical ceiling up to 256 threads, because the handler holds
  no database connection. With a steady 20 jobs/s producer, going from 4 to 8 threads changed nothing;
  the remaining wait came from the poll interval, and lowering it from 1 s to 200 ms cut the median wait
  from 0.77 s to 0.26 s.

## Security notes

- **Endpoint authorization**: one shared API key in the `X-API-Key` header, compared in constant time.
  Everything is denied by default; only `/actuator/health` is open for container health checks. The
  worker's separate management port is protected too. There are no per-client keys or roles; a real
  deployment would put an API gateway or OAuth2 in front.
- **Secrets**: the key comes from an environment variable and the application refuses to start
  without it. Locally it lives in `.env`, which is git-ignored; Prometheus gets it as a Compose secret
  file. The database credentials in `compose.yaml` are for local development only.
- **Payload sensitivity**: payloads are stored as plain JSONB and returned by `GET /jobs/{id}`, so they
  should not carry secrets or more personal data than the handler needs. The core never logs payloads;
  handlers decide which fields to log. Error summaries are stored in `job_attempts`. Retention deletes
  finished jobs after 7 days (30 for dead ones).
- **Transport**: the services speak plain HTTP; TLS is expected to be terminated by a reverse proxy.

## Why not an existing library?

| Option | What it gives you | Compared to TaskForge |
|---|---|---|
| [Quartz](https://www.quartz-scheduler.org/) | Mature scheduler with clustered JDBC job store | Built around triggers and schedules rather than a work queue; clustering uses row locks on its own tables |
| [JobRunr](https://www.jobrunr.io/) | Background jobs from lambdas, retries, dashboard, many storage backends | Covers most of TaskForge's features out of the box; some features are in the paid edition |
| [db-scheduler](https://github.com/kagkarlsson/db-scheduler) | Small, single-table persistent scheduler with heartbeats and dead execution detection | Closest in design (one table, heartbeats, polling); TaskForge adds attempt history, idempotent submission and a REST API |
| RabbitMQ / SQS | Message broker with acknowledgements, redelivery and dead letter queues | Push-based delivery with less database load, but a second system to run and no queryable job state without extra storage |
| Kafka | Partitioned, replayable log | Built for event streams; per-job retries, delays and cancellation need extra work |

TaskForge writes its own core because the point of the project is to understand what these tools do
underneath: atomic claims, leases, fencing of late writers, backoff and recovery. In a real product I
would choose an existing tool: db-scheduler or JobRunr when the team already runs PostgreSQL and
volumes are moderate, and a broker such as RabbitMQ or SQS when throughput grows to the point where
polling the database becomes the bottleneck, or when other services need to consume the same work.

## Known limitations

- The ownership check on result writes (`locked_by` + attempt number) is not a full fencing token: it
  protects the job row, but not side effects in other systems. Handlers must still be idempotent.
- Workers poll; with an idle queue the latency is bounded by the poll interval. `LISTEN/NOTIFY` could
  wake them up, but it was not needed at this scale.
- The fake email provider remembers idempotency keys in memory, per process.
- Only one API instance is run; more would need a load balancer in front.
- Retention removes the idempotency key together with the job, so a client must not retry a request
  later than the retention period (7 days).

## Project layout

```
src/main/java/com/yavuzzselimm/taskforge/
├── job/         entity, REST controller, service, repositories, DTOs
├── handler/     JobHandler interface, registry and the example handlers
├── worker/      poller, claim/result SQL, lease recovery, retry policy, worker registry
├── retention/   cleanup of finished jobs and silent workers
├── metrics/     queue depth gauge, counters registered at startup
└── web/         error handling, API key filter
src/main/resources/db/migration/   Flyway migrations V1–V4
ops/                               Prometheus and Grafana configuration
scripts/                           crash demo and load test
docs/                              ADRs, data model, demo recording, load test report
```

## Documentation

- [Architecture decision records](docs/adr): PostgreSQL as the queue, SKIP LOCKED claims,
  capacity-aware polling, retry semantics, leases and recovery, at-least-once delivery, separate
  containers
- [Data model and state machine](docs/er-diagram.md)
- [Worker crash demo](docs/demo/worker-kill.md)
- [Load test report](docs/load-test.md)

## Tech stack

Java 21 · Spring Boot 4.2 (Web MVC, Data JPA, JDBC client, Actuator, Validation) · Hibernate 7 ·
PostgreSQL 17 · Flyway · Micrometer · Prometheus · Grafana · Docker Compose · JUnit 5 ·
Testcontainers
