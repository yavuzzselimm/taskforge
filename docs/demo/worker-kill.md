# Worker kill demo

Recorded run of [`scripts/demo-worker-kill.sh`](../../scripts/demo-worker-kill.sh) against the Docker
Compose stack (1 API container, 3 worker containers, PostgreSQL 17) on a laptop.

What it shows (roadmap section 11):

1. 1000 jobs are submitted through the API while three worker containers process them.
2. The worker holding the most running jobs is killed with `docker kill` (SIGKILL, no graceful
   shutdown). Its jobs stay `RUNNING` with nobody working on them.
3. The other workers keep draining the queue. After the 30 s lease expires, lease recovery moves the
   orphaned jobs back to `RETRY_WAIT` and another worker completes them as attempt 2.
4. All 1000 jobs complete; only the orphaned ones ran twice, and their history reads
   `LEASE_EXPIRED → SUCCESS`.
5. The dead worker still shows `RUNNING` in the `workers` table: a killed process cannot report that it
   stopped, so it is recognised by its heartbeat age. The earlier rows of the same container are
   processes killed in previous runs (the container was restarted, so the id prefix repeats; the
   random suffix keeps them apart).
6. Sending the same request twice with one `Idempotency-Key` returns the same job and creates no
   second one.

Run it yourself:

```bash
docker compose up -d --build
scripts/demo-worker-kill.sh
```

## Output

```text

== 1. 3 workers ==
f0f7e06a1e67  taskforge-worker-1  Up 4 minutes
7c404646c660  taskforge-worker-2  Up 5 seconds
47dcdfbfbd74  taskforge-worker-3  Up Less than a second

== 2. Submitting 1000 jobs (run 1796760283) ==
  status   | count 
-----------+-------
 COMPLETED |    36
 READY     |   956
 RUNNING   |     8
(3 rows)


== 3. kill -9 the worker holding the most running jobs ==
Killed taskforge-worker-2 (7c404646c660-1-bb834ba3) holding 4 running jobs

== 4. Waiting for the lease to expire and recovery to hand the jobs to the others ==
  t+  1s  not completed:  948  (of them held by the dead worker: 4)
  t+  6s  not completed:  760  (of them held by the dead worker: 4)
  t+ 11s  not completed:  560  (of them held by the dead worker: 4)
  t+ 16s  not completed:  352  (of them held by the dead worker: 4)
  t+ 22s  not completed:  152  (of them held by the dead worker: 4)
  t+ 27s  not completed:    4  (of them held by the dead worker: 4)
  t+ 32s  not completed:    4  (of them held by the dead worker: 0)
  t+ 37s  not completed:    0  (of them held by the dead worker: 0)

== 5. Result ==
 jobs | completed | run_twice | max_attempt 
------+-----------+-----------+-------------
 1000 |      1000 |         4 |           2
(1 row)

Attempt history of the orphaned jobs:
                job_id                | attempt_no |    worker    |    outcome    
--------------------------------------+------------+--------------+---------------
 6ef552c4-96f4-41ee-bb00-55b0a4df2dfc |          1 | 7c404646c660 | LEASE_EXPIRED
 6ef552c4-96f4-41ee-bb00-55b0a4df2dfc |          2 | f0f7e06a1e67 | SUCCESS
 80841195-7eb0-4ad9-a620-a5182f71d17e |          1 | 7c404646c660 | LEASE_EXPIRED
 80841195-7eb0-4ad9-a620-a5182f71d17e |          2 | f0f7e06a1e67 | SUCCESS
 ad456490-c172-47bb-ba6f-443e1ad8aed5 |          1 | 7c404646c660 | LEASE_EXPIRED
 ad456490-c172-47bb-ba6f-443e1ad8aed5 |          2 | f0f7e06a1e67 | SUCCESS
 b918b7c8-ac67-4d70-aaba-3a9f9f224904 |          1 | 7c404646c660 | LEASE_EXPIRED
 b918b7c8-ac67-4d70-aaba-3a9f9f224904 |          2 | f0f7e06a1e67 | SUCCESS
(8 rows)

Workers (a killed worker cannot write STOPPED; its heartbeat just gets old):
        worker_id        | status  | heartbeat_age_s 
-------------------------+---------+-----------------
 7c404646c660-1-94fe5580 | RUNNING |             156
 7c404646c660-1-da5f8195 | RUNNING |             104
 7c404646c660-1-bb834ba3 | RUNNING |              43
 47dcdfbfbd74-1-d63ccaab | RUNNING |               7
 f0f7e06a1e67-1-1443a918 | RUNNING |               7
(5 rows)


== 6. Replaying a request with the same Idempotency-Key ==
  request 1: Idempotent-Replayed: false
  request 1 body: {"jobId":"e57e5bc2-41e7-4bcf-90d0-dcb3fa0ee37b","status":"READY"}
  request 2: Idempotent-Replayed: true
  request 2 body: {"jobId":"e57e5bc2-41e7-4bcf-90d0-dcb3fa0ee37b","status":"READY"}
  jobs with key demo-1796760283: 1

Restore the killed worker with: docker compose up -d --scale worker=3
```
