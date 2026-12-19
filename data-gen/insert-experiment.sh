#!/usr/bin/env bash
# INSERT 속도 원인 가리기(5단계). 기본 조건에서 한 가지만 바꿔 dataGenerationJob을 돌리고,
# 5초마다 Step 진행(WRITE_COUNT)과 InnoDB 카운터를 남긴다. Git Bash에서 실행한다.
#   data-gen/insert-experiment.sh <변형> [건수=500000]
# 변형: baseline | no-unique-checks | no-fk-checks | no-member-fk | fewer-indexes | pk-only | buffer-512m
#       | redo-flush | redo-1g | tmpfs
# MySQL 전역 설정은 SET GLOBAL로 잠시 바꾸고 끝나면 되돌린다(my.cnf는 건드리지 않는다).
# 스키마 변경은 실험 DB(ticket_exp)에만 한다.
set -euo pipefail
cd "$(dirname "$0")/.."

VARIANT=${1:?변형 이름}
COUNT=${2:-500000}
DB=ticket_exp
PW=${MYSQL_ROOT_PASSWORD:-root}
OUT=data-gen/results/experiments/$VARIANT-$COUNT${RUN_TAG:+-$RUN_TAG}
mkdir -p "$OUT"

sql() { docker compose exec -T -e MYSQL_PWD="$PW" "$MYSQL_SVC" mysql -uroot -N -B "$@"; }
MYSQL_SVC=mysql

INIT_SQL=""
DB_HOST=mysql
case "$VARIANT" in
  tmpfs)
    # 같은 이미지·설정·CPU 2의 MySQL을 데이터 디렉터리를 메모리(tmpfs)에 두고 따로 띄운다.
    # tmpfs도 컨테이너 메모리로 계산되므로 메모리 한도만 3GB로 둔다(버퍼 풀은 그대로 128MB)
    docker rm -f ticket-rush-mysql-tmpfs >/dev/null 2>&1 || true
    MSYS_NO_PATHCONV=1 docker run -d --name ticket-rush-mysql-tmpfs --network ticket-rush_default --cpus 2 -m 3g \
      --tmpfs /var/lib/mysql:size=2500m -v "$(pwd -W)/infra/mysql/conf.d:/etc/mysql/conf-src:ro" \
      -e MYSQL_ROOT_PASSWORD="$PW" -e MYSQL_USER=ticket -e MYSQL_PASSWORD=ticket \
      --entrypoint sh mysql:8.4 -c 'cp /etc/mysql/conf-src/*.cnf /etc/mysql/conf.d/ && chmod 644 /etc/mysql/conf.d/*.cnf && exec docker-entrypoint.sh mysqld' >/dev/null
    for i in $(seq 1 60); do docker exec -e MYSQL_PWD="$PW" ticket-rush-mysql-tmpfs mysql -uroot -e 'SELECT 1' >/dev/null 2>&1 && break; sleep 2; done
    sql() { docker exec -i -e MYSQL_PWD="$PW" ticket-rush-mysql-tmpfs mysql -uroot -N -B "$@"; }
    DB_HOST=ticket-rush-mysql-tmpfs
    ;;
esac

restore() {
  case "$VARIANT" in
    buffer-512m) sql -e "SET GLOBAL innodb_buffer_pool_size = 134217728" ;;
    redo-flush)  sql -e "SET GLOBAL innodb_flush_log_at_trx_commit = 1; SET GLOBAL sync_binlog = 1" ;;
    redo-1g)     sql -e "SET GLOBAL innodb_redo_log_capacity = 104857600" ;;
    tmpfs)       docker rm -f ticket-rush-mysql-tmpfs >/dev/null ;;
  esac
}
trap restore EXIT

echo "== $VARIANT count=$COUNT"
sql -e "DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB; GRANT ALL PRIVILEGES ON $DB.* TO 'ticket'@'%';"

run_app() {
  docker compose run --rm --no-deps -e DB_NAME=$DB -e DB_HOST=$DB_HOST settlement-batch \
    --spring.main.web-application-type=none "$@"
}

# 1) Flyway로 스키마만 만들고 끝낸다(작업 없이)
run_app --spring.batch.job.enabled=false > "$OUT/migrate.log" 2>&1

# 2) 변형 적용 (한 가지만)
case "$VARIANT" in
  baseline|tmpfs) ;;
  no-unique-checks) INIT_SQL="SET unique_checks = 0" ;;
  no-fk-checks)     INIT_SQL="SET foreign_key_checks = 0" ;;
  no-member-fk)
    # FK 3개 중 회원 FK만 뺀다(인덱스는 남긴다). 회원 PK 조회가 원인인지 가린다
    sql $DB -e "ALTER TABLE reservation DROP FOREIGN KEY fk_reservation_member" ;;
  fewer-indexes)
    # 조회용 보조 인덱스 2개만 뺀다(UNIQUE 2개와 FK가 쓰는 인덱스는 남긴다)
    sql $DB -e "ALTER TABLE reservation DROP INDEX idx_reservation_status_expires, DROP INDEX idx_reservation_event_member" ;;
  pk-only)
    # 하한선: reservation의 FK·UNIQUE·보조 인덱스를 모두 뺀다(PK만)
    sql $DB -e "ALTER TABLE reservation DROP FOREIGN KEY fk_reservation_event, DROP FOREIGN KEY fk_reservation_ticket_grade,
                DROP FOREIGN KEY fk_reservation_member;
                ALTER TABLE payment DROP FOREIGN KEY fk_payment_reservation;
                ALTER TABLE reservation DROP INDEX idx_reservation_status_expires, DROP INDEX idx_reservation_event_member,
                DROP INDEX uk_reservation_event_active_member, DROP INDEX uk_reservation_idempotency_key,
                DROP INDEX fk_reservation_member, DROP INDEX fk_reservation_ticket_grade" ;;
  buffer-512m) sql -e "SET GLOBAL innodb_buffer_pool_size = 536870912"; sleep 5 ;;
  redo-flush)  sql -e "SET GLOBAL innodb_flush_log_at_trx_commit = 2; SET GLOBAL sync_binlog = 0" ;;
  redo-1g)     sql -e "SET GLOBAL innodb_redo_log_capacity = 1073741824" ;;
  *) echo "모르는 변형: $VARIANT"; exit 1 ;;
esac

sql -e "SELECT @@innodb_buffer_pool_size/1048576 AS bp_mb, @@innodb_redo_log_capacity/1048576 AS redo_mb,
        @@innodb_flush_log_at_trx_commit AS flush, @@sync_binlog AS sync_binlog, @@innodb_change_buffering AS change_buf" \
  > "$OUT/settings.tsv"
sql $DB -e "SELECT INDEX_NAME, NON_UNIQUE FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='$DB' AND TABLE_NAME='reservation' AND SEQ_IN_INDEX=1" > "$OUT/indexes.tsv"

# 3) 작업 실행 + 5초마다 진행·카운터 기록
EXTRA=()
[ -n "$INIT_SQL" ] && EXTRA+=("--spring.datasource.hikari.connection-init-sql=$INIT_SQL")
run_app --spring.batch.job.enabled=true --spring.batch.job.name=dataGenerationJob "${EXTRA[@]}" \
  date=2026-11-30 seed=42 count=$COUNT > "$OUT/job.log" 2>&1 &
APP=$!

echo -e "t\tstep\twrites\tbp_reads\tbp_read_req\tdata_reads\tdata_writes\tlog_fsyncs\tdata_fsyncs\tpages_flushed" > "$OUT/samples.tsv"
START=$(date +%s)
while kill -0 $APP 2>/dev/null; do
  sql -e "SELECT (SELECT CONCAT(STEP_NAME, '\t', WRITE_COUNT) FROM $DB.BATCH_STEP_EXECUTION ORDER BY STEP_EXECUTION_ID DESC LIMIT 1),
          (SELECT GROUP_CONCAT(VARIABLE_VALUE ORDER BY FIELD(UPPER(VARIABLE_NAME), 'INNODB_BUFFER_POOL_READS','INNODB_BUFFER_POOL_READ_REQUESTS',
               'INNODB_DATA_READS','INNODB_DATA_WRITES','INNODB_OS_LOG_FSYNCS','INNODB_DATA_FSYNCS','INNODB_BUFFER_POOL_PAGES_FLUSHED') SEPARATOR '\t')
             FROM performance_schema.global_status WHERE UPPER(VARIABLE_NAME) IN ('INNODB_BUFFER_POOL_READS','INNODB_BUFFER_POOL_READ_REQUESTS',
               'INNODB_DATA_READS','INNODB_DATA_WRITES','INNODB_OS_LOG_FSYNCS','INNODB_DATA_FSYNCS','INNODB_BUFFER_POOL_PAGES_FLUSHED'))" 2>/dev/null \
    | sed -e "s/\\\\t/\t/g" -e "s/^/$(( $(date +%s) - START ))\t/" >> "$OUT/samples.tsv" || true
  sleep 5
done
wait $APP

sql $DB -e "SELECT STEP_NAME, WRITE_COUNT, ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME)/1e6, 1) AS sec,
            ROUND(WRITE_COUNT / (TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME)/1e6)) AS rows_per_sec
            FROM BATCH_STEP_EXECUTION WHERE STEP_NAME IN ('memberStep','reservationStep','paymentStep')" | tee "$OUT/steps.tsv"
