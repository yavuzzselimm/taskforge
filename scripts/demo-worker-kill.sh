#!/usr/bin/env bash
# Failure demo (roadmap section 11):
#   1000 jobs -> 3 workers -> kill -9 the busiest worker -> lease expires -> recovery
#   -> every job completes -> replaying an Idempotency-Key creates no new job.
# Usage: docker compose up -d --build && scripts/demo-worker-kill.sh
set -euo pipefail

JOBS=${JOBS:-1000}
WORKERS=${WORKERS:-3}
API=${API:-http://localhost:8080}
RUN=$(date +%s)
if [[ -z "${TASKFORGE_API_KEY:-}" && -f .env ]]; then set -a; source .env; set +a; fi
: "${TASKFORGE_API_KEY:?set TASKFORGE_API_KEY or create .env (see .env.example)}"

sql() { docker compose exec -T postgres psql -U taskforge -d taskforge -tA -c "$1"; }
table() { docker compose exec -T postgres psql -U taskforge -d taskforge -c "$1"; }
step() { printf '\n== %s ==\n' "$1"; }
mine="payload->>'orderId' LIKE 'DEMO-$RUN-%'"

step "1. $WORKERS workers"
docker compose up -d --scale worker="$WORKERS" --no-recreate >/dev/null 2>&1
until curl -sf "$API/actuator/health" >/dev/null; do sleep 1; done
docker compose ps worker --format '{{.ID}}  {{.Name}}  {{.Status}}'

step "2. Submitting $JOBS jobs (run $RUN)"
for i in $(seq 1 "$JOBS"); do
  curl -s -o /dev/null -X POST "$API/api/v1/jobs" -H 'Content-Type: application/json' -H "X-API-Key: $TASKFORGE_API_KEY" \
    -d "{\"type\":\"SEND_ORDER_EMAIL\",\"payload\":{\"orderId\":\"DEMO-$RUN-$i\"}}" &
  if (( i % 50 == 0 )); then wait; fi
done
wait
table "SELECT status, count(*) FROM jobs WHERE $mine GROUP BY 1 ORDER BY 1;"

step "3. kill -9 the worker holding the most running jobs"
victim=$(sql "SELECT locked_by FROM jobs WHERE $mine AND status = 'RUNNING'
              GROUP BY 1 ORDER BY count(*) DESC LIMIT 1")
if [[ -z "$victim" ]]; then echo "No running jobs left to orphan; try a larger JOBS"; exit 1; fi
container=${victim%%-*}
held=$(sql "SELECT count(*) FROM jobs WHERE $mine AND status = 'RUNNING' AND locked_by = '$victim'")
docker kill "$container" >/dev/null
echo "Killed $(docker inspect -f '{{.Name}}' "$container" | tr -d /) ($victim) holding $held running jobs"
held_ids=$(sql "SELECT string_agg(quote_literal(id::text), ',') FROM jobs
                WHERE $mine AND status = 'RUNNING' AND locked_by = '$victim'")

step "4. Waiting for the lease to expire and recovery to hand the jobs to the others"
start=$(date +%s)
while :; do
  left=$(sql "SELECT count(*) FROM jobs WHERE $mine AND status <> 'COMPLETED'")
  orphaned=$(sql "SELECT count(*) FROM jobs WHERE id::text IN ($held_ids) AND status <> 'COMPLETED'")
  printf '  t+%3ss  not completed: %4s  (of them held by the dead worker: %s)\n' \
    $(( $(date +%s) - start )) "$left" "$orphaned"
  if [[ "$left" == 0 ]]; then break; fi
  if (( $(date +%s) - start > 120 )); then echo "Timed out"; exit 1; fi
  sleep 5
done

step "5. Result"
table "SELECT count(*) AS jobs,
              count(*) FILTER (WHERE status = 'COMPLETED') AS completed,
              count(*) FILTER (WHERE attempt_count > 1) AS run_twice,
              max(attempt_count) AS max_attempt
       FROM jobs WHERE $mine;"
echo "Attempt history of the orphaned jobs:"
table "SELECT a.job_id, a.attempt_no, left(a.worker_id, 12) AS worker, a.outcome
       FROM job_attempts a WHERE a.job_id::text IN ($held_ids)
       ORDER BY a.job_id, a.attempt_no;"
echo "Workers (a killed worker cannot write STOPPED; its heartbeat just gets old):"
table "SELECT worker_id, status,
              round(extract(epoch FROM now() - last_heartbeat_at)) AS heartbeat_age_s
       FROM workers WHERE status = 'RUNNING'
       ORDER BY heartbeat_age_s DESC;"

step "6. Replaying a request with the same Idempotency-Key"
key="demo-$RUN"
body=$(mktemp)
for attempt in 1 2; do
  curl -s -D - -o "$body" -X POST "$API/api/v1/jobs" \
    -H 'Content-Type: application/json' -H "X-API-Key: $TASKFORGE_API_KEY" -H "Idempotency-Key: $key" \
    -d "{\"type\":\"SEND_ORDER_EMAIL\",\"payload\":{\"orderId\":\"DEMO-$RUN-replay\"}}" \
    | grep -i '^idempotent-replayed' | tr -d '\r' | sed "s/^/  request $attempt: /"
  sed "s/^/  request $attempt body: /" "$body"; echo
done
rm -f "$body"
echo "  jobs with key $key: $(sql "SELECT count(*) FROM jobs WHERE idempotency_key = '$key'")"

printf '\nRestore the killed worker with: docker compose up -d --scale worker=%s\n' "$WORKERS"
