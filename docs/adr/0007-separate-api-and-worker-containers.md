# ADR-0007: Separate API and worker containers

## Status

Accepted — December 2026

## Context

Until Stage 5 the API and the worker ran in one process by default, and the `api` / `worker` profiles
were only tried as local processes. The roadmap's MVP asks for one command that starts the API,
PostgreSQL and several workers, and for the API and the workers to scale independently.

## Decision

- **One image, two roles.** A single multi-stage Dockerfile builds a Java 21 JRE image (layered jar,
  non-root user). The role is chosen with `SPRING_PROFILES_ACTIVE=api|worker`; configuration comes
  from environment variables (for example `SPRING_DATASOURCE_URL`).
- **Docker Compose** runs `postgres`, one `api` and `worker` with two replicas by default.
  `docker compose up -d --scale worker=N` changes the worker count while jobs are running.
- **Workers depend only on PostgreSQL**, never on the API. The database is the only coordination
  point, so no service discovery, leader election or broker is needed.
- **Workers expose no API.** The `worker` profile turns the main port off (`server.port: -1`) and
  serves only actuator on `management.server.port: 8081`, so metrics can be scraped per worker.
- **Worker ids include the container id** (`<HOSTNAME>-<pid>-<random>`), so a row in `job_attempts`
  or `workers` can be traced to a `docker ps` entry. The random suffix separates processes that ran
  in the same restarted container.
- **Graceful shutdown in containers:** the entrypoint uses exec form so Java receives SIGTERM
  directly, and `stop_grace_period: 30s` is longer than the worker's 20 s shutdown timeout.
- **Migrations** run in every container on start-up; Flyway serialises them with a PostgreSQL
  advisory lock.

## Alternatives considered

- **Separate API and worker artifacts or images:** two builds to keep in sync for no gain; the code
  base is one modular application by design (ADR-0001).
- **Keep workers without any HTTP server:** their counters would be unreadable, and Stage 8 needs
  them in Prometheus.
- **Run migrations only from the API (or a one-off migration container):** cleaner in production,
  but workers would then need to wait for the API, which breaks independent start-up. The advisory
  lock makes concurrent runs safe at this scale.
- **Several API replicas:** needs a load balancer in front of port 8080. Accepting jobs is cheap; the
  part that has to scale is job execution, so this is left out.

## Consequences

- Measured: 3 workers shared 300 jobs 96 / 102 / 102 with no job run twice; scaling 3 → 1 → 5 while
  600 jobs were in flight completed all of them on their first attempt; three workers starting on an
  empty database applied each migration exactly once.
- Worker-kill demo (`docs/demo/worker-kill.md`): a SIGKILLed worker's 4 jobs were recovered after the
  lease and completed by another container; 1000 / 1000 jobs completed.
- Metrics are per process. Counters can be summed across workers, but `queue.depth` is read from the
  database by every process and must be aggregated with `max`, not `sum`.
- A killed worker stays `RUNNING` in the `workers` table forever; it is only recognisable by its
  heartbeat age. Cleaning up such rows belongs to the retention work in Stage 8.
- `FakeEmailProvider` keeps its keys in memory per process (ADR-0006), so a job recovered by another
  container sends its email again. A real provider would deduplicate it.
