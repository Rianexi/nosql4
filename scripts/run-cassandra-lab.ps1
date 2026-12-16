param(
  [string] $BaseUrl = 'http://localhost:8080',
  [ValidateRange(1, 100000)] [int] $RequestsPerBatch = 10000,
  [ValidateRange(1, 100)] [int] $Batches = 10,
  [ValidateRange(1, 256)] [int] $Concurrency = 32,
  [ValidateRange(10, 5000)] [int] $ConsistencyOperations = 5000,
  [ValidateRange(10, 5000)] [int] $OutageConsistencyOperations = 1000,
  [ValidateRange(1, 128)] [int] $ReadThreads = 32,
  [ValidateRange(1, 10000)] [int] $ReadsPerThread = 1000
)

$ErrorActionPreference = 'Stop'
$BaseUrl = $BaseUrl.TrimEnd('/')
$Username = $env:LAB_HTTP_USER
$Password = $env:LAB_HTTP_PASSWORD
if ([string]::IsNullOrWhiteSpace($Username) -or [string]::IsNullOrWhiteSpace($Password)) {
  throw 'Set LAB_HTTP_USER and LAB_HTTP_PASSWORD before running this experiment.'
}

$authBytes = [Text.Encoding]::UTF8.GetBytes("${Username}:${Password}")
$headers = @{ Authorization = "Basic $([Convert]::ToBase64String($authBytes))" }
$runId = Get-Date -Format 'yyyyMMdd-HHmmss'
$outputDirectory = Join-Path (Get-Location) "target/cassandra-lab-$runId"
New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
$keyspace = 'library_audit'
$table = 'api_errors_by_component_hour'

$source = @'
using System;
using System.Diagnostics;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Threading.Tasks;

public sealed class CassandraLabBatchSummary {
    public int Requests { get; set; }
    public int SuccessfulReads { get; set; }
    public int ExpectedNotFound { get; set; }
    public int UnexpectedResponses { get; set; }
    public string ProbePath { get; set; }
    public string[] Paths { get; set; }
    public int[] Statuses { get; set; }
    public string[] Errors { get; set; }
    public double[] LatenciesMs { get; set; }
    public double AverageLatencyMs { get; set; }
    public double P95LatencyMs { get; set; }
    public double ThroughputRequestsPerSecond { get; set; }
}

public static class CassandraLabLoadGenerator {
    public static async Task<CassandraLabBatchSummary> Run(
        string baseUrl, string auth, int count, int concurrency, int[] progressByWorker) {
        HttpClientHandler handler = new HttpClientHandler();
        handler.MaxConnectionsPerServer = concurrency;
        using (HttpClient client = new HttpClient(handler)) {
            client.Timeout = TimeSpan.FromSeconds(60);
            client.DefaultRequestHeaders.Authorization =
                new AuthenticationHeaderValue("Basic", auth);
            double[] latencies = new double[count];
            string[] paths = new string[count];
            int[] statuses = new int[count];
            string[] errors = new string[count];
            int[] readsByWorker = new int[concurrency];
            int[] notFoundByWorker = new int[concurrency];
            int[] unexpectedByWorker = new int[concurrency];
            string probePath = null;
            Stopwatch wall = Stopwatch.StartNew();
            Task[] workers = new Task[concurrency];
            for (int worker = 0; worker < concurrency; worker++) {
                int workerIndex = worker;
                workers[worker] = Task.Run(async delegate {
                    int workerReads = 0;
                    int workerNotFound = 0;
                    int workerUnexpected = 0;
                    int workerCompleted = 0;
                    for (int index = workerIndex; index < count; index += concurrency) {
                        bool expectNotFound = index % 4 == 0;
                        string path = expectNotFound
                            ? "/api/events/" + Guid.NewGuid().ToString("D")
                            : "/api/events";
                        paths[index] = path;
                        if (index == 0) probePath = path;
                        Stopwatch timer = Stopwatch.StartNew();
                        HttpResponseMessage response = null;
                        try {
                            response = await client.GetAsync(baseUrl + path).ConfigureAwait(false);
                            timer.Stop();
                            latencies[index] = timer.Elapsed.TotalMilliseconds;
                            int status = (int)response.StatusCode;
                            statuses[index] = status;
                            if (!expectNotFound && status == 200) workerReads++;
                            else if (expectNotFound && status == 404) workerNotFound++;
                            else workerUnexpected++;
                        } catch (Exception exception) {
                            timer.Stop();
                            latencies[index] = timer.Elapsed.TotalMilliseconds;
                            errors[index] = exception.GetType().Name + ": " + exception.Message;
                            workerUnexpected++;
                        } finally {
                            if (response != null) response.Dispose();
                        }
                        workerCompleted++;
                        progressByWorker[workerIndex] = workerCompleted;
                    }
                    readsByWorker[workerIndex] = workerReads;
                    notFoundByWorker[workerIndex] = workerNotFound;
                    unexpectedByWorker[workerIndex] = workerUnexpected;
                });
            }
            await Task.WhenAll(workers).ConfigureAwait(false);
            int reads = 0;
            int notFound = 0;
            int unexpected = 0;
            for (int worker = 0; worker < concurrency; worker++) {
                reads += readsByWorker[worker];
                notFound += notFoundByWorker[worker];
                unexpected += unexpectedByWorker[worker];
            }
            wall.Stop();
            double[] sortedLatencies = (double[])latencies.Clone();
            Array.Sort(sortedLatencies);
            double sum = 0;
            for (int i = 0; i < sortedLatencies.Length; i++) sum += sortedLatencies[i];
            int p95Index = Math.Max(0, (int)Math.Ceiling(sortedLatencies.Length * 0.95) - 1);
            double throughput = wall.Elapsed.TotalSeconds == 0
                ? 0 : count / wall.Elapsed.TotalSeconds;
            return new CassandraLabBatchSummary {
                Requests = count,
                SuccessfulReads = reads,
                ExpectedNotFound = notFound,
                UnexpectedResponses = unexpected,
                ProbePath = probePath,
                Paths = paths,
                Statuses = statuses,
                Errors = errors,
                LatenciesMs = latencies,
                AverageLatencyMs = count == 0 ? 0 : sum / count,
                P95LatencyMs = sortedLatencies.Length == 0 ? 0 : sortedLatencies[p95Index],
                ThroughputRequestsPerSecond = throughput
            };
        }
    }
}
'@
if (-not ('CassandraLabLoadGenerator' -as [type])) {
  $httpAssembly = [Reflection.Assembly]::LoadWithPartialName('System.Net.Http')
  if ($null -eq $httpAssembly) {
    throw 'Could not load System.Net.Http; use Windows PowerShell 5.1 or PowerShell 7 with the .NET HTTP assembly installed.'
  }
  $references = [Collections.Generic.List[string]]::new()
  $references.Add($httpAssembly.Location)
  # PowerShell 7 resolves HttpStatusCode from System.Net.Primitives;
  # Windows PowerShell 5.1 provides it through its default framework references.
  $primitivesAssembly = [Reflection.Assembly]::LoadWithPartialName('System.Net.Primitives')
  if ($null -ne $primitivesAssembly) {
    $references.Add($primitivesAssembly.Location)
  }
  Add-Type -TypeDefinition $source -ReferencedAssemblies $references.ToArray()
}

function Invoke-Nodetool {
  param([string] $Container, [string[]] $ToolArgs)
  $output = & docker exec $Container nodetool @ToolArgs 2>&1
  if ($LASTEXITCODE -ne 0) {
    throw "nodetool $($ToolArgs -join ' ') failed on $Container`: $($output -join ' ')"
  }
  return ($output -join [Environment]::NewLine)
}

function Get-NodeCount {
  param([string] $Status)
  return [Regex]::Matches($Status, '(?m)^\s*UN\s+').Count
}

function Get-RackNames {
  param([string] $Status)
  $racks = foreach ($line in ($Status -split "`r?`n")) {
    if ($line -match '^\s*UN\s+') {
      $columns = $line.Trim() -split '\s+'
      if ($columns.Count -gt 1) { $columns[-1] }
    }
  }
  return @($racks | Sort-Object -Unique)
}

function Wait-ForNodeCount {
  param([int] $Expected, [int] $TimeoutSeconds = 180)
  $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
  $started = [DateTime]::UtcNow
  do {
    $status = Invoke-Nodetool 'library-cassandra-1' @('status')
    if ((Get-NodeCount $status) -eq $Expected) {
      Write-Progress -Id 1 -Activity 'Ожидание Cassandra ring' -Completed
      return $status
    }
    $elapsed = [DateTime]::UtcNow - $started
    Write-Progress -Id 1 -Activity 'Ожидание Cassandra ring' `
      -Status "Узлов UN: $((Get-NodeCount $status))/$Expected; прошло $([int]$elapsed.TotalSeconds) с"
    Start-Sleep -Seconds 3
  } while ([DateTime]::UtcNow -lt $deadline)
  Write-Progress -Id 1 -Activity 'Ожидание Cassandra ring' -Completed
  throw "Timed out waiting for $Expected UN nodes. Last status:`n$status"
}

function Wait-ForCompactionIdle {
  param([int] $TimeoutSeconds = 600)
  $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
  $started = [DateTime]::UtcNow
  do {
    $stats = Invoke-Nodetool 'library-cassandra-1' @('compactionstats')
    if ($stats -match '(?im)^\s*pending tasks:\s*0\s*$') {
      Write-Progress -Id 2 -Activity 'Major compaction' -Completed
      return $stats
    }
    $elapsed = [DateTime]::UtcNow - $started
    $pending = [Regex]::Match($stats, '(?im)^\s*pending tasks:\s*(\d+)').Groups[1].Value
    Write-Progress -Id 2 -Activity 'Major compaction' `
      -Status "Задач в очереди: $pending; прошло $([int]$elapsed.TotalSeconds) с"
    Start-Sleep -Seconds 3
  } while ([DateTime]::UtcNow -lt $deadline)
  Write-Progress -Id 2 -Activity 'Major compaction' -Completed
  throw "Timed out waiting for compaction to finish. Last status:`n$stats"
}

function Invoke-WorkloadBatch {
  param([int] $Count, [string] $Activity)
  $progressByWorker = [int[]]::new($Concurrency)
  $timer = [Diagnostics.Stopwatch]::StartNew()
  $task = [CassandraLabLoadGenerator]::Run(
    $BaseUrl,
    [Convert]::ToBase64String($authBytes),
    $Count,
    $Concurrency,
    $progressByWorker)
  $lastProgressAt = [DateTime]::UtcNow.AddSeconds(-2)
  while (-not $task.IsCompleted) {
    Start-Sleep -Milliseconds 500
    $now = [DateTime]::UtcNow
    if (($now - $lastProgressAt).TotalSeconds -lt 1) { continue }
    $completed = 0
    foreach ($workerCount in $progressByWorker) { $completed += $workerCount }
    Write-Progress -Id 3 -Activity $Activity `
      -Status "$completed/$Count запросов; прошло $([int]$timer.Elapsed.TotalSeconds) с" `
      -PercentComplete ([Math]::Min(100, 100 * $completed / $Count))
    $lastProgressAt = $now
  }
  Write-Progress -Id 3 -Activity $Activity -Completed
  $result = $task.GetAwaiter().GetResult()
  $timer.Stop()
  return $result
}

function Save-Text {
  param([string] $Name, [string] $Value)
  [IO.File]::WriteAllText((Join-Path $outputDirectory $Name), $Value, [Text.UTF8Encoding]::new($false))
}

function Save-RequestLog {
  param($Result, [string] $Path)
  $rows = for ($index = 0; $index -lt $Result.Requests; $index++) {
    $expectedStatus = if (($index % 4) -eq 0) { 404 } else { 200 }
    $actualStatus = $Result.Statuses[$index]
    $outcome = if ($Result.Errors[$index]) {
      'ERROR'
    } elseif ($actualStatus -eq $expectedStatus) {
      'EXPECTED'
    } else {
      'UNEXPECTED'
    }
    [pscustomobject]@{
      requestNumber = $index + 1
      method = 'GET'
      path = $Result.Paths[$index]
      expectedStatus = $expectedStatus
      actualStatus = $actualStatus
      latencyMs = [Math]::Round($Result.LatenciesMs[$index], 3)
      outcome = $outcome
      error = $Result.Errors[$index]
    }
  }
  $rows | Export-Csv -LiteralPath $Path -NoTypeInformation -Encoding UTF8
}

function Get-WorkloadSummary {
  param($Result)
  [pscustomobject]@{
    Requests = $Result.Requests
    SuccessfulReads = $Result.SuccessfulReads
    ExpectedNotFound = $Result.ExpectedNotFound
    UnexpectedResponses = $Result.UnexpectedResponses
    ProbePath = $Result.ProbePath
    AverageLatencyMs = $Result.AverageLatencyMs
    P95LatencyMs = $Result.P95LatencyMs
    ThroughputRequestsPerSecond = $Result.ThroughputRequestsPerSecond
  }
}

function Write-Stage {
  param([string] $Message)
  Write-Host "`n[$(Get-Date -Format 'HH:mm:ss')] $Message" -ForegroundColor Cyan
}

function Write-BatchSummary {
  param([string] $Label, $Result)
  Write-Host ("{0}: {1:N0} запросов; HTTP 200: {2:N0}; HTTP 404: {3:N0}; avg {4:N2} ms; p95 {5:N2} ms; {6:N2} req/s" -f `
    $Label, $Result.Requests, $Result.SuccessfulReads, $Result.ExpectedNotFound, `
    $Result.AverageLatencyMs, $Result.P95LatencyMs, $Result.ThroughputRequestsPerSecond) -ForegroundColor Green
}

Write-Stage 'Проверка приложения и трёх узлов Cassandra'
$null = Invoke-RestMethod -Uri "$BaseUrl/api/events" -Headers $headers -TimeoutSec 20
$nodeStatusBefore = Invoke-Nodetool 'library-cassandra-1' @('status')
if ((Get-NodeCount $nodeStatusBefore) -ne 3) {
  throw "Expected three UN Cassandra nodes before the experiment.`n$nodeStatusBefore"
}
$racksBefore = @(Get-RackNames $nodeStatusBefore)
if ($racksBefore.Count -ne 3) {
  Write-Warning "Cassandra currently reports $($racksBefore.Count) distinct rack(s): $($racksBefore -join ', '). Existing volumes preserve rack identity; the compose environment change only applies to fresh node data."
} else {
  Write-Host "Cassandra runtime racks: $($racksBefore -join ', ')" -ForegroundColor Green
}
Save-Text 'nodetool-status-before.txt' $nodeStatusBefore

$batchResults = [Collections.Generic.List[object]]::new()
$failureWorkload = $null
$repairOutput = $null
$repairReadCount = 0
$nodeStatusDuringFailure = $null
$nodeStatusAfterRepair = $null
$compactionBefore = $null
$compactionAfter = $null
$consistency = $null
$load = $null
$compactionConfig = $null
$outageConsistency = $null
$projectionRecovery = $null
$failedNodeStopped = $false

try {
  Write-Stage "REST-нагрузка: $Batches пачек по $RequestsPerBatch запросов, параллелизм $Concurrency"
  $null = Invoke-Nodetool 'library-cassandra-1' @('disableautocompaction', $keyspace, $table)
  for ($batch = 1; $batch -le $Batches; $batch++) {
    $activity = "REST пачка $batch/$Batches"
    Write-Host "[$(Get-Date -Format 'HH:mm:ss')] ${activity}: отправляю $RequestsPerBatch запросов..." -ForegroundColor Yellow
    $result = Invoke-WorkloadBatch $RequestsPerBatch $activity
    $summary = Get-WorkloadSummary $result
    $batchResults.Add([pscustomobject]@{ Batch = $batch; Result = $summary })
    Save-Text ("batch-{0:D2}.json" -f $batch) ($summary | ConvertTo-Json -Depth 5)
    $requestLogPath = Join-Path $outputDirectory ("requests-batch-{0:D2}.csv" -f $batch)
    Save-RequestLog $result $requestLogPath
    Write-BatchSummary $activity $result
    Write-Host "Подробные строки этой пачки: $requestLogPath" -ForegroundColor DarkGray
    if ($result.UnexpectedResponses -ne 0) {
      throw "Пачка $batch содержит $($result.UnexpectedResponses) неожиданных ответов; подробности сохранены в CSV."
    }
    $null = Invoke-Nodetool 'library-cassandra-1' @('flush', $keyspace, $table)
  }
  Write-Stage 'Замер tablestats до major compaction'
  $compactionBefore = Invoke-Nodetool 'library-cassandra-1' @('tablestats', "$keyspace.$table")
  Save-Text 'tablestats-before-compaction.txt' $compactionBefore
  Write-Stage 'Запуск major compaction; ожидаю завершения задач'
  $null = Invoke-Nodetool 'library-cassandra-1' @('compact', $keyspace, $table)
  $compactionIdle = Wait-ForCompactionIdle 600
  Save-Text 'compactionstats-after.txt' $compactionIdle
  $compactionAfter = Invoke-Nodetool 'library-cassandra-1' @('tablestats', "$keyspace.$table")
  Save-Text 'tablestats-after-compaction.txt' $compactionAfter
  $beforeSstables = [Regex]::Match($compactionBefore, '(?im)^\s*SSTable count:\s*(\d+)').Groups[1].Value
  $afterSstables = [Regex]::Match($compactionAfter, '(?im)^\s*SSTable count:\s*(\d+)').Groups[1].Value
  $beforeBytes = [Regex]::Match($compactionBefore, '(?im)^\s*Space used \(live\):\s*(\d+)').Groups[1].Value
  $afterBytes = [Regex]::Match($compactionAfter, '(?im)^\s*Space used \(live\):\s*(\d+)').Groups[1].Value
  Write-Host "Compaction: SSTable $beforeSstables -> $afterSstables; live bytes $beforeBytes -> $afterBytes." -ForegroundColor Green
} finally {
  Write-Stage 'Восстановление autocompaction для error-таблицы'
  $null = Invoke-Nodetool 'library-cassandra-1' @('enableautocompaction', $keyspace, $table)
}

Write-Stage "Сравнение согласованности: $ConsistencyOperations пар на профиль; жди ответа сервера"
$consistencyTimer = [Diagnostics.Stopwatch]::StartNew()
$consistency = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/experiments/cassandra/consistency?operations=$ConsistencyOperations" -Headers $headers -TimeoutSec 900
Write-Progress -Id 4 -Activity 'Эксперимент согласованности' -Completed
$consistencyTimer.Stop()
foreach ($profile in $consistency.profiles) {
  Write-Host ("{0}: успешно {1}/{2} пар; write avg/p95 {3:N3}/{4:N3} ms; read avg/p95 {5:N3}/{6:N3} ms" -f `
    $profile.profile, $profile.successfulPairs, $profile.operations, $profile.writeAvgMs,
    $profile.writeP95Ms, $profile.readAvgMs, $profile.readP95Ms) -ForegroundColor Green
}
Write-Host ("Сравнение согласованности завершено за {0:N1} с." -f $consistencyTimer.Elapsed.TotalSeconds)

Write-Stage "Нагрузка чтения последних ошибок: $ReadThreads потоков × $ReadsPerThread операций"
$readTimer = [Diagnostics.Stopwatch]::StartNew()
$load = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/experiments/cassandra/load?component=EventController&threads=$ReadThreads&requestsPerThread=$ReadsPerThread&pageSize=50&hoursBack=24" -Headers $headers -TimeoutSec 900
Write-Progress -Id 4 -Activity 'Нагрузка чтения ошибок' -Completed
$readTimer.Stop()
Write-Host ("Чтение завершено за {0:N1} с: {1:N0} операций; avg {2:N3} ms; p95 {3:N3} ms; {4:N2} ops/s" -f `
  $readTimer.Elapsed.TotalSeconds, $load.totalRequests, $load.avgLatencyMs,
  $load.p95LatencyMs, $load.throughputOpsPerSec) -ForegroundColor Green

Write-Stage 'Чтение настроек compaction'
$compactionConfig = Invoke-RestMethod -Uri "$BaseUrl/api/experiments/cassandra/compaction" -Headers $headers -TimeoutSec 60
Write-Stage 'Эксперимент частичной записи и восстановления проекции'
$projectionRecovery = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/experiments/cassandra/projections/recovery-demo" -Headers $headers -TimeoutSec 60
Save-Text 'projection-recovery.json' ($projectionRecovery | ConvertTo-Json -Depth 10)
if (-not $projectionRecovery.endpointMissingBeforeRecovery -or -not $projectionRecovery.endpointPresentAfterRecovery) {
  throw 'Partial projection recovery experiment did not prove missing-before / present-after.'
}
Write-Host ("Проекция endpoint: отсутствовала до восстановления={0}; восстановлена={1}; присутствует после={2}." -f `
  $projectionRecovery.endpointMissingBeforeRecovery, $projectionRecovery.endpointRecovered,
  $projectionRecovery.endpointPresentAfterRecovery) -ForegroundColor Green

# Exercise QUORUM writes while one replica is unavailable; always restart that node.
try {
  Write-Stage 'Отказ node 3: остановка узла и проверка работы на двух репликах'
  $null = & docker stop library-cassandra-3 2>&1
  if ($LASTEXITCODE -ne 0) { throw 'Could not stop library-cassandra-3.' }
  $failedNodeStopped = $true
  $nodeStatusDuringFailure = Wait-ForNodeCount 2 120
  Save-Text 'nodetool-status-during-failure.txt' $nodeStatusDuringFailure
  Write-Stage "Сравнение четырёх CL-профилей при двух доступных узлах: $OutageConsistencyOperations пар на профиль"
  $outageConsistency = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/experiments/cassandra/consistency/outage?operations=$OutageConsistencyOperations" -Headers $headers -TimeoutSec 900
  Save-Text 'consistency-during-node-failure.json' ($outageConsistency | ConvertTo-Json -Depth 20)
  foreach ($profile in $outageConsistency.profiles) {
    Write-Host ("{0}: пары {1}/{2}; точные чтения {3}/{2}; stale={4}; missing={5}; unavailable write/read={6}/{7}; timeout write/read={8}/{9}; other errors write/read={10}/{11}; avg write/read={12:N3}/{13:N3} ms; p95={14:N3}/{15:N3} ms; {16:N1} ops/s" -f `
      $profile.profile, $profile.successfulPairs, $profile.operations, $profile.correctReads,
      $profile.staleReads, $profile.missingReads, $profile.writeUnavailable, $profile.readUnavailable,
      $profile.writeTimeouts, $profile.readTimeouts, $profile.writeOtherErrors, $profile.readOtherErrors,
      $profile.writeAvgMs, $profile.readAvgMs, $profile.writeP95Ms, $profile.readP95Ms,
      $profile.throughputOpsPerSec) -ForegroundColor Green
  }
  $failureWorkload = Invoke-WorkloadBatch 500 'REST-проверка при отказе узла'
  Save-RequestLog $failureWorkload (Join-Path $outputDirectory 'requests-during-node-failure.csv')
  Write-BatchSummary 'При отказе узла' $failureWorkload
  Write-Host "Подробные строки отказного прогона: $(Join-Path $outputDirectory 'requests-during-node-failure.csv')" -ForegroundColor DarkGray
  if ($failureWorkload.UnexpectedResponses -ne 0) {
    throw "Проверка при отказе узла содержит $($failureWorkload.UnexpectedResponses) неожиданных ответов."
  }
  Save-Text 'outage-workload.json' ((Get-WorkloadSummary $failureWorkload) | ConvertTo-Json -Depth 5)
} finally {
  if ($failedNodeStopped) {
    $null = & docker start library-cassandra-3 2>&1
    if ($LASTEXITCODE -ne 0) { throw 'Could not restart library-cassandra-3; start it manually before continuing.' }
    $failedNodeStopped = $false
  }
}

Write-Stage 'Возврат node 3 в ring и ожидание трёх UN-узлов'
$nodeStatusAfterRestart = Wait-ForNodeCount 3 300
Save-Text 'nodetool-status-after-restart.txt' $nodeStatusAfterRestart
$probeBeforeRepair = Invoke-RestMethod -Uri "$BaseUrl/api/audit/errors?component=EventController&hoursBack=24&pageSize=200" -Headers $headers -TimeoutSec 60
$probeSeenBeforeRepair = @($probeBeforeRepair.items | Where-Object { $_.path -eq $failureWorkload.ProbePath }).Count -gt 0
Write-Stage 'Запуск nodetool repair для library_audit'
$repairOutput = Invoke-Nodetool 'library-cassandra-1' @('repair', $keyspace)
Save-Text 'nodetool-repair.txt' $repairOutput
$nodeStatusAfterRepair = Invoke-Nodetool 'library-cassandra-1' @('status')
Save-Text 'nodetool-status-after-repair.txt' $nodeStatusAfterRepair
$probeAfterRepair = Invoke-RestMethod -Uri "$BaseUrl/api/audit/errors?component=EventController&hoursBack=24&pageSize=200" -Headers $headers -TimeoutSec 60
$repairReadCount = @($probeAfterRepair.items | Where-Object { $_.path -eq $failureWorkload.ProbePath }).Count
if ($repairReadCount -eq 0) {
  throw "The outage probe $($failureWorkload.ProbePath) is absent from the error query after repair. Inspect raw evidence."
}
Write-Host "Repair завершён. Проверочная запись доступна после repair: $repairReadCount." -ForegroundColor Green

$cqlVersion = & docker exec library-cassandra-1 cqlsh -e 'SELECT release_version FROM system.local;' 2>&1
if ($LASTEXITCODE -ne 0) { throw "Could not read Cassandra version: $($cqlVersion -join ' ')" }
Save-Text 'cassandra-version.txt' ($cqlVersion -join [Environment]::NewLine)

$evidence = [ordered]@{
  collectedAt = (Get-Date).ToString('o')
  baseUrl = $BaseUrl
  cassandraRelease = ($cqlVersion -join ' ')
  nodesBefore = (Get-NodeCount $nodeStatusBefore)
  racksBefore = $racksBefore
  syntheticRequests = $RequestsPerBatch * $Batches
  requestsPerBatch = $RequestsPerBatch
  batches = $Batches
  concurrency = $Concurrency
  batchResults = @($batchResults)
  compactionTable = "$keyspace.$table"
  compactionBefore = $compactionBefore
  compactionAfter = $compactionAfter
  consistency = $consistency
  consistencyDuringNodeFailure = $outageConsistency
  projectionRecovery = $projectionRecovery
  load = $load
  compactionConfig = $compactionConfig
  outageNode = 'library-cassandra-3'
  outageWorkload = (Get-WorkloadSummary $failureWorkload)
  nodesDuringFailure = (Get-NodeCount $nodeStatusDuringFailure)
  probeVisibleBeforeRepair = $probeSeenBeforeRepair
  repairOutput = $repairOutput
  outageProbeRowsAfterRepair = $repairReadCount
  nodesAfterRepair = (Get-NodeCount $nodeStatusAfterRepair)
}
$evidenceJson = $evidence | ConvertTo-Json -Depth 30
Save-Text 'evidence.json' $evidenceJson
$reportPath = Join-Path $outputDirectory 'cassandra-lab-run.md'
Write-Stage 'Формирование итогового Markdown-отчёта'
& (Join-Path $PSScriptRoot 'render-cassandra-lab-report.ps1') `
  -EvidencePath (Join-Path $outputDirectory 'evidence.json') `
  -OutputPath $reportPath
Write-Output "Experiment complete. Report: $reportPath"
Write-Output "Raw evidence: $outputDirectory"
