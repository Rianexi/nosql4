param([string] $BaseUrl = 'http://localhost:8080')

$ErrorActionPreference = 'Stop'
$Username = $env:LAB_HTTP_USER
$Password = $env:LAB_HTTP_PASSWORD
if ([string]::IsNullOrWhiteSpace($Username) -or [string]::IsNullOrWhiteSpace($Password)) {
  throw 'Set LAB_HTTP_USER and LAB_HTTP_PASSWORD before running this check.'
}
$headers = @{
  Authorization = 'Basic ' + [Convert]::ToBase64String(
    [Text.Encoding]::UTF8.GetBytes("${Username}:${Password}"))
}
$BaseUrl = $BaseUrl.TrimEnd('/')
$outputDirectory = Get-ChildItem target -Directory -Filter 'cassandra-lab-*' |
  Sort-Object LastWriteTime -Descending |
  Select-Object -First 1 -ExpandProperty FullName
if (-not $outputDirectory) { throw 'Run run-cassandra-lab.ps1 first to create an evidence directory.' }

function Invoke-Nodetool {
  param([string] $Container, [string[]] $ToolArgs)
  $output = & docker exec $Container nodetool @ToolArgs 2>&1
  if ($LASTEXITCODE -ne 0) {
    throw "nodetool $($ToolArgs -join ' ') failed on $Container`: $($output -join ' ')"
  }
  return ($output -join [Environment]::NewLine)
}

function Wait-ForNodeCount {
  param([int] $Expected, [int] $TimeoutSeconds = 180)
  $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
  do {
    $status = Invoke-Nodetool 'library-cassandra-1' @('status')
    if ([Regex]::Matches($status, '(?m)^\s*UN\s+').Count -eq $Expected) { return $status }
    Start-Sleep -Seconds 3
  } while ([DateTime]::UtcNow -lt $deadline)
  throw "Timed out waiting for $Expected UN nodes.`n$status"
}

function Read-Node3Coordinator {
  param([string] $Cql, [string] $ProbePath)
  $output = & docker exec library-cassandra-3 cqlsh 127.0.0.1 -e $Cql 2>&1
  if ($LASTEXITCODE -ne 0) { throw "CQL read through node 3 failed: $($output -join ' ')" }
  $raw = $output -join [Environment]::NewLine
  return [pscustomobject]@{ Found = $raw.Contains($ProbePath); Raw = $raw }
}

function Wait-ForNode3Cql {
  param([int] $TimeoutSeconds = 300)
  $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
  $started = [DateTime]::UtcNow
  $hostPort = 9044
  do {
    $client = [Net.Sockets.TcpClient]::new()
    $connectResult = $null
    try {
      $connectResult = $client.BeginConnect('127.0.0.1', $hostPort, $null, $null)
      if ($connectResult.AsyncWaitHandle.WaitOne(1000)) {
        $client.EndConnect($connectResult)
        Write-Progress -Id 1 -Activity 'Ожидание CQL-порта Cassandra node 3' -Completed
        Write-Host "CQL-порт node 3 (localhost:$hostPort) готов." -ForegroundColor Green
        return
      }
    } catch {
      # Connection refusal is expected until the restarted node opens native transport.
    } finally {
      if ($null -ne $connectResult) { $connectResult.AsyncWaitHandle.Close() }
      $client.Dispose()
    }
    $elapsed = [DateTime]::UtcNow - $started
    Write-Progress -Id 1 -Activity 'Ожидание CQL-порта Cassandra node 3' `
      -Status "Узел уже в ring; ждём localhost:$hostPort ($([int]$elapsed.TotalSeconds) с)"
    Start-Sleep -Seconds 2
  } while ([DateTime]::UtcNow -lt $deadline)
  Write-Progress -Id 1 -Activity 'Ожидание CQL-порта Cassandra node 3' -Completed
  throw "Cassandra node 3 не открыл native port localhost:$hostPort за $TimeoutSeconds с. Проверьте docker logs library-cassandra-3."
}

function Test-Node3LocalSstables {
  param([string] $ProbePath)
  $null = Invoke-Nodetool 'library-cassandra-3' @('flush', 'library_audit', 'api_errors_by_component_hour')
  $files = @(& docker exec library-cassandra-3 sh -lc `
    "find /var/lib/cassandra/data/library_audit -type f -path '*/api_errors_by_component_hour-*/nb-*-Data.db'" 2>&1)
  if ($LASTEXITCODE -ne 0) {
    throw "Could not list node 3 SSTables: $($files -join ' ')"
  }
  foreach ($file in $files) {
    $previousErrorActionPreference = $ErrorActionPreference
    $nativePreferenceVariable = Get-Variable -Name PSNativeCommandUseErrorActionPreference -ErrorAction SilentlyContinue
    try {
      # Java 11 emits this compatibility warning on stderr. Windows PowerShell
      # can turn native stderr into a terminating error under ErrorAction=Stop.
      $ErrorActionPreference = 'Continue'
      if ($null -ne $nativePreferenceVariable) {
        $PSNativeCommandUseErrorActionPreference = $false
      }
      $dump = & docker exec -w /opt/cassandra library-cassandra-3 java `
        --add-exports=java.base/jdk.internal.ref=ALL-UNNAMED `
        --add-opens=java.base/jdk.internal.ref=ALL-UNNAMED `
        --add-opens=java.base/java.lang=ALL-UNNAMED `
        -cp '/opt/cassandra/lib/*' org.apache.cassandra.tools.SSTableExport $file 2>&1
      $javaExitCode = $LASTEXITCODE
    } finally {
      $ErrorActionPreference = $previousErrorActionPreference
      if ($null -ne $nativePreferenceVariable) {
        $PSNativeCommandUseErrorActionPreference = $nativePreferenceVariable.Value
      }
    }
    if ($javaExitCode -ne 0) {
      $javaOutput = ($dump | ForEach-Object { [string] $_ }) -join [Environment]::NewLine
      throw "SSTableExport failed for $file (exit $javaExitCode): $javaOutput"
    }
    if (($dump -join [Environment]::NewLine).Contains($ProbePath)) { return $true }
  }
  return $false
}

function Find-AuditProbe {
  param([string] $ProbePath)
  $pageToken = $null
  for ($pageNumber = 1; $pageNumber -le 2000; $pageNumber++) {
    $uri = "$BaseUrl/api/audit/errors?component=EventController&hoursBack=24&pageSize=500"
    if (-not [string]::IsNullOrWhiteSpace($pageToken)) {
      $uri += '&pageToken=' + [Uri]::EscapeDataString($pageToken)
    }
    $page = Invoke-RestMethod -Uri $uri -Headers $headers -TimeoutSec 60
    $match = @($page.items | Where-Object { $_.path -eq $ProbePath } | Select-Object -First 1)
    if ($match.Count -gt 0) { return $match[0] }
    $pageToken = [string] $page.nextPageToken
    if ([string]::IsNullOrWhiteSpace($pageToken)) { return $null }
    if (($pageNumber % 20) -eq 0) {
      Write-Host "Ищу проверочную ошибку в журнале: просмотрено страниц $pageNumber." -ForegroundColor DarkGray
    }
  }
  throw 'Search for the repair probe exceeded 2,000 pages; increase the page limit or narrow the time range.'
}

$probePath = '/api/events/' + [guid]::NewGuid().ToString('D')
$disabledNodes = [Collections.Generic.List[string]]::new()
$nodeStopped = $false
$result = $null
try {
  $baselineRepair = Invoke-Nodetool 'library-cassandra-1' @('repair', 'library_audit')
  [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check-baseline-repair.txt'), $baselineRepair, [Text.UTF8Encoding]::new($false))
  foreach ($node in @('library-cassandra-1', 'library-cassandra-2')) {
    $null = Invoke-Nodetool $node @('disablehandoff')
    $disabledNodes.Add($node)
  }

  $null = & docker stop library-cassandra-3 2>&1
  if ($LASTEXITCODE -ne 0) { throw 'Could not stop library-cassandra-3.' }
  $nodeStopped = $true
  $statusDuring = Wait-ForNodeCount 2 120

  try {
    $null = Invoke-WebRequest -Uri "$BaseUrl$probePath" -Headers $headers -TimeoutSec 30
    throw 'Expected the probe endpoint to return HTTP 404.'
  } catch {
    $statusCode = [int] $_.Exception.Response.StatusCode
    if ($statusCode -ne 404) { throw "Expected HTTP 404 from probe request, got $statusCode." }
  }

  $null = & docker start library-cassandra-3 2>&1
  if ($LASTEXITCODE -ne 0) { throw 'Could not restart library-cassandra-3; start it manually.' }
  $nodeStopped = $false
  $statusAfterRestart = Wait-ForNodeCount 3 300
  Wait-ForNode3Cql 300

  $entry = Find-AuditProbe $probePath
  if ($null -eq $entry) { throw "The application did not return the outage probe after paging through the last 24 hours: $probePath" }
  $eventTimeValue = $entry.eventTime
  if ($eventTimeValue -is [DateTimeOffset]) {
    $eventTime = $eventTimeValue
  } elseif ($eventTimeValue -is [DateTime]) {
    $eventTime = [DateTimeOffset]::new($eventTimeValue.ToUniversalTime())
  } else {
    $eventTime = [DateTimeOffset]::Parse(
      [string] $eventTimeValue,
      [Globalization.CultureInfo]::InvariantCulture,
      [Globalization.DateTimeStyles]::AssumeUniversal -bor [Globalization.DateTimeStyles]::AdjustToUniversal)
  }
  $eventTime = $eventTime.ToUniversalTime()
  $bucketStart = $eventTime.ToString('yyyy-MM-dd HH:00:00+0000', [Globalization.CultureInfo]::InvariantCulture)
  $eventTimeCql = $eventTime.ToString('yyyy-MM-dd HH:mm:ss.fff+0000', [Globalization.CultureInfo]::InvariantCulture)
  $requestId = [guid] $entry.requestId
  $cql = "CONSISTENCY ONE; TRACING ON; SELECT path FROM library_audit.api_errors_by_component_hour WHERE component='EventController' AND bucket_start='$bucketStart' AND event_time='$eventTimeCql' AND request_id=$requestId;"

  $node3LocalBeforeRepair = Test-Node3LocalSstables $probePath
  if ($node3LocalBeforeRepair) {
    throw 'The probe is already present in node 3 local SSTables before repair; this run cannot isolate repair recovery.'
  }
  $node3BeforeRepair = Read-Node3Coordinator $cql $probePath
  $repair = Invoke-Nodetool 'library-cassandra-1' @('repair', 'library_audit')
  $node3LocalAfterRepair = Test-Node3LocalSstables $probePath
  if (-not $node3LocalAfterRepair) {
    throw 'The probe is still absent from node 3 local SSTables after repair.'
  }
  $node3AfterRepair = Read-Node3Coordinator $cql $probePath
  if (-not $node3AfterRepair.Found) { throw "A read coordinated by node 3 cannot see the probe after repair: $probePath" }

  $result = [ordered]@{
    collectedAt = (Get-Date).ToString('o')
    probePath = $probePath
    component = 'EventController'
    hintedHandoffDisabledOn = @($disabledNodes)
    nodesDuringFailure = 2
    nodesAfterRestart = 3
    node3LocalSstableBeforeRepair = $node3LocalBeforeRepair
    node3LocalSstableAfterRepair = $node3LocalAfterRepair
    node3CoordinatorReadBeforeRepair = $node3BeforeRepair.Found
    node3CoordinatorReadAfterRepair = $node3AfterRepair.Found
    repairOutput = $repair
  }
  $resultJson = $result | ConvertTo-Json -Depth 20
  [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check.json'), $resultJson, [Text.UTF8Encoding]::new($false))
  [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check-node3-before.txt'), $node3BeforeRepair.Raw, [Text.UTF8Encoding]::new($false))
  [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check-node3-after.txt'), $node3AfterRepair.Raw, [Text.UTF8Encoding]::new($false))
  if (-not $node3LocalBeforeRepair) {
    [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check-local-node3-before.txt'), 'Probe was absent from exported local SSTables after flushing the local table.', [Text.UTF8Encoding]::new($false))
  }
  if ($node3LocalAfterRepair) {
    [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check-local-node3-after.txt'), 'Probe was present in exported local SSTables after repair and flush.', [Text.UTF8Encoding]::new($false))
  }
  [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check-status-during.txt'), $statusDuring, [Text.UTF8Encoding]::new($false))
  [IO.File]::WriteAllText((Join-Path $outputDirectory 'repair-check-status-after-restart.txt'), $statusAfterRestart, [Text.UTF8Encoding]::new($false))
  Write-Output "Controlled repair check complete. Probe in node 3 local SSTables before/after repair: $node3LocalBeforeRepair/$node3LocalAfterRepair. Coordinator read before/after: $($node3BeforeRepair.Found)/$($node3AfterRepair.Found)."
} finally {
  if ($nodeStopped) {
    $null = & docker start library-cassandra-3 2>&1
    if ($LASTEXITCODE -ne 0) { throw 'Could not restart library-cassandra-3; start it manually.' }
  }
  foreach ($node in $disabledNodes) {
    $null = Invoke-Nodetool $node @('enablehandoff')
  }
}
