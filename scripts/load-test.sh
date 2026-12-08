#!/usr/bin/env bash
# Aynı iş yükünü farklı thread sayılarıyla çalıştırıp throughput ve gecikmeyi ölçer.
#
#   MODE=backlog : JOBS işin hepsi tek seferde gönderilir (kuyruğu boşaltma hızı)
#   MODE=rate    : worker açıkken sabit hızda (RATE iş/sn, DURATION sn) iş gönderilir
#   MODE=preload : JOBS iş API'yi atlayıp doğrudan DB'ye yazılır, sonra worker açılır;
#                  yalnızca tek worker'ın tavan verimini ölçer (bekleme süreleri anlamsız)
#
# Örnek: THREADS="1 2 4 8" JOBS=600 scripts/load-test.sh
#        MODE=rate RATE=20 DURATION=30 THREADS="2 4 8" scripts/load-test.sh
#        WORKER_ENV="-e TASKFORGE_WORKER_POLL_INTERVAL_MS=200" MODE=rate THREADS=8 scripts/load-test.sh
set -euo pipefail
cd "$(dirname "$0")/.."

MODE=${MODE:-backlog}
THREADS=${THREADS:-"1 2 4 8"}
JOBS=${JOBS:-600}
RATE=${RATE:-20}
DURATION=${DURATION:-30}
API=${API:-http://localhost:8080}
OUT=${OUT:-target/load-test}
WORKER_ENV=${WORKER_ENV:-}

if [[ -z "${TASKFORGE_API_KEY:-}" && -f .env ]]; then
  set -a; source .env; set +a
fi
: "${TASKFORGE_API_KEY:?TASKFORGE_API_KEY is not set (see .env.example)}"

mkdir -p "$OUT"
psql() { docker compose exec -T postgres psql -U taskforge -tA -F '|' -c "$1"; }

submit() {
  local prefix=$1 from=$2 to=$3
  seq "$from" "$to" | xargs -P 16 -I{} curl -sf -o /dev/null -X POST "$API/api/v1/jobs" \
    -H 'Content-Type: application/json' -H "X-API-Key: $TASKFORGE_API_KEY" \
    -d "{\"type\":\"SEND_ORDER_EMAIL\",\"payload\":{\"orderId\":\"$prefix-{}\"}}"
}

pending() {
  psql "select count(*) from jobs where payload->>'orderId' like '$1-%'
        and status in ('READY','RETRY_WAIT','RUNNING')"
}

# worker container'ının ve postgres'in CPU/RAM'ini saniyede bir kaydeder
sample_stats() {
  local file=$1; shift
  while true; do
    docker stats --no-stream --format '{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}' "$@" >> "$file" 2>/dev/null || true
  done
}

busy=$(psql "select count(*) from jobs where status in ('READY','RETRY_WAIT','RUNNING')")
if (( busy > 0 )); then
  echo "Queue is not empty ($busy jobs). Wait for it to drain first." >&2
  exit 1
fi

restore() {
  kill $(jobs -p) 2>/dev/null || true
  docker rm -f $(docker ps -aq --filter name=tf-load-worker-) >/dev/null 2>&1 || true
  echo "Restoring regular workers"
  docker compose up -d --scale worker=2 worker >/dev/null 2>&1
}
trap restore EXIT

echo "Stopping regular workers so only the measured one runs"
docker compose up -d --scale worker=0 worker >/dev/null 2>&1

report="$OUT/results-$MODE.txt"
printf '%-7s %6s %5s %5s %9s %8s %8s %8s %8s %8s %9s %8s %8s\n' \
  threads jobs done dead "jobs/s" "wait50" "wait95" "exec50" "exec95" "cpu_avg" "cpu_max" "mem_max" "db_cpu" | tee "$report"

for t in $THREADS; do
  run="LT-$MODE-t$t-$(date +%s)"
  name="tf-load-worker-t$t"
  stats="$OUT/$run.stats"

  if [[ $MODE == preload ]]; then
    psql "insert into jobs (job_type, payload)
          select 'SEND_ORDER_EMAIL', jsonb_build_object('orderId', '$run-' || g)
          from generate_series(1, $JOBS) g" >/dev/null
  fi

  docker rm -f "$name" >/dev/null 2>&1 || true
  docker compose run -d --no-deps --use-aliases --name "$name" \
    -e TASKFORGE_WORKER_THREADS="$t" $WORKER_ENV worker >/dev/null
  # ölçüm JVM açılışını içermesin
  # grep -q değil: erken çıkınca docker logs SIGPIPE alır, pipefail döngüyü hiç bitirmez
  until docker logs "$name" 2>&1 | grep "Started TaskforgeApplication" >/dev/null; do sleep 1; done
  sample_stats "$stats" "$name" taskforge-postgres-1 &
  sampler=$!

  if [[ $MODE == backlog ]]; then
    submit "$run" 1 "$JOBS"
  elif [[ $MODE == rate ]]; then
    for ((s = 0; s < DURATION; s++)); do
      submit "$run" $((s * RATE + 1)) $(((s + 1) * RATE)) &
      sleep 1
    done
    wait $(jobs -p | grep -v "^$sampler$") 2>/dev/null || true
  fi

  until [[ $(pending "$run") == 0 ]]; do sleep 1; done
  kill "$sampler" 2>/dev/null; wait "$sampler" 2>/dev/null || true
  docker stop "$name" >/dev/null && docker rm "$name" >/dev/null

  # tüm süreler DB saatinden; throughput ilk claim'den son bitişe kadar
  row=$(psql "
    with j as (select * from jobs where payload->>'orderId' like '$run-%'),
         a as (select a.*, j.available_at from job_attempts a join j on j.id = a.job_id)
    select (select count(*) from j),
           (select count(*) from j where status = 'COMPLETED'),
           (select count(*) from j where status = 'DEAD'),
           round((select count(*) from j where status = 'COMPLETED')
                 / extract(epoch from max(finished_at) - min(started_at))::numeric, 1),
           round(percentile_cont(0.5)  within group (order by extract(epoch from started_at - available_at)) filter (where attempt_no = 1)::numeric, 2),
           round(percentile_cont(0.95) within group (order by extract(epoch from started_at - available_at)) filter (where attempt_no = 1)::numeric, 2),
           round(percentile_cont(0.5)  within group (order by extract(epoch from finished_at - started_at))::numeric * 1000),
           round(percentile_cont(0.95) within group (order by extract(epoch from finished_at - started_at))::numeric * 1000)
    from a")
  IFS='|' read -r total done dead tput w50 w95 e50 e95 <<< "$row"

  cpu=$(grep "^$name|" "$stats" | awk -F'|' '{gsub("%","",$2); s+=$2; n++; if($2>m)m=$2} END{printf "%.0f%% %.0f%%", s/n, m}')
  mem=$(grep "^$name|" "$stats" | awk -F'|' '{split($3,a," "); v=a[1]; if(v~/GiB/){sub("GiB","",v); v*=1024} else sub("MiB","",v); if(v>m)m=v} END{printf "%.0fMiB", m}')

  db=$(grep "^taskforge-postgres-1|" "$stats" | awk -F'|' '{gsub("%","",$2); s+=$2; n++} END{printf "%.0f%%", s/n}')

  printf '%-7s %6s %5s %5s %9s %7ss %7ss %6sms %6sms %8s %9s %8s %8s\n' \
    "$t" "$total" "$done" "$dead" "$tput" "$w50" "$w95" "$e50" "$e95" ${cpu} "$mem" "$db" | tee -a "$report"
done

echo "Results: $report"
