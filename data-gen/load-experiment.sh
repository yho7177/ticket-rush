#!/usr/bin/env bash
# pgFileLoadStep 속도 원인 가리기(6단계). Git Bash에서 실행한다.
#   data-gen/load-experiment.sh <변형> [초]
#   변형: baseline chunk-5000 batch-cpu-2 redo-1g flush-relaxed
#
# ticket_gen의 pg_transaction·대사 결과·nightlySettlementJob 메타를 비우고, 변형 하나만 바꿔 Job을 띄운 뒤
# 적재 Step이 시작되고 [초](기본 90) 동안 5초마다 진행 건수·컨테이너 CPU·InnoDB 카운터를 남기고 멈춘다.
# 결과: data-gen/results/load-experiments/<변형>[-$RUN_TAG]/samples.tsv, 마지막 줄에 구간 속도
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1

variant=${1:?변형 이름}
seconds=${2:-90}
out="data-gen/results/load-experiments/${variant}${RUN_TAG:+-$RUN_TAG}"
mkdir -p "$out"
name=recon-load-exp
sql() { docker compose exec -T -e MYSQL_PWD=root mysql mysql -uroot -N -B ticket_gen -e "$1"; }

cpus=1.0
extra=()
restore=""
case "$variant" in
  baseline) ;;
  chunk-5000) extra+=(-e RECONCILIATION_CHUNKSIZE=5000) ;;
  batch-cpu-2) cpus=2.0 ;;
  redo-1g)
    sql "SET GLOBAL innodb_redo_log_capacity = 1073741824;"
    restore="SET GLOBAL innodb_redo_log_capacity = 104857600;" ;;
  flush-relaxed)
    sql "SET GLOBAL innodb_flush_log_at_trx_commit = 2; SET GLOBAL sync_binlog = 0;"
    restore="SET GLOBAL innodb_flush_log_at_trx_commit = 1; SET GLOBAL sync_binlog = 1;" ;;
  *) echo "모르는 변형: $variant" >&2; exit 1 ;;
esac
trap 'docker rm -f $name >/dev/null 2>&1 || true; [ -n "$restore" ] && sql "$restore" || true' EXIT

sql "TRUNCATE TABLE reconciliation_result; TRUNCATE TABLE pg_transaction;
     DELETE c FROM BATCH_STEP_EXECUTION_CONTEXT c JOIN BATCH_STEP_EXECUTION s ON s.STEP_EXECUTION_ID = c.STEP_EXECUTION_ID
       JOIN BATCH_JOB_EXECUTION e ON e.JOB_EXECUTION_ID = s.JOB_EXECUTION_ID JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID
      WHERE i.JOB_NAME = 'nightlySettlementJob';
     DELETE s FROM BATCH_STEP_EXECUTION s JOIN BATCH_JOB_EXECUTION e ON e.JOB_EXECUTION_ID = s.JOB_EXECUTION_ID
       JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID WHERE i.JOB_NAME = 'nightlySettlementJob';
     DELETE c FROM BATCH_JOB_EXECUTION_CONTEXT c JOIN BATCH_JOB_EXECUTION e ON e.JOB_EXECUTION_ID = c.JOB_EXECUTION_ID
       JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID WHERE i.JOB_NAME = 'nightlySettlementJob';
     DELETE p FROM BATCH_JOB_EXECUTION_PARAMS p JOIN BATCH_JOB_EXECUTION e ON e.JOB_EXECUTION_ID = p.JOB_EXECUTION_ID
       JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID WHERE i.JOB_NAME = 'nightlySettlementJob';
     DELETE e FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID
      WHERE i.JOB_NAME = 'nightlySettlementJob';
     DELETE FROM BATCH_JOB_INSTANCE WHERE JOB_NAME = 'nightlySettlementJob';"
sql "SELECT @@innodb_flush_log_at_trx_commit, @@sync_binlog, @@innodb_buffer_pool_size DIV 1048576" > "$out/settings.tsv"

docker run -d --name $name --network ticket-rush_default --cpus "$cpus" -m 768m \
  -e SPRING_PROFILES_ACTIVE=docker,nightly -e DB_NAME=ticket_gen -e DB_USERNAME=ticket -e DB_PASSWORD=ticket \
  -e JAVA_TOOL_OPTIONS="-XX:+UseG1GC -XX:MaxRAMPercentage=75" \
  -v "$(pwd -W)/data/pg-files:/data/pg-files:ro" "${extra[@]}" \
  ticket-rush/settlement-batch:local targetDate=2026-11-30 >/dev/null

counters="SHOW GLOBAL STATUS WHERE Variable_name IN ('Com_commit','Com_insert','Innodb_buffer_pool_reads','Innodb_data_fsyncs','Innodb_os_log_fsyncs','Innodb_rows_inserted')"
progress="SELECT IFNULL(MAX(READ_COUNT), -1) FROM BATCH_STEP_EXECUTION WHERE STEP_NAME = 'pgFileLoadStep'"

printf 't\tread_count\tbatch_cpu\tmysql_cpu\tcom_commit\tcom_insert\tbp_reads\tdata_fsyncs\tlog_fsyncs\trows_inserted\n' > "$out/samples.tsv"
start=""
while :; do
  n=$(sql "$progress")
  if [ "$n" -ge 0 ] && [ -z "$start" ]; then start=$(date +%s); fi
  if [ -n "$start" ]; then
    t=$(( $(date +%s) - start ))
    cpu=$(docker stats --no-stream --format '{{.Name}} {{.CPUPerc}}' $name ticket-rush-mysql | sort | awk '{printf "%s\t", $2}')
    printf '%s\t%s\t%s%s\n' "$t" "$n" "$cpu" "$(sql "$counters" | sort | cut -f2 | paste -sd "\t")" >> "$out/samples.tsv"
    [ "$t" -ge "$seconds" ] && break
  fi
  if [ -z "$(docker ps -q -f name=$name)" ]; then echo "컨테이너가 먼저 끝났다" >&2; docker logs $name 2>&1 | tail -20 >&2; break; fi
  sleep 5
done
docker logs $name > "$out/job.log" 2>&1 || true

# 20초 뒤부터 끝까지의 초당 건수(시작 직후 JVM 워밍업 제외)
awk -F'\t' 'NR > 1 && $1 >= 20 && !s { s = $1; a = $2 } NR > 1 { e = $1; b = $2 }
            END { printf "rows/sec (t=%d..%d): %.0f\n", s, e, (b - a) / (e - s) }' "$out/samples.tsv" | tee -a "$out/samples.tsv"
