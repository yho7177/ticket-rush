# 지속 부하(4단계): 예매·결제·환불·취소·이탈을 섞어 흘리고, 끝난 뒤 재고·결제·PG 거래가 맞는지 본다.
#   .\load-test\run-sustained.ps1                         # 15건/초 × 10분, 재고 3,000
#   .\load-test\run-sustained.ps1 -Duration 1m -SkipBuild # 빠르게 확인
#
# 순서: DB·Redis 초기화 → mock-pg·ticketing-api 재시작(결제 기한 짧게) → k6 sustained.js
#       → 만료·결제 복구가 다 돌 때까지 대기 → verify.sql, verify-payments.sql, Redis, 재고 검사 API, PG CSV 비교
# mock-pg는 거래 원장을 메모리에 두므로 재시작해서 비운다(새 DB의 예매 id가 1부터 다시 시작해 주문 번호가 겹치기 때문).
# 부하 테스트는 별도 DB(ticket_load)와 Redis 1번 DB를 쓴다.
param(
    [int]$Rate = 15,
    [string]$Duration = '10m',
    [int]$Stock = 3000,
    [string]$PaymentTimeout = '1m',
    [string]$ExpiryInterval = '10s',
    [int]$PoolSize = 30,
    [string]$AppCpus = '2.0',
    [int]$SettleTimeoutSec = 300,
    # 호스트 포트. Windows가 8080대를 예약했으면 -ApiPort 18080 -PgPort 18081
    [int]$ApiPort = 8080,
    [int]$PgPort = 8081,
    [switch]$SkipBuild
)

$OutputEncoding = New-Object System.Text.UTF8Encoding $false
[Console]::OutputEncoding = $OutputEncoding
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$resultDir = "results/sustained-$stamp"
New-Item -ItemType Directory -Force (Join-Path $PSScriptRoot $resultDir) | Out-Null
$rootPassword = if ($env:MYSQL_ROOT_PASSWORD) { $env:MYSQL_ROOT_PASSWORD } else { 'root' }
$pgDir = Join-Path $root 'data/pg-files'
$api = "http://localhost:$ApiPort"
$paymentTimeoutSec = if ($PaymentTimeout -match '^(\d+)m$') { [int]$Matches[1] * 60 } elseif ($PaymentTimeout -match '^(\d+)s$') { [int]$Matches[1] } else { throw "PaymentTimeout 형식은 90s, 1m: $PaymentTimeout" }
$env:TICKETING_API_PORT = "$ApiPort"
$env:MOCK_PG_PORT = "$PgPort"

function Write-Step([string]$text) { Write-Host "`n=== $(Get-Date -Format HH:mm:ss) $text" -ForegroundColor Cyan }

function Assert-Ok([string]$what) {
    if ($LASTEXITCODE -ne 0) { throw "$what 실패 (exit $LASTEXITCODE)" }
}

function Invoke-Sql([string]$sql, [string]$database) {
    $mysqlArgs = @('-uroot', '--default-character-set=utf8mb4', '--table')
    if ($database) { $mysqlArgs += $database }
    $sql | docker compose exec -T -e "MYSQL_PWD=$rootPassword" mysql mysql @mysqlArgs
    Assert-Ok "SQL $database"
}

# SQL 파일 결과의 마지막 행을 { 열 이름: 값 }으로
function Get-SqlRow([string]$file, [long]$eventId) {
    $sql = "SET @event_id = $eventId;`n" + (Get-Content (Join-Path $PSScriptRoot $file) -Raw -Encoding UTF8)
    $lines = @($sql | docker compose exec -T -e "MYSQL_PWD=$rootPassword" mysql mysql -uroot -B ticket_load)
    Assert-Ok $file
    $names = $lines[0] -split "`t"
    $values = $lines[-1] -split "`t"
    $row = [ordered]@{}
    for ($i = 0; $i -lt $names.Count; $i++) { $row[$names[$i]] = $values[$i] }
    return [pscustomobject]$row
}

function Wait-Healthy([string]$url) {
    for ($i = 0; $i -lt 90; $i++) {
        try { if ((Invoke-RestMethod $url -TimeoutSec 2).status -eq 'UP') { return } } catch { }
        Start-Sleep -Seconds 2
    }
    throw "$url 이 3분 안에 UP이 되지 않았다"
}

# 날짜별 CSV의 줄 수(헤더 빼고). 실행 전후 차이로 이번 실행의 거래만 본다
function Get-PgFileLines {
    $map = @{}
    if (Test-Path $pgDir) {
        foreach ($f in Get-ChildItem $pgDir -Filter 'pg-transactions-*.csv') {
            $map[$f.Name] = @(Get-Content $f.FullName -Encoding UTF8)
        }
    }
    return $map
}

function Get-NewPgRows($before) {
    $rows = @()
    foreach ($f in Get-ChildItem $pgDir -Filter 'pg-transactions-*.csv' -ErrorAction SilentlyContinue) {
        $lines = @(Get-Content $f.FullName -Encoding UTF8)
        $skip = if ($before.ContainsKey($f.Name)) { $before[$f.Name].Count } else { 1 }
        if ($skip -lt 1) { $skip = 1 }
        foreach ($l in ($lines | Select-Object -Skip $skip)) {
            $c = $l -split ','
            $rows += [pscustomobject]@{ PgTxId = $c[0]; Type = $c[1]; OrderId = [long]$c[3]; Amount = [long]$c[4] }
        }
    }
    return $rows
}

# ticketing-api /actuator/prometheus에서 이름이 같은 카운터를 { 태그: 값 }으로
function Get-AppCounters([string]$name) {
    $map = [ordered]@{}
    try {
        $text = Invoke-RestMethod $api/actuator/prometheus -TimeoutSec 5
        foreach ($l in ($text -split "`n")) {
            if ($l -match "^$name\{(.*)\} ([0-9.eE+]+)$") {
                $tags = ($Matches[1] -split ',' | Where-Object { $_ -notmatch '^application=' }) -join ','
                $map[$tags] = [double]$Matches[2]
            }
        }
    } catch { }
    return $map
}

if (-not $SkipBuild) {
    Write-Step 'ticketing-api, mock-pg 이미지 빌드'
    docker compose build ticketing-api mock-pg
    Assert-Ok 'docker compose build'
}
Write-Step '인프라 기동 (mysql, redis, prometheus, grafana)'
docker compose up -d mysql redis prometheus grafana
Assert-Ok 'docker compose up'

Write-Step 'DB·Redis 초기화'
Invoke-Sql "DROP DATABASE IF EXISTS ticket_load; CREATE DATABASE ticket_load; GRANT ALL PRIVILEGES ON ticket_load.* TO 'ticket'@'%';"
docker compose exec -T redis redis-cli -n 1 FLUSHDB | Out-Null

$env:TICKETING_DB_NAME = 'ticket_load'
$env:TICKETING_REDIS_DB = '1'
$env:TICKETING_DB_POOL_SIZE = "$PoolSize"
$env:TICKETING_API_CPUS = $AppCpus
$env:TICKETING_PAYMENT_TIMEOUT = $PaymentTimeout
$env:TICKETING_EXPIRY_INTERVAL = $ExpiryInterval

try {
    Write-Step "mock-pg·ticketing-api 재시작 (결제 기한 $PaymentTimeout, 만료 주기 $ExpiryInterval)"
    docker compose up -d --no-deps --force-recreate mock-pg ticketing-api
    Assert-Ok '앱 재시작'
    Wait-Healthy "http://localhost:$PgPort/actuator/health"
    Wait-Healthy "$api/actuator/health"
    Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'seed.sql') -Raw -Encoding UTF8) 'ticket_load'
    $pgBefore = Get-PgFileLines

    Write-Step "k6 sustained.js ($Rate 건/초 × $Duration, 재고 $Stock)"
    $resultFile = "$resultDir/k6.json"
    docker compose --profile load run --rm --no-deps -e "RATE=$Rate" -e "DURATION=$Duration" -e "STOCK=$Stock" -e "PAYMENT_TIMEOUT_SEC=$paymentTimeoutSec" `
        -e "RESULT_FILE=$resultFile" k6 run --quiet -o experimental-prometheus-rw --tag "testid=sustained-$stamp" /scripts/sustained.js
    $k6Exit = $LASTEXITCODE
    $k6Path = Join-Path $PSScriptRoot $resultFile
    if (-not (Test-Path $k6Path)) { throw "k6 결과 파일이 없다 (exit $k6Exit)" }
    $k6 = Get-Content $k6Path -Raw -Encoding UTF8 | ConvertFrom-Json

    Write-Step "만료·결제 복구가 끝나기를 기다림 (최대 $SettleTimeoutSec 초)"
    $settleStart = Get-Date
    while ($true) {
        $v = Get-SqlRow 'verify.sql' $k6.eventId
        $p = Get-SqlRow 'verify-payments.sql' $k6.eventId
        $waited = [int]((Get-Date) - $settleStart).TotalSeconds
        Write-Host "  $waited 초: 결제 대기 예매 $($v.pending), READY 결제 $($p.payments_ready), 예매 죽은 승인 결제 $($p.approved_on_dead)"
        if ([int]$v.pending -eq 0 -and [int]$p.payments_ready -eq 0 -and [int]$p.approved_on_dead -eq 0) { break }
        if ($waited -ge $SettleTimeoutSec) { Write-Warning '대기 시간 초과: 남은 건이 있는 채로 검증한다'; break }
        Start-Sleep -Seconds 10
    }

    Write-Step '검증'
    $redis = [int]((docker compose exec -T redis redis-cli -n 1 GET "stock:$($k6.gradeId)") | Select-Object -First 1)
    $stockCheck = Invoke-RestMethod "$api/api/admin/events/$($k6.eventId)/stock"
    $pgRows = @(Get-NewPgRows $pgBefore)
    $pgApprove = @($pgRows | Where-Object Type -eq 'APPROVE')
    $pgCancel = @($pgRows | Where-Object Type -eq 'CANCEL')
    $pgNet = ($pgApprove | Measure-Object Amount -Sum).Sum - ($pgCancel | Measure-Object Amount -Sum).Sum
    $paymentCounters = Get-AppCounters 'ticketing_payment_results_total'

    $checks = [ordered]@{
        '초과 판매 0' = [int]$v.oversold -eq 0
        '중복 회원 0' = [int]$v.duplicate_members -eq 0
        'DB 판매 수량 = 판매 중 예매 수량' = [int]$v.sold_minus_reserved -eq 0
        'DB 남은 수량 = Redis' = [int]$v.db_remaining -eq $redis
        '재고 검사 API consistent' = [bool]$stockCheck[0].consistent
        '결제 대기 예매 0 (모두 확정·만료·취소)' = [int]$v.pending -eq 0
        'READY 결제 0' = [int]$p.payments_ready -eq 0
        '확정 예매 = 승인 결제' = [int]$p.confirmed_without_approved -eq 0 -and [int]$p.approved -eq [int]$v.confirmed
        '예매 죽은 승인 결제 0' = [int]$p.approved_on_dead -eq 0
        '취소 결제의 확정 예매 0' = [int]$p.cancelled_on_confirmed -eq 0
        '환불 정합(살아 있는 예매·금액·중복)' = [int]$p.refund_on_live -eq 0 -and [int]$p.refund_amount_mismatch -eq 0 -and [int]$p.duplicate_refunds -eq 0
        'PG 승인 건수 = 우리 승인 기록' = $pgApprove.Count -eq [int]$p.pg_approve_expected
        'PG 취소 건수 = 우리 취소 기록' = $pgCancel.Count -eq [int]$p.pg_cancel_expected
        'PG 순매출 = 승인 결제 합계' = $pgNet -eq [long]$p.net_amount
    }
    $checks.GetEnumerator() | ForEach-Object { Write-Host ("  [{0}] {1}" -f ($(if ($_.Value) { 'OK' } else { 'FAIL' })), $_.Key) }

    $report = [ordered]@{
        stamp = $stamp; rate = $Rate; duration = $Duration; stock = $Stock; paymentTimeout = $PaymentTimeout
        k6Exit = $k6Exit; k6 = $k6; verify = $v; payments = $p; redisRemaining = $redis; stockCheck = $stockCheck
        pg = [ordered]@{ approve = $pgApprove.Count; cancel = $pgCancel.Count; net = $pgNet }
        paymentCounters = $paymentCounters; checks = $checks
    }
    $report | ConvertTo-Json -Depth 6 | Set-Content (Join-Path $PSScriptRoot "$resultDir/report.json") -Encoding UTF8

    $md = @("# 지속 부하 $stamp", '',
        "$Rate 건/초 × $Duration, 재고 $Stock, 결제 기한 $PaymentTimeout, 만료 주기 $ExpiryInterval, 앱 CPU $AppCpus, 커넥션 풀 $PoolSize", '',
        '## 검증', '', '| 항목 | 결과 |', '|---|---|')
    foreach ($c in $checks.GetEnumerator()) { $md += "| $($c.Key) | $(if ($c.Value) { 'OK' } else { '**FAIL**' }) |" }
    $md += @('', '## 수치', '',
        "- k6: 반복 $($k6.iterations), 버린 반복 $($k6.droppedIterations), HTTP 실패율 $($k6.httpFailedRate)",
        "- 단계별 결과: ``$($k6.results | ConvertTo-Json -Compress -Depth 4)``",
        "- 지연(ms): ``$($k6.latencyMs | ConvertTo-Json -Compress -Depth 4)``",
        "- 재고: 총 $($v.total), DB 남은 $($v.db_remaining), Redis $redis, 판매 중 예매 $($v.reserved_quantity) (확정 $($v.confirmed), 만료 $($v.expired), 취소 $($v.cancelled))",
        "- 결제: 승인 $($p.approved), 실패 $($p.failed), 환불 $($p.refunded), 자동 취소 $($p.auto_cancelled), 승인 금액 $($p.net_amount)",
        "- PG CSV: APPROVE $($pgApprove.Count), CANCEL $($pgCancel.Count), 순매출 $pgNet",
        "- 앱 결제 카운터: ``$($paymentCounters | ConvertTo-Json -Compress)``",
        "- 마무리 대기: $waited 초")
    $summaryPath = Join-Path $PSScriptRoot "$resultDir/summary.md"
    $md | Set-Content $summaryPath -Encoding UTF8
    Write-Step "요약: $summaryPath"
    $md | Write-Host
} finally {
    Write-Step '앱을 개발 설정으로 되돌림'
    Remove-Item Env:TICKETING_DB_NAME, Env:TICKETING_REDIS_DB, Env:TICKETING_DB_POOL_SIZE, Env:TICKETING_API_CPUS, `
        Env:TICKETING_PAYMENT_TIMEOUT, Env:TICKETING_EXPIRY_INTERVAL -ErrorAction SilentlyContinue
    # 포트는 이번 실행 값 그대로 둔다(기본 포트가 막혀 있으면 되돌려도 뜨지 않는다)
    docker compose up -d --no-deps --force-recreate ticketing-api mock-pg
}
