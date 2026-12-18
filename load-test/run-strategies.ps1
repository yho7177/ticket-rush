# 재고 차감 전략 5개를 같은 순서로 측정한다.
#   전략마다: DB·Redis 초기화 → 앱 재시작(전략 교체) → 워밍업 → 측정 N회 → 따닥 1회
#   끝나면 전략별 중앙값을 results/<시각>/summary.md에 쓰고, 앱을 개발 설정(ticket DB, conditional)으로 되돌린다.
#
#   .\load-test\run-strategies.ps1                                  # 전부, 1만 VU, 재고 1,000, 3회
#   .\load-test\run-strategies.ps1 -Strategies conditional -Runs 1  # 하나만 빠르게
#
# 부하 테스트는 별도 DB(ticket_load)와 Redis 1번 DB를 쓴다. 개발 데이터(ticket, Redis 0번)는 건드리지 않는다.
param(
    [string[]]$Strategies = @('pessimistic', 'optimistic', 'conditional', 'redisson', 'redis-lua'),
    [int]$Vus = 10000,
    [int]$Stock = 1000,
    [int]$Runs = 3,
    [int]$WarmupVus = 10000,
    [int]$PoolSize = 30,
    [string]$AppCpus = '2.0',
    [int]$DoubleClickVus = 500,
    [switch]$SkipBuild
)

$OutputEncoding = New-Object System.Text.UTF8Encoding $false
[Console]::OutputEncoding = $OutputEncoding
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$resultDir = "results/$stamp"
New-Item -ItemType Directory -Force (Join-Path $PSScriptRoot $resultDir) | Out-Null
$rootPassword = if ($env:MYSQL_ROOT_PASSWORD) { $env:MYSQL_ROOT_PASSWORD } else { 'root' }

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

function Invoke-Redis([string[]]$redisArgs) {
    docker compose exec -T redis redis-cli -n 1 @redisArgs
}

function Wait-Healthy {
    for ($i = 0; $i -lt 90; $i++) {
        try {
            if ((Invoke-RestMethod http://localhost:8080/actuator/health -TimeoutSec 2).status -eq 'UP') { return }
        } catch { }
        Start-Sleep -Seconds 2
    }
    throw 'ticketing-api가 3분 안에 UP이 되지 않았다'
}

function Invoke-K6([string]$script, [string]$strategy, [int]$vus, [string]$resultFile, [string]$testId, [hashtable]$extra = @{}) {
    $envArgs = @('-e', "VUS=$vus", '-e', "STRATEGY=$strategy", '-e', "RESULT_FILE=$resultFile")
    foreach ($k in $extra.Keys) { $envArgs += @('-e', "$k=$($extra[$k])") }
    docker compose --profile load run --rm --no-deps @envArgs k6 run --quiet `
        -o experimental-prometheus-rw --tag "testid=$testId" --tag "strategy=$strategy" "/scripts/$script"
    $code = $LASTEXITCODE
    $path = Join-Path $PSScriptRoot $resultFile
    if (-not (Test-Path $path)) { throw "k6 결과 파일이 없다: $path (exit $code)" }
    return [pscustomobject]@{ ExitCode = $code; Summary = (Get-Content $path -Raw -Encoding UTF8 | ConvertFrom-Json) }
}

function Get-Verification([long]$eventId, [long]$gradeId) {
    $sql = "SET @event_id = $eventId;`n" + (Get-Content (Join-Path $PSScriptRoot 'verify.sql') -Raw -Encoding UTF8)
    $rows = $sql | docker compose exec -T -e "MYSQL_PWD=$rootPassword" mysql mysql -uroot -N -B ticket_load
    Assert-Ok 'verify.sql'
    $cols = ($rows | Select-Object -Last 1) -split "`t"
    $redis = (Invoke-Redis @('GET', "stock:$gradeId")) | Select-Object -First 1
    return [pscustomobject]@{
        Total = [int]$cols[1]; DbRemaining = [int]$cols[2]; Sold = [int]$cols[3]; Reservations = [int]$cols[4]
        Oversold = [int]$cols[7]; DuplicateMembers = [int]$cols[8]; SoldMinusReserved = [int]$cols[9]
        RedisRemaining = [int]$redis
    }
}

# InnoDB 행 락 대기 누적값 (회차 전후 차이를 본다)
function Get-RowLocks {
    $lines = "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits', 'Innodb_row_lock_time');" |
        docker compose exec -T -e "MYSQL_PWD=$rootPassword" mysql mysql -uroot -N -B
    $map = @{}
    foreach ($l in $lines) { $kv = $l -split "`t"; $map[$kv[0]] = [long]$kv[1] }
    return $map
}

# 측정 중 컨테이너 CPU를 1초마다 기록한다 (100% = 코어 1개)
function Start-StatsSampler {
    Start-Job -ScriptBlock {
        while ($true) { docker stats --no-stream --format '{{.Name}},{{.CPUPerc}}' ticket-rush-mysql ticket-rush-ticketing-api }
    }
}

function Stop-StatsSampler($job) {
    Stop-Job $job
    $lines = Receive-Job $job
    Remove-Job $job
    $max = @{ 'ticket-rush-mysql' = 0.0; 'ticket-rush-ticketing-api' = 0.0 }
    foreach ($l in $lines) {
        $parts = "$l" -split ','
        if ($parts.Count -eq 2 -and $max.ContainsKey($parts[0])) {
            $v = [double]($parts[1].TrimEnd('%'))
            if ($v -gt $max[$parts[0]]) { $max[$parts[0]] = $v }
        }
    }
    return $max
}

function Get-PromMax([string]$expr, [int]$seconds) {
    try {
        $q = "max(max_over_time($expr[$($seconds)s]))"
        $r = Invoke-RestMethod "http://localhost:9090/api/v1/query?query=$([uri]::EscapeDataString($q))"
        return [math]::Round([double]$r.data.result[0].value[1], 3)
    } catch { return $null }
}

function Get-Median([double[]]$values) {
    $sorted = $values | Sort-Object
    $n = $sorted.Count
    if ($n -eq 0) { return $null }
    if ($n % 2 -eq 1) { return $sorted[[int][math]::Floor($n / 2)] }
    return ($sorted[$n / 2 - 1] + $sorted[$n / 2]) / 2
}

if (-not $SkipBuild) {
    Write-Step 'ticketing-api 이미지 빌드'
    docker compose build ticketing-api
    Assert-Ok 'docker compose build'
}
Write-Step '인프라 기동 (mysql, redis, prometheus, grafana)'
docker compose up -d mysql redis prometheus grafana
Assert-Ok 'docker compose up'

$env:TICKETING_DB_NAME = 'ticket_load'
$env:TICKETING_REDIS_DB = '1'
$env:TICKETING_DB_POOL_SIZE = "$PoolSize"
$env:TICKETING_API_CPUS = $AppCpus
$rows = @()
$doubleClicks = @()

try {
    foreach ($strategy in $Strategies) {
        Write-Step "[$strategy] DB·Redis 초기화"
        Invoke-Sql "DROP DATABASE IF EXISTS ticket_load; CREATE DATABASE ticket_load; GRANT ALL PRIVILEGES ON ticket_load.* TO 'ticket'@'%';"
        Invoke-Redis @('FLUSHDB') | Out-Null

        Write-Step "[$strategy] 앱 재시작"
        $env:STOCK_STRATEGY = $strategy
        docker compose up -d --no-deps --force-recreate ticketing-api
        Assert-Ok 'ticketing-api 재시작'
        Wait-Healthy
        Invoke-Sql (Get-Content (Join-Path $PSScriptRoot 'seed.sql') -Raw -Encoding UTF8) 'ticket_load'

        Write-Step "[$strategy] 워밍업 ($WarmupVus VU)"
        $warm = Invoke-K6 'open-run.js' $strategy $WarmupVus "$resultDir/$strategy-warmup.json" "$stamp-$strategy-warmup" @{ STOCK = $Stock }
        Write-Host "워밍업 결과: $($warm.Summary.results | ConvertTo-Json -Compress)"

        for ($run = 1; $run -le $Runs; $run++) {
            Start-Sleep -Seconds 5   # Grafana에서 회차가 나뉘어 보이게
            Write-Step "[$strategy] 측정 $run/$Runs ($Vus VU, 재고 $Stock)"
            $locksBefore = Get-RowLocks
            $sampler = Start-StatsSampler
            $k6 = Invoke-K6 'open-run.js' $strategy $Vus "$resultDir/$strategy-run$run.json" "$stamp-$strategy-run$run" @{ STOCK = $Stock }
            $cpu = Stop-StatsSampler $sampler
            $locksAfter = Get-RowLocks
            $s = $k6.Summary
            Start-Sleep -Seconds 2   # Prometheus가 마지막 값을 긁을 때까지
            $window = [int][math]::Ceiling($s.lastResponseMs / 1000) + 3
            $v = Get-Verification $s.eventId $s.gradeId
            $row = [pscustomobject]@{
                Strategy = $strategy; Run = $run; Requests = $s.requests; Tps = $s.tps; P95Ms = $s.p95Ms; P99Ms = $s.p99Ms
                SoldOutMs = $s.soldOutMs; LastResponseMs = $s.lastResponseMs
                Created = [int]$s.results.CREATED; SoldOut = [int]$s.results.SOLD_OUT
                Busy = [int]$s.results.STOCK_BUSY; Other = [int]$s.results.OTHER + [int]$s.results.STOCK_UNAVAILABLE
                Sold = $v.Sold; Reservations = $v.Reservations; Oversold = $v.Oversold; DuplicateMembers = $v.DuplicateMembers
                SoldMinusReserved = $v.SoldMinusReserved; DbRemaining = $v.DbRemaining; RedisRemaining = $v.RedisRemaining
                MysqlCpuMax = $cpu['ticket-rush-mysql']; AppCpuMax = $cpu['ticket-rush-ticketing-api']
                RowLockWaits = $locksAfter['Innodb_row_lock_waits'] - $locksBefore['Innodb_row_lock_waits']
                RowLockTimeMs = $locksAfter['Innodb_row_lock_time'] - $locksBefore['Innodb_row_lock_time']
                PoolPendingMax = Get-PromMax 'hikaricp_connections_pending{application="ticketing-api"}' $window
                PoolAcquireMaxSec = Get-PromMax 'hikaricp_connections_acquire_seconds_max{application="ticketing-api"}' $window
            }
            $rows += $row
            $row | Format-List | Out-String | Write-Host
        }

        Start-Sleep -Seconds 5
        Write-Step "[$strategy] 따닥 ($DoubleClickVus 회원 × 같은 키 3 + 다른 키 3)"
        $dc = Invoke-K6 'double-click.js' $strategy $DoubleClickVus "$resultDir/$strategy-double-click.json" "$stamp-$strategy-double-click"
        $dv = Get-Verification $dc.Summary.eventId $dc.Summary.gradeId
        $doubleClicks += [pscustomobject]@{
            Strategy = $strategy; Members = $DoubleClickVus; Violations = $dc.Summary.violations; K6Exit = $dc.ExitCode
            Reservations = $dv.Reservations; DuplicateMembers = $dv.DuplicateMembers
            SameKey = ($dc.Summary.results.same | ConvertTo-Json -Compress); OtherKey = ($dc.Summary.results.other | ConvertTo-Json -Compress)
        }
    }
} finally {
    $rows | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $PSScriptRoot "$resultDir/runs.json") -Encoding UTF8
    $doubleClicks | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $PSScriptRoot "$resultDir/double-click.json") -Encoding UTF8

    Write-Step '앱을 개발 설정으로 되돌림 (ticket DB, Redis 0번, conditional)'
    Remove-Item Env:TICKETING_DB_NAME, Env:TICKETING_REDIS_DB, Env:STOCK_STRATEGY, Env:TICKETING_DB_POOL_SIZE, Env:TICKETING_API_CPUS -ErrorAction SilentlyContinue
    docker compose up -d --no-deps --force-recreate ticketing-api
}

$md = @("# 측정 결과 $stamp", '', "VU $Vus, 재고 $Stock, 회차 $Runs, 워밍업 $WarmupVus VU, 커넥션 풀 $PoolSize, 앱 CPU $AppCpus (중앙값)", '',
    '| 전략 | TPS | p95 (ms) | p99 (ms) | 매진까지 (ms) | 마지막 응답 (ms) | 성공 | SOLD_OUT | STOCK_BUSY | 기타 | 초과 판매 | 중복 회원 | DB=Redis |',
    '|---|---|---|---|---|---|---|---|---|---|---|---|---|')
foreach ($strategy in $Strategies) {
    $r = @($rows | Where-Object Strategy -eq $strategy)
    if ($r.Count -eq 0) { continue }
    $med = { param($p) Get-Median ([double[]]($r | ForEach-Object { $_.$p })) }
    $consistent = if (@($r | Where-Object { $_.DbRemaining -ne $_.RedisRemaining }).Count -eq 0) { '예' } else { '아니오' }
    $md += "| $strategy | $(& $med Tps) | $(& $med P95Ms) | $(& $med P99Ms) | $(& $med SoldOutMs) | $(& $med LastResponseMs) | $(& $med Created) | $(& $med SoldOut) | $(& $med Busy) | $(& $med Other) | $(($r | Measure-Object Oversold -Maximum).Maximum) | $(($r | Measure-Object DuplicateMembers -Maximum).Maximum) | $consistent |"
}
$md += @('', '## 자원 (중앙값)', '', '| 전략 | MySQL CPU 최대 | 앱 CPU 최대 | 행 락 대기 수 | 행 락 대기 합 (ms) | 풀 대기 최대 | 커넥션 획득 최대 (초) |', '|---|---|---|---|---|---|---|')
foreach ($strategy in $Strategies) {
    $r = @($rows | Where-Object Strategy -eq $strategy)
    if ($r.Count -eq 0) { continue }
    $med = { param($p) Get-Median ([double[]]($r | ForEach-Object { $_.$p })) }
    $md += "| $strategy | $(& $med MysqlCpuMax)% | $(& $med AppCpuMax)% | $(& $med RowLockWaits) | $(& $med RowLockTimeMs) | $(& $med PoolPendingMax) | $(& $med PoolAcquireMaxSec) |"
}
$md += @('', '## 따닥', '', '| 전략 | 회원 | 위반 | 예매 건수 | 중복 회원 | 같은 키 응답 | 다른 키 응답 |', '|---|---|---|---|---|---|---|')
foreach ($d in $doubleClicks) {
    $md += "| $($d.Strategy) | $($d.Members) | $($d.Violations) | $($d.Reservations) | $($d.DuplicateMembers) | ``$($d.SameKey)`` | ``$($d.OtherKey)`` |"
}
$summaryPath = Join-Path $PSScriptRoot "$resultDir/summary.md"
$md | Set-Content $summaryPath -Encoding UTF8
Write-Step "요약: $summaryPath"
$md | Write-Host
