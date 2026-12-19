# 데이터 생성(5단계): dataGenerationJob으로 하루치 데이터를 만들고, mock-pg로 PG 거래 파일·정답지를 만든 뒤 시간·크기를 잰다.
#   .\data-gen\run-data-generation.ps1                            # 300만 건, 같은 시드로 두 번(ticket_gen, ticket_gen_b) 만들어 비교
#   .\data-gen\run-data-generation.ps1 -Count 30000 -Once         # 빠르게 확인(한 번만)
#
# 순서(회차마다): DB 다시 만들기 → settlement-batch 컨테이너로 작업 1회 실행(Flyway가 스키마 생성) → Step별 시간·건수
#                → 테이블 크기 → fingerprint.sql → mock-pg에 PG 파일 생성 요청 → 파일 해시
# 두 회차가 끝나면 compare.sql로 두 DB를 나란히 비교하고, CSV 파일 해시도 비교한다.
# 개발 데이터(ticket DB)는 건드리지 않는다.
param(
    [string]$Date = '2026-11-30',
    [long]$Seed = 42,
    [long]$Count = 3000000,
    # 호스트 포트. Windows가 8080대를 예약했으면 18081 (troubleshooting 4단계)
    [int]$PgPort = 18081,
    [switch]$Once,
    [switch]$SkipBuild
)

$OutputEncoding = New-Object System.Text.UTF8Encoding $false
[Console]::OutputEncoding = $OutputEncoding
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$resultDir = Join-Path $PSScriptRoot "results/$stamp"
New-Item -ItemType Directory -Force $resultDir | Out-Null
$rootPassword = if ($env:MYSQL_ROOT_PASSWORD) { $env:MYSQL_ROOT_PASSWORD } else { 'root' }
$env:MOCK_PG_PORT = "$PgPort"

function Write-Step([string]$text) { Write-Host "`n=== $(Get-Date -Format HH:mm:ss) $text" -ForegroundColor Cyan }

function Assert-Ok([string]$what) {
    if ($LASTEXITCODE -ne 0) { throw "$what 실패 (exit $LASTEXITCODE)" }
}

function Invoke-Sql([string]$sql, [string]$database) {
    $mysqlArgs = @('-uroot', '--default-character-set=utf8mb4', '--table')
    if ($database) { $mysqlArgs += $database }
    $out = $sql | docker compose exec -T -e "MYSQL_PWD=$rootPassword" mysql mysql @mysqlArgs
    Assert-Ok "SQL $database"
    return ($out -join "`n")
}

function Wait-Healthy([string]$url) {
    for ($i = 0; $i -lt 90; $i++) {
        try { if ((Invoke-RestMethod $url -TimeoutSec 2).status -eq 'UP') { return } } catch { }
        Start-Sleep -Seconds 2
    }
    throw "$url 이 3분 안에 UP이 되지 않았다"
}

function Get-BinlogBytes {
    [long]((docker compose exec -T mysql sh -c "du -cb /var/lib/mysql/binlog.0* | tail -1 | cut -f1") -join '')
}

function Get-FileHashes {
    $files = @(
        "data/exports/approved-payments-$Date.csv",
        "data/pg-files/answer-key/pg-answer-key-$Date.csv"
    )
    $d = [datetime]::Parse($Date)
    for ($i = 0; $i -le 3; $i++) { $files += "data/pg-files/pg-transactions-$($d.AddDays($i).ToString('yyyy-MM-dd')).csv" }
    $map = [ordered]@{}
    foreach ($f in $files) {
        if (Test-Path $f) {
            $item = Get-Item $f
            $map[$f] = "{0}  {1:N1}MB" -f (Get-FileHash $f -Algorithm SHA256).Hash.Substring(0, 16), ($item.Length / 1MB)
        }
    }
    return $map
}

function Invoke-Generation([string]$database) {
    Write-Step "[$database] DB 다시 만들기"
    Invoke-Sql "DROP DATABASE IF EXISTS $database; CREATE DATABASE $database; GRANT ALL PRIVILEGES ON $database.* TO 'ticket'@'%';" | Out-Null
    $binlogBefore = Get-BinlogBytes

    Write-Step "[$database] dataGenerationJob date=$Date seed=$Seed count=$Count"
    $sw = [Diagnostics.Stopwatch]::StartNew()
    docker compose run --rm --no-deps -e "DB_NAME=$database" settlement-batch `
        --spring.profiles.active=docker,generate `
        "date=$Date" "seed=$Seed" "count=$Count" 2>&1 | Tee-Object -FilePath (Join-Path $resultDir "$database-job.log") |
        Select-String -Pattern 'Step: \[|Job: \[|ERROR|Exception' | ForEach-Object { Write-Host $_ }
    Assert-Ok 'dataGenerationJob'
    $sw.Stop()
    $jobSeconds = [math]::Round($sw.Elapsed.TotalSeconds, 1)

    $steps = Invoke-Sql @"
SELECT STEP_NAME AS step, READ_COUNT AS read_count, WRITE_COUNT AS write_count, FILTER_COUNT AS filtered,
       COMMIT_COUNT AS commits, ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1e6, 1) AS seconds,
       ROUND(WRITE_COUNT / NULLIF(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1e6, 0)) AS rows_per_sec
  FROM BATCH_STEP_EXECUTION ORDER BY STEP_EXECUTION_ID;
SELECT ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1e6, 1) AS job_seconds, STATUS FROM BATCH_JOB_EXECUTION;
"@ $database
    # information_schema의 크기·행 수는 통계라 늦게 바뀐다. 재고 나서 읽는다
    Invoke-Sql "ANALYZE TABLE organizer, event, ticket_grade, member, reservation, payment, refund;" $database | Out-Null
    $sizes = Invoke-Sql @"
SELECT TABLE_NAME AS table_name, TABLE_ROWS AS approx_rows,
       ROUND(DATA_LENGTH / 1048576) AS data_mb, ROUND(INDEX_LENGTH / 1048576) AS index_mb,
       ROUND((DATA_LENGTH + INDEX_LENGTH) / 1048576) AS total_mb
  FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = '$database' AND TABLE_NAME IN ('organizer','event','ticket_grade','member','reservation','payment','refund')
 ORDER BY DATA_LENGTH + INDEX_LENGTH DESC;
"@
    $binlogMb = [math]::Round(((Get-BinlogBytes) - $binlogBefore) / 1MB)
    $du = (docker compose exec -T mysql sh -c "du -sh /var/lib/mysql/$database") + "  (DB 디렉터리)`nbinlog 증가: $binlogMb MB"
    $fingerprint = Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'fingerprint.sql') -Raw -Encoding UTF8) $database
    # 작업 안의 orphanCheckStep과 같은 SQL을 한 번 더 돌려 결과를 남긴다
    $orphans = Invoke-Sql (Get-Content (Join-Path $root 'settlement-batch/src/main/resources/generate/orphan-check.sql') -Raw -Encoding UTF8) $database

    Write-Step "[$database] PG 거래 파일·정답지 생성 (mock-pg)"
    $pgSw = [Diagnostics.Stopwatch]::StartNew()
    $summary = Invoke-RestMethod -Method Post "http://localhost:$PgPort/admin/pg-files?date=$Date&seed=$Seed&overwrite=true" -TimeoutSec 600
    $pgSw.Stop()
    $hashes = Get-FileHashes

    $text = @"
## $database

작업 전체(컨테이너 시작~종료): $jobSeconds 초, PG 파일 생성 요청: $([math]::Round($pgSw.Elapsed.TotalSeconds, 1)) 초 (생성기 자체 $($summary.elapsedMillis) ms)

### Step
``````
$steps
``````

### 크기
``````
$sizes
$du
``````

### 고아 행 (orphan-check.sql, 모두 0이어야 한다)
``````
$orphans
``````

### 지문 (fingerprint.sql)
``````
$fingerprint
``````

### PG 파일 요약
``````
$($summary | ConvertTo-Json -Depth 5)
``````

### 파일 해시 (SHA-256 앞 16자)
``````
$(($hashes.GetEnumerator() | ForEach-Object { "$($_.Key)  $($_.Value)" }) -join "`n")
``````
"@
    Write-Host $text
    return [pscustomobject]@{ Text = $text; Hashes = $hashes; Fingerprint = $fingerprint }
}

try {
    if (-not $SkipBuild) {
        Write-Step '이미지 빌드 (settlement-batch, mock-pg)'
        docker compose build settlement-batch mock-pg
        Assert-Ok 'docker compose build'
    }
    Write-Step "MySQL · mock-pg 기동 (mock-pg 포트 $PgPort)"
    docker compose up -d mysql
    Assert-Ok 'mysql up'
    docker compose up -d --no-deps --force-recreate mock-pg
    Assert-Ok 'mock-pg up'
    Wait-Healthy "http://localhost:$PgPort/actuator/health"

    $settings = Invoke-Sql @"
SELECT @@version AS version, ROUND(@@innodb_buffer_pool_size / 1048576) AS buffer_pool_mb,
       ROUND(@@innodb_redo_log_capacity / 1048576) AS redo_log_mb, @@innodb_flush_log_at_trx_commit AS flush_log_at_commit,
       @@log_bin AS log_bin, @@sync_binlog AS sync_binlog, @@innodb_doublewrite AS doublewrite,
       ROUND(@@max_allowed_packet / 1048576) AS max_packet_mb;
"@
    $limits = (docker inspect ticket-rush-mysql --format 'mysql: cpus={{.HostConfig.NanoCpus}} mem={{.HostConfig.Memory}}') +
        "`n" + (docker inspect ticket-rush-settlement-batch --format 'settlement-batch: cpus={{.HostConfig.NanoCpus}} mem={{.HostConfig.Memory}}')
    Write-Host $settings

    $runs = @(Invoke-Generation 'ticket_gen')
    if (-not $Once) { $runs += Invoke-Generation 'ticket_gen_b' }

    $compare = ''
    if (-not $Once) {
        Write-Step '재현성 비교 (compare.sql, 파일 해시)'
        $compare = Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'compare.sql') -Raw -Encoding UTF8)
        Write-Host $compare
        $sameFiles = ($runs[0].Hashes | ConvertTo-Json) -eq ($runs[1].Hashes | ConvertTo-Json)
        $sameDb = $compare -notmatch 'DIFF'
        Write-Host "DB 결과 같음: $sameDb, 파일 같음: $sameFiles" -ForegroundColor ($(if ($sameDb -and $sameFiles) { 'Green' } else { 'Red' }))
        $compare = "## 재현성`n`nDB 결과 같음: $sameDb, 파일 해시 같음: $sameFiles`n`n```````n$compare`n``````"
    }

    @"
# 데이터 생성 $stamp

date=$Date seed=$Seed count=$Count

``````
$settings
$limits
``````

$($runs.Text -join "`n`n")

$compare
"@ | Set-Content (Join-Path $resultDir 'summary.md') -Encoding UTF8
    Write-Step "결과: $resultDir\summary.md"
} finally {
    Remove-Item Env:MOCK_PG_PORT -ErrorAction SilentlyContinue
}
