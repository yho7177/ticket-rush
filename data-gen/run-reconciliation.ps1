# 대사(6단계): 5단계에서 만든 300만 건(ticket_gen)과 PG 거래 파일로 nightlySettlementJob을 돌리고, 시간을 재고 정답지로 검산한다.
#   .\data-gen\run-reconciliation.ps1                    # 1회 실행 + 검산 + 같은 날짜 재실행(거절) + 메타 지우고 강제 재실행(멱등성)
#   .\data-gen\run-reconciliation.ps1 -SkipBuild -Once   # 1회 실행 + 검산만
#   .\data-gen\run-reconciliation.ps1 -SkipBuild -Once -ChunkSize 1000   # 청크만 바꿔 비교
#
# 순서: 이미지 빌드 → 이전 대사 결과·Batch 메타 지우기 → Job(명령줄, nightly 프로필) → Step별 시간 → 정답지 적재·검산
#       → 같은 날짜로 다시 실행(완료된 JobInstance라 거절돼야 한다) → 메타만 지우고 강제 재실행 → 결과 지문 비교
# 결과: data-gen/results/reconcile-<시각>/summary.md (git 제외)
param(
    [string]$Date = '2026-11-30',
    [string]$Database = 'ticket_gen',
    [switch]$Once,
    [switch]$SkipBuild,
    [int]$ChunkSize = 0   # 0이면 application.yml 기본값. 1000 등으로 주면 reconciliation.chunk-size만 바꿔 비교
)
$jobArgs = @('--spring.profiles.active=docker,nightly')
if ($ChunkSize -gt 0) { $jobArgs += "--reconciliation.chunk-size=$ChunkSize" }

$OutputEncoding = New-Object System.Text.UTF8Encoding $false
[Console]::OutputEncoding = $OutputEncoding
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$resultDir = Join-Path $PSScriptRoot "results/reconcile-$stamp"
New-Item -ItemType Directory -Force $resultDir | Out-Null
$rootPassword = if ($env:MYSQL_ROOT_PASSWORD) { $env:MYSQL_ROOT_PASSWORD } else { 'root' }

function Write-Step([string]$text) { Write-Host "`n=== $(Get-Date -Format HH:mm:ss) $text" -ForegroundColor Cyan }

function Assert-Ok([string]$what) {
    if ($LASTEXITCODE -ne 0) { throw "$what 실패 (exit $LASTEXITCODE)" }
}

function Invoke-Sql([string]$sql) {
    $out = $sql | docker compose exec -T -e "MYSQL_PWD=$rootPassword" mysql mysql -uroot --default-character-set=utf8mb4 --table $Database
    Assert-Ok "SQL"
    return ($out -join "`n")
}

function Invoke-Job([string]$label) {
    Write-Step "[$label] nightlySettlementJob targetDate=$Date ($Database)"
    $sw = [Diagnostics.Stopwatch]::StartNew()
    docker compose run --rm --no-deps -e "DB_NAME=$Database" settlement-batch `
        @jobArgs "targetDate=$Date" 2>&1 |
        Tee-Object -FilePath (Join-Path $resultDir "$label-job.log") |
        Select-String -Pattern 'Step: \[|Job: \[|대사 |파티션|ERROR|Exception' | ForEach-Object { Write-Host $_ }
    $exit = $LASTEXITCODE
    $sw.Stop()
    return [pscustomobject]@{ Exit = $exit; Seconds = [math]::Round($sw.Elapsed.TotalSeconds, 1) }
}

# 마지막 nightlySettlementJob 실행의 Step별 시간·건수
$stepsSql = @"
SELECT s.STEP_NAME AS step, s.STATUS AS status, s.READ_COUNT AS read_count, s.WRITE_COUNT AS write_count,
       s.COMMIT_COUNT AS commits, ROUND(TIMESTAMPDIFF(MICROSECOND, s.START_TIME, s.END_TIME) / 1e6, 1) AS seconds,
       ROUND(s.READ_COUNT / NULLIF(TIMESTAMPDIFF(MICROSECOND, s.START_TIME, s.END_TIME) / 1e6, 0)) AS read_per_sec
  FROM BATCH_STEP_EXECUTION s
 WHERE s.JOB_EXECUTION_ID = (SELECT MAX(e.JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION e
                               JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID
                              WHERE i.JOB_NAME = 'nightlySettlementJob')
 ORDER BY s.STEP_EXECUTION_ID;
SELECT e.JOB_EXECUTION_ID AS execution, e.STATUS AS status, e.EXIT_CODE AS exit_code,
       ROUND(TIMESTAMPDIFF(MICROSECOND, e.START_TIME, e.END_TIME) / 1e6, 1) AS job_seconds
  FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID
 WHERE i.JOB_NAME = 'nightlySettlementJob' ORDER BY e.JOB_EXECUTION_ID;
"@

$fingerprintSql = @"
SELECT (SELECT COUNT(*) FROM reconciliation_result WHERE settle_date = '$Date') AS results,
       (SELECT BIT_XOR(CRC32(CONCAT_WS('|', pg_tx_id, IFNULL(payment_id, ''), result_type, IFNULL(our_amount, ''),
               IFNULL(pg_amount, ''), IFNULL(our_status, ''), IFNULL(pg_status, ''), IFNULL(detail, ''))))
          FROM reconciliation_result WHERE settle_date = '$Date') AS result_checksum,
       (SELECT COUNT(*) FROM pg_transaction WHERE settle_date = '$Date') AS pg_rows,
       (SELECT BIT_XOR(CRC32(CONCAT_WS('|', pg_tx_id, order_id, tx_type, IFNULL(cancel_tx_id, ''), amount, pg_fee, tx_at)))
          FROM pg_transaction WHERE settle_date = '$Date') AS pg_checksum;
SELECT result_type, COUNT(*) AS n FROM reconciliation_result WHERE settle_date = '$Date' GROUP BY result_type ORDER BY result_type;
"@

# Batch 메타에서 nightlySettlementJob만 지운다(운영자가 강제로 다시 돌리는 상황). dataGenerationJob 기록은 남긴다
$deleteMetaSql = @"
CREATE TEMPORARY TABLE nightly_exec AS
SELECT e.JOB_EXECUTION_ID AS id FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID
 WHERE i.JOB_NAME = 'nightlySettlementJob';
DELETE c FROM BATCH_STEP_EXECUTION_CONTEXT c JOIN BATCH_STEP_EXECUTION s ON s.STEP_EXECUTION_ID = c.STEP_EXECUTION_ID
 WHERE s.JOB_EXECUTION_ID IN (SELECT id FROM nightly_exec);
DELETE FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID IN (SELECT id FROM nightly_exec);
DELETE FROM BATCH_JOB_EXECUTION_CONTEXT WHERE JOB_EXECUTION_ID IN (SELECT id FROM nightly_exec);
DELETE FROM BATCH_JOB_EXECUTION_PARAMS WHERE JOB_EXECUTION_ID IN (SELECT id FROM nightly_exec);
DELETE FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID IN (SELECT id FROM nightly_exec);
DELETE FROM BATCH_JOB_INSTANCE WHERE JOB_NAME = 'nightlySettlementJob';
"@

$innodbSql = @"
SELECT VARIABLE_NAME AS name, VARIABLE_VALUE AS value FROM performance_schema.global_status
 WHERE VARIABLE_NAME IN ('Innodb_buffer_pool_reads', 'Innodb_buffer_pool_read_requests', 'Innodb_data_fsyncs',
                         'Innodb_os_log_fsyncs', 'Innodb_rows_inserted', 'Innodb_rows_updated', 'Innodb_rows_read',
                         'Innodb_row_lock_waits', 'Innodb_deadlocks', 'Com_insert', 'Com_select')
 ORDER BY VARIABLE_NAME;
"@

if (-not $SkipBuild) {
    Write-Step '이미지 빌드 (settlement-batch)'
    docker compose build settlement-batch
    Assert-Ok 'docker compose build'
}
docker compose up -d mysql | Out-Null

$settings = Invoke-Sql @"
SELECT @@version AS version, ROUND(@@innodb_buffer_pool_size / 1048576) AS buffer_pool_mb,
       ROUND(@@innodb_redo_log_capacity / 1048576) AS redo_log_mb, @@innodb_flush_log_at_trx_commit AS flush_log_at_commit,
       @@transaction_isolation AS isolation;
SELECT (SELECT COUNT(*) FROM payment) AS payments, (SELECT COUNT(*) FROM payment WHERE approved_at >= '$Date' AND approved_at < '$Date' + INTERVAL 1 DAY) AS approved_on_date;
"@
Write-Host $settings

Write-Step '이전 대사 결과와 nightlySettlementJob 메타 지우기'
# V6 전이면 Flyway가 Job 시작 때 적용한다. 그 전에는 테이블이 V2 모양이라 TRUNCATE만 한다
Invoke-Sql "TRUNCATE TABLE reconciliation_result; TRUNCATE TABLE pg_transaction; $deleteMetaSql" | Out-Null

$before = Invoke-Sql $innodbSql
$first = Invoke-Job 'first'
Assert-Ok 'nightlySettlementJob 1회차'
$after = Invoke-Sql $innodbSql
$firstSteps = Invoke-Sql $stepsSql
$firstFingerprint = Invoke-Sql $fingerprintSql
Write-Host $firstSteps

Write-Step '정답지 적재·검산'
$answerKey = "data/pg-files/answer-key/pg-answer-key-$Date.csv"
$summaryJson = Get-Content "data/pg-files/answer-key/pg-answer-key-$Date.summary.json" -Raw | ConvertFrom-Json
docker cp $answerKey "ticket-rush-mysql:/var/lib/mysql-files/answer-key.csv" | Out-Null
Assert-Ok 'docker cp'
Invoke-Sql ((Get-Content (Join-Path $PSScriptRoot 'answer-key-table.sql') -Raw -Encoding UTF8) + @"

LOAD DATA INFILE '/var/lib/mysql-files/answer-key.csv' INTO TABLE answer_key
  CHARACTER SET utf8mb4 FIELDS TERMINATED BY ',' LINES TERMINATED BY '\n' IGNORE 1 LINES
  (result_type, pg_tx_id, order_id, @our_amount, @pg_amount, our_status, pg_status)
  SET our_amount = NULLIF(@our_amount, ''), pg_amount = NULLIF(@pg_amount, '');
"@) | Out-Null
$check = Invoke-Sql ("SET @settle_date = '$Date'; SET @expected_matched = $($summaryJson.counts.MATCHED);`n" +
    (Get-Content (Join-Path $PSScriptRoot 'reconciliation-check.sql') -Raw -Encoding UTF8) + ';')
Write-Host $check
$checkPassed = $check -cnotmatch '\bDIFF\b'
Write-Host "정답지와 같음: $checkPassed" -ForegroundColor ($(if ($checkPassed) { 'Green' } else { 'Red' }))

$rerunText = ''
if (-not $Once) {
    Write-Step '같은 날짜로 다시 실행 (완료된 JobInstance → 거절돼야 한다)'
    $second = Invoke-Job 'second'
    $secondFingerprint = Invoke-Sql $fingerprintSql
    $rejected = $second.Exit -ne 0 -and (Select-String -Path (Join-Path $resultDir 'second-job.log') -Pattern 'JobInstanceAlreadyCompleteException' -Quiet)

    Write-Step 'Batch 메타만 지우고 강제 재실행 (적재·대사가 모두 덮어쓰기로 다시 돈다)'
    Invoke-Sql $deleteMetaSql | Out-Null
    $third = Invoke-Job 'forced'
    Assert-Ok 'nightlySettlementJob 강제 재실행'
    $thirdSteps = Invoke-Sql $stepsSql
    $thirdFingerprint = Invoke-Sql $fingerprintSql
    $sameAfterSecond = $secondFingerprint -eq $firstFingerprint
    $sameAfterForced = $thirdFingerprint -eq $firstFingerprint
    Write-Host "재실행 거절: $rejected, 결과 같음(거절 후): $sameAfterSecond, 결과 같음(강제 재실행 후): $sameAfterForced"
    $rerunText = @"
## 같은 날짜로 다시 실행

- 2회차(같은 targetDate): 종료 코드 $($second.Exit), JobInstanceAlreadyCompleteException으로 거절: **$rejected**, 결과 지문 그대로: **$sameAfterSecond**
- 3회차(Batch 메타를 지우고 강제 재실행): 컨테이너 $($third.Seconds)초, 결과 지문 그대로: **$sameAfterForced**

### 3회차 Step
``````
$thirdSteps
``````

### 3회차 지문
``````
$thirdFingerprint
``````
"@
}

@"
# 대사 $stamp

targetDate=$Date, DB=$Database

``````
$settings
``````

## 1회차

컨테이너 시작~종료: $($first.Seconds)초

### Step
``````
$firstSteps
``````

### 결과 지문
``````
$firstFingerprint
``````

### InnoDB 카운터 (전 → 후)
``````
$before
---
$after
``````

## 정답지 검산 (reconciliation-check.sql)

정답지와 같음: **$checkPassed**

``````
$check
``````

$rerunText
"@ | Set-Content (Join-Path $resultDir 'summary.md') -Encoding UTF8
Write-Step "결과: $resultDir\summary.md"
