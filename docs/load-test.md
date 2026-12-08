# Load test report

Measured with [`scripts/load-test.sh`](../scripts/load-test.sh) against the Docker Compose stack on
8 December 2026. Roadmap section 11 asks for a 1 / 2 / 4 / 8 thread comparison with throughput, p50/p95
queue wait, errors and CPU/RAM, and warns against assuming that more threads is always better.

## Setup

| | |
|---|---|
| Host | MacBook Pro, Apple M4 Pro (12 cores), 24 GB RAM, macOS 26.6 |
| Docker | Docker Desktop 29.0.1, Linux VM with 12 CPUs and 7.6 GB RAM |
| Containers | 1 API, 1 measured worker, PostgreSQL 17 (Temurin 21 JRE, default heap settings) |
| Job | `SEND_ORDER_EMAIL`; the fake provider sleeps 200 ms per send |
| Worker | default config: poll interval 1 s + 0–200 ms jitter, lease 30 s, Hikari pool 10 connections |

Only one worker container runs during a measurement; the regular workers are scaled to zero and
restored afterwards. The script waits until the worker JVM has started before it submits anything, so
startup time is not part of the numbers.

All durations come from the database clock (`job_attempts.started_at / finished_at` and
`jobs.available_at`), the same single clock the queue itself uses:

- **jobs/s**: completed jobs divided by the time from the first claim to the last finish
- **wait**: `started_at - available_at` of the first attempt (how long a job sat in the queue)
- **exec**: `finished_at - started_at` (handler time plus result write)
- **cpu / mem**: `docker stats` sampled about once a second; 100 % means one full core

Each row is a single run, so small differences (a few percent) are noise.

With a 200 ms handler, one thread can do at most 5 jobs/s, so the theoretical ceiling is
`threads × 5` jobs/s.

## 1. Draining a backlog (600 jobs submitted at once)

```
JOBS=600 THREADS="1 2 4 8 16 32" scripts/load-test.sh
```

| threads | done | dead | jobs/s | ceiling | wait p50 | wait p95 | exec p50 | exec p95 | worker cpu avg | worker mem max | db cpu avg |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 600 | 0 | 4.8 | 5 | 63.0 s | 118.5 s | 205 ms | 209 ms | 3 % | 448 MiB | 5 % |
| 2 | 600 | 0 | 9.7 | 10 | 30.8 s | 58.1 s | 204 ms | 207 ms | 4 % | 443 MiB | 6 % |
| 4 | 600 | 0 | 19.2 | 20 | 16.1 s | 29.7 s | 203 ms | 208 ms | 7 % | 461 MiB | 7 % |
| 8 | 600 | 0 | 38.3 | 40 | 7.5 s | 14.2 s | 203 ms | 207 ms | 11 % | 461 MiB | 8 % |
| 16 | 600 | 0 | 74.8 | 80 | 4.4 s | 7.6 s | 203 ms | 209 ms | 13 % | 486 MiB | 10 % |
| 32 | 600 | 0 | 147.3 | 160 | 2.6 s | 4.0 s | 203 ms | 210 ms | 24 % | 518 MiB | 14 % |

- Throughput stays at 92–97 % of the ceiling all the way to 32 threads. Execution time does not move
  (203–210 ms), so threads are not slowing each other down.
- In this mode queue wait is mostly "position in the line": with 600 jobs ahead and 4.8 jobs/s, the
  last job waits about two minutes. It halves every time the thread count doubles.
- Submitting the 600 jobs took under a second in every run, so the API was never the bottleneck.

## 2. Steady producer (20 jobs/s for 30 s)

```
MODE=rate RATE=20 DURATION=30 THREADS="2 4 8" scripts/load-test.sh
```

| threads | capacity | jobs/s | wait p50 | wait p95 | worker cpu avg |
|---:|---:|---:|---:|---:|---:|
| 2 | 10/s | 9.6 | 17.5 s | 31.7 s | 4 % |
| 4 | 20/s | 19.3 | 0.89 s | 1.47 s | 8 % |
| 8 | 40/s | 19.6 | 0.77 s | 1.36 s | 6 % |
| 8, poll 200 ms | 40/s | 20.0 | 0.26 s | 0.58 s | 7 % |

The last row was run with
`WORKER_ENV="-e TASKFORGE_WORKER_POLL_INTERVAL_MS=200 -e TASKFORGE_WORKER_POLL_JITTER_MS=50"`.

- **2 threads** cannot keep up (10/s capacity against 20/s arrivals). The backlog grows for the whole
  run and wait times climb into tens of seconds. This is what an under-provisioned worker looks like.
- **4 → 8 threads** changes almost nothing. Throughput is capped by the producer (20 jobs/s), and the
  remaining wait is not caused by a lack of threads.
- That wait comes from polling. When the queue is empty the poller sleeps 1 s + jitter, so a job that
  arrives during the sleep waits on average about half of that. Lowering the poll interval to 200 ms
  cut the median wait from 0.77 s to 0.26 s without adding a single thread. The price is about five
  times more empty claim queries against the database while the queue is idle.

## 3. Where does a single worker stop scaling?

To find the ceiling without the API in the way, 6000 jobs were inserted directly into the `jobs`
table and then one worker was started (queue wait is meaningless here, only throughput counts):

```
MODE=preload JOBS=6000 THREADS="32 64 128 256" scripts/load-test.sh
```

| threads | jobs/s | ceiling | exec p95 |
|---:|---:|---:|---:|
| 32 | 152.9 | 160 | 206 ms |
| 64 | 306.6 | 320 | 204 ms |
| 128 | 614.9 | 640 | 203 ms |
| 256 | 1210.9 | 1280 | 202 ms |

No knee showed up even at 256 threads: one poller thread claimed about 1200 jobs/s and ten database
connections were enough. That is a property of the test job, not proof that more threads is free:

- The fake handler only sleeps. It uses no CPU and holds no database connection, because the handler
  runs outside the claim transaction (see
  [ADR-0002](adr/0002-atomic-claim-with-skip-locked.md)). Each job touches the database twice for
  a few milliseconds (claim, then result write), so 256 threads share a 10-connection pool easily.
- A CPU-bound handler would stop scaling at the number of cores.
- A real email or payment provider has rate limits and its own latency; above its limit extra threads
  only produce more retries and more load on the provider.
- Every platform thread costs memory (stack), and a handler that holds a transaction or connection
  would make the connection pool the bottleneck at around ten threads.

## Takeaways

1. Size the thread pool from the downstream's capacity and the job's profile (I/O vs CPU), not from
   "more is faster". For this job, 4 threads per worker are enough for 20 jobs/s.
2. When workers are mostly idle, latency is dominated by the poll interval, not by thread count. The
   poll interval is a trade-off between queue wait and idle database load.
3. Keeping the handler outside the database transaction is what lets threads scale without growing the
   connection pool.
4. No job failed or was retried in any run: 30 040 jobs, 30 040 attempts, all on attempt 1.

Raw output of each run is written to `target/load-test/` (not committed).
