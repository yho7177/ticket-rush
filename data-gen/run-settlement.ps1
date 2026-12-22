# 정산(7단계): 대사까지 포함한 야간 Job 전체를 재고 검산하거나, 저장된 대사 결과로 판매 Step만 조합을 바꿔 가며 잰다.
#   .\data-gen\run-settlement.ps1                                   # 결과를 비우고 Job 전체 1회 + 검산
#   .\data-gen\run-settlement.ps1 -SkipBuild -Full 3                # 3회
#   .\data-gen\run-settlement.ps1 -SkipBuild -SaleOnly 'partition:1:5000,multi-threaded:8:5000,partition:8:5000'
#       방식:grid-size(스레드 수):청크. 방식은 partition, multi-threaded, offset. 대사 결과가 이미 있어야 한다
#   -Rows 500000 : 판매 Step만 잴 때 대사 결과를 앞에서부터 이만큼만 남긴다(다시 늘리려면 -Full 1)
# 결과: data-gen/results/settle-<시각>/summary.tsv (git 제외)
param(
    [string]$Date = '2026-11-30',
    [string]$Database = 'ticket_gen',
    [int]$Full = 1,
    [string]$SaleOnly = '',
    [int]$Rows = 0,
    [int]$GridSize = 8,
    [int]$ChunkSize = 5000,
    [switch]$SkipBuild
)
$OutputEncoding = New-Object System.Text.UTF8Encoding $false
[Console]::OutputEncoding = $OutputEncoding
Set-Location (Split-Path -Parent $PSScriptRoot)
$resultDir = Join-Path $PSScriptRoot "results/settle-$(Get-Date -Format 'yyyyMMdd-HHmmss')"
New-Item -ItemType Directory -Force $resultDir | Out-Null
$summary = Join-Path $resultDir 'summary.tsv'
$rootPassword = if ($env:MYSQL_ROOT_PASSWORD) { $env:MYSQL_ROOT_PASSWORD } else { 'root' }

function Invoke-Sql([string]$sql, [string]$format = '--batch') {
    $out = $sql | docker compose exec -T -e "MYSQL_PWD=$rootPassword" mysql mysql -uroot --default-character-set=utf8mb4 $format $Database
    if ($LASTEXITCODE -ne 0) { throw 'SQL 실패' }
    return $out
}

function Add-Line([string]$line) {
    Write-Host $line
    [IO.File]::AppendAllText($summary, "$line`n", (New-Object System.Text.UTF8Encoding $false))
}

function Invoke-Job([string]$label, [string[]]$jobArgs) {
    # 파티션 16개까지 같은 조건으로 재려고 커넥션 풀을 20으로 고정한다(기본 10)
    docker compose run --rm --no-deps -e "DB_NAME=$Database" -e 'SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=20' settlement-batch `
        '--spring.profiles.active=docker,nightly' @jobArgs "targetDate=$Date" *> (Join-Path $resultDir "$label.log")
    if ($LASTEXITCODE -ne 0) { throw "$label 실패: $resultDir\$label.log" }
}

$lastExecution = "(SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION)"
$fingerprintSql = @"
SELECT CONCAT_WS(' ', COUNT(*), SUM(net_amount),
       BIT_XOR(CRC32(CONCAT_WS('|', settle_date, pg_tx_id, organizer_id, payment_id, line_type, gross_amount, platform_fee, pg_fee, net_amount)))) AS f
  FROM settlement_detail WHERE settle_date = '$Date';
"@
# 야간 Job의 기록만 지운다. dataGenerationJob 기록은 남긴다
$deleteMetaSql = @"
CREATE TEMPORARY TABLE old_exec AS
SELECT e.JOB_EXECUTION_ID AS id FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID
 WHERE i.JOB_NAME IN ('nightlySettlementJob', 'saleDetailJob');
DELETE c FROM BATCH_STEP_EXECUTION_CONTEXT c JOIN BATCH_STEP_EXECUTION s ON s.STEP_EXECUTION_ID = c.STEP_EXECUTION_ID
 WHERE s.JOB_EXECUTION_ID IN (SELECT id FROM old_exec);
DELETE FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID IN (SELECT id FROM old_exec);
DELETE FROM BATCH_JOB_EXECUTION_CONTEXT WHERE JOB_EXECUTION_ID IN (SELECT id FROM old_exec);
DELETE FROM BATCH_JOB_EXECUTION_PARAMS WHERE JOB_EXECUTION_ID IN (SELECT id FROM old_exec);
DELETE FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID IN (SELECT id FROM old_exec);
DELETE FROM BATCH_JOB_INSTANCE WHERE JOB_NAME IN ('nightlySettlementJob', 'saleDetailJob');
"@

if (-not $SkipBuild) {
    docker compose build settlement-batch
    if ($LASTEXITCODE -ne 0) { throw '이미지 빌드 실패' }
}

if ($SaleOnly) {
    if ($Rows -gt 0) {
        # 거래 번호 순으로 앞에서부터 MATCHED를 $Rows건만 남긴다
        Invoke-Sql @"
SET @last = (SELECT pg_tx_id FROM reconciliation_result WHERE settle_date = '$Date' AND result_type = 'MATCHED' ORDER BY pg_tx_id LIMIT 1 OFFSET $($Rows - 1));
CREATE TABLE reconciliation_result_keep LIKE reconciliation_result;
INSERT INTO reconciliation_result_keep SELECT * FROM reconciliation_result WHERE settle_date = '$Date' AND pg_tx_id <= @last;
TRUNCATE TABLE reconciliation_result;
INSERT INTO reconciliation_result SELECT * FROM reconciliation_result_keep;
DROP TABLE reconciliation_result_keep;
ANALYZE TABLE reconciliation_result;
"@ | Out-Null
    }
    Add-Line "mode`tgrid`tchunk`trows`tseconds`tper_sec`tfingerprint"
    foreach ($run in $SaleOnly -split ',') {
        $mode, $grid, $chunk = $run -split ':'
        Invoke-Sql "TRUNCATE TABLE settlement_detail; DELETE FROM batch_skip_log WHERE settle_date = '$Date';" | Out-Null
        Invoke-Job "$mode-$grid-$chunk-$(Get-Date -Format HHmmss)" @('--spring.batch.job.name=saleDetailJob', "--settlement.experiment=$mode",
            "--settlement.grid-size=$grid", "--settlement.chunk-size=$chunk", "run=$(Get-Date -Format yyyyMMddHHmmss)")
        $r = (Invoke-Sql @"
SELECT WRITE_COUNT, ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1e6, 1),
       ROUND(WRITE_COUNT / (TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1e6))
  FROM BATCH_STEP_EXECUTION WHERE STEP_NAME = 'saleDetailStep' AND JOB_EXECUTION_ID = $lastExecution;
"@)[1]
        Add-Line "$mode`t$grid`t$chunk`t$r`t$((Invoke-Sql $fingerprintSql)[1])"
    }
} else {
    for ($i = 1; $i -le $Full; $i++) {
        Invoke-Sql @"
TRUNCATE TABLE settlement; TRUNCATE TABLE settlement_detail; TRUNCATE TABLE batch_skip_log;
TRUNCATE TABLE reconciliation_result; TRUNCATE TABLE pg_transaction; $deleteMetaSql
"@ | Out-Null
        Invoke-Job "full-$i" @("--settlement.grid-size=$GridSize", "--settlement.chunk-size=$ChunkSize")
        (Invoke-Sql @"
SELECT STEP_NAME AS step, WRITE_COUNT AS writes, ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, COALESCE(END_TIME, NOW(6))) / 1e6, 1) AS seconds
  FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = $lastExecution AND STEP_NAME NOT LIKE '%:%' ORDER BY STEP_EXECUTION_ID;
SELECT 'JOB' AS step, '' AS writes, ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1e6, 1) AS seconds
  FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = $lastExecution;
"@) | ForEach-Object { Add-Line "full-$i`t$_" }
        Select-String -Path (Join-Path $resultDir "full-$i.log") -Pattern '\[정산' -Encoding UTF8 | ForEach-Object { Add-Line ($_.Line -replace '^.*?\[정산', '[정산') }
        Add-Line "full-$i`tfingerprint`t$((Invoke-Sql $fingerprintSql)[1])"
        $sw = [Diagnostics.Stopwatch]::StartNew()
        $check = Invoke-Sql ("SET @settle_date = '$Date';`n" + (Get-Content (Join-Path $PSScriptRoot 'settlement-check.sql') -Raw -Encoding UTF8)) '--table'
        $check | ForEach-Object { Add-Line $_ }
        $passed = -not ($check -match "\bDIFF\b")
        Add-Line "full-$i`t검산 통과`t$passed`t$([math]::Round($sw.Elapsed.TotalSeconds, 1))초"
    }
}
Write-Host "결과: $summary"
