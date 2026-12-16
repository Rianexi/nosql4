param(
  [Parameter(Mandatory)] [string] $EvidencePath,
  [Parameter(Mandatory)] [string] $OutputPath
)

$ErrorActionPreference = 'Stop'
[Threading.Thread]::CurrentThread.CurrentCulture = [Globalization.CultureInfo]::InvariantCulture
$evidenceFile = (Resolve-Path $EvidencePath).Path
$outputFile = [IO.Path]::GetFullPath($OutputPath)
$outputDirectory = Split-Path $evidenceFile -Parent
$evidence = Get-Content $evidenceFile -Raw | ConvertFrom-Json
$fence = [string]::new([char]96, 3)
$repairCheckPath = Join-Path $outputDirectory 'repair-check.json'
$repairCheck = if (Test-Path $repairCheckPath) {
  Get-Content $repairCheckPath -Raw | ConvertFrom-Json
} else { $null }
$releaseMatch = [Regex]::Match([string] $evidence.cassandraRelease, '\d+\.\d+\.\d+')
$cassandraVersion = if ($releaseMatch.Success) { $releaseMatch.Value } else { [string] $evidence.cassandraRelease }
$controlledRepairNote = if ($repairCheck) {
  "Controlled follow-up with hinted handoff disabled on nodes 1 and 2: node 3 local SSTables contained the probe before repair = $($repairCheck.node3LocalSstableBeforeRepair), after repair = $($repairCheck.node3LocalSstableAfterRepair). Coordinator reads before/after were $($repairCheck.node3CoordinatorReadBeforeRepair)/$($repairCheck.node3CoordinatorReadAfterRepair); the pre-repair read could fetch from a peer."
} else {
  'Controlled local-SSTable verification was not run for this evidence directory; use scripts/run-cassandra-repair-check.ps1 to perform it.'
}

$batchRows = foreach ($batch in $evidence.batchResults) {
  $result = $batch.Result
  '| {0} | {1:N0} | {2:N0} | {3:N0} | {4:N2} | {5:N2} | {6:N2} | {7:N0} |' -f `
    $batch.Batch, $result.Requests, $result.SuccessfulReads, $result.ExpectedNotFound, `
    $result.ThroughputRequestsPerSecond, $result.AverageLatencyMs, `
    $result.P95LatencyMs, $result.UnexpectedResponses
}
$consistencyRows = foreach ($profile in $evidence.consistency.profiles) {
  $availability = $profile.successfulPairs / [Math]::Max(1, $profile.operations)
  '| {0} | {1:N0}/{2:N0} | {3:N0}/{2:N0} | {4:P2} | {5:N0}/{2:N0} | {6:N0} | {7:N0} | {8:N0}/{9:N0} | {10:N0}/{11:N0} | {12:N0}/{13:N0} | {14:N3}/{15:N3} | {16:N3}/{17:N3} | {18:N1} |' -f `
    $profile.profile, $profile.writeSuccess, $profile.operations, $profile.readSuccess, `
    $availability, $profile.correctReads, $profile.staleReads, $profile.missingReads, `
    $profile.writeUnavailable, $profile.readUnavailable, $profile.writeTimeouts, $profile.readTimeouts, `
    $profile.writeOtherErrors, $profile.readOtherErrors, $profile.writeAvgMs, $profile.writeP95Ms, `
    $profile.readAvgMs, $profile.readP95Ms, $profile.throughputOpsPerSec
}
$outageConsistencyRows = foreach ($profile in $evidence.consistencyDuringNodeFailure.profiles) {
  $availability = $profile.successfulPairs / [Math]::Max(1, $profile.operations)
  '| {0} | {1:N0}/{2:N0} | {3:N0}/{2:N0} | {4:P2} | {5:N0} | {6:N0} | {7:N0}/{8:N0} | {9:N0}/{10:N0} | {11:N0}/{12:N0} | {13:N3} | {14:N3} | {15:N1} |' -f `
    $profile.profile, $profile.writeSuccess, $profile.operations, $profile.correctReads, `
    $availability, $profile.staleReads, $profile.missingReads, $profile.writeUnavailable,
    $profile.readUnavailable, $profile.writeTimeouts, $profile.readTimeouts,
    $profile.writeOtherErrors, $profile.readOtherErrors, $profile.writeAvgMs,
    $profile.readAvgMs, $profile.throughputOpsPerSec
}
$load = $evidence.load
$loadRow = '| {0:N0} | {1:N0} | {2} | {3:N3} | {4:N3} | {5:N2} |' -f `
  $load.threads, $load.totalRequests, $load.startedAt, `
  $load.avgLatencyMs, $load.p95LatencyMs, $load.throughputOpsPerSec

$compactionBefore = [string] $evidence.compactionBefore
$compactionAfter = [string] $evidence.compactionAfter
$compactionMetrics = @('SSTable count', 'Space used (live)', 'Space used (total)')
$compactionRows = foreach ($metric in $compactionMetrics) {
  $escapedMetric = [Regex]::Escape($metric)
  $beforeMatch = [Regex]::Match($compactionBefore, "(?im)^\s*$escapedMetric\s*:\s*(.+)$")
  $afterMatch = [Regex]::Match($compactionAfter, "(?im)^\s*$escapedMetric\s*:\s*(.+)$")
  $before = $beforeMatch.Groups[1].Value.Trim()
  $after = $afterMatch.Groups[1].Value.Trim()
  if ($metric -eq 'SSTable count') {
    $change = ([int] $after) - ([int] $before)
    $percent = if ([int] $before -eq 0) { 0.0 } else { 100.0 * $change / [int] $before }
    $changeText = '{0:N0} ({1:N2}%)' -f $change, $percent
  } else {
    $beforeBytes = [double] $before
    $afterBytes = [double] $after
    $change = $afterBytes - $beforeBytes
    $percent = if ($beforeBytes -eq 0) { 0.0 } else { 100.0 * $change / $beforeBytes }
    $before = '{0:N0} bytes ({1:N2} MiB)' -f $beforeBytes, ($beforeBytes / 1MB)
    $after = '{0:N0} bytes ({1:N2} MiB)' -f $afterBytes, ($afterBytes / 1MB)
    $changeText = '{0:N0} bytes ({1:N2}%)' -f $change, $percent
  }
  '| {0} | {1} | {2} | {3} |' -f $metric, $before, $after, $changeText
}
$compactionTable = $compactionRows -join [Environment]::NewLine
$batchTable = $batchRows -join [Environment]::NewLine
$consistencyTable = $consistencyRows -join [Environment]::NewLine
$outageConsistencyTable = if ($evidence.consistencyDuringNodeFailure) {
  $outageConsistencyRows -join [Environment]::NewLine
} else {
  '_Not included in this historical evidence. Re-run scripts/run-cassandra-lab.ps1 to collect it._'
}
$outageConsistencyDescription = if ($evidence.consistencyDuringNodeFailure) {
  "The same four consistency profiles were measured while node 3 was stopped and two nodes remained UN. In this case the baseline is initialized with $($evidence.consistencyDuringNodeFailure.baselineWriteLevel) because ALL cannot succeed with a replica down. This is separate from the REST outage workload."
} else {
  'This scenario was added after the historical run represented by this evidence. Re-run scripts/run-cassandra-lab.ps1 to collect it.'
}
$projectionRecoverySummary = if ($evidence.projectionRecovery) {
  "Missing before = $($evidence.projectionRecovery.endpointMissingBeforeRecovery); retry succeeded = $($evidence.projectionRecovery.endpointRecovered); present after = $($evidence.projectionRecovery.endpointPresentAfterRecovery)."
} else {
  'Not included in this historical evidence. Re-run scripts/run-cassandra-lab.ps1 to collect it.'
}
$consistencyJson = $evidence.consistency | ConvertTo-Json -Depth 20
$compactionJson = $evidence.compactionConfig | ConvertTo-Json -Depth 10

$repairNote = if ($null -eq $evidence.probeVisibleBeforeRepair) {
  'Pre-repair API visibility was not retained in the interrupted run. The local-SSTable follow-up, if present, is the evidence for replica recovery.'
} elseif ($evidence.probeVisibleBeforeRepair) {
  'The API read at ONE already returned the probe before repair. This confirms availability during recovery, but does not establish whether hints or the read replica supplied it before anti-entropy repair.'
} else {
  'The API did not return the probe before repair; it returned the probe after repair. A per-node local read was not captured in this run, so treat this as supporting evidence rather than proof of which replica was repaired.'
}
$repairProbeSummary = if ($null -eq $evidence.outageProbeRowsAfterRepair) {
  'The post-repair probe count was not retained in the interrupted run.'
} else {
  "Matching API rows after repair: $($evidence.outageProbeRowsAfterRepair)."
}

$report = @"
# Cassandra experiment run

Collected: $($evidence.collectedAt)  
Cassandra: $cassandraVersion  
Cluster: $($evidence.nodesBefore) nodes UN before experiment; runtime racks: $($evidence.racksBefore -join ', '); $($evidence.nodesDuringFailure) UN during outage; $($evidence.nodesAfterRepair) UN after repair.

## Dataset and REST write load

Sent $($evidence.syntheticRequests.ToString('N0')) REST requests in $($evidence.batches) batches at concurrency $($evidence.concurrency). Each request was handled by the REST API. Three quarters were expected HTTP 200 reads and one quarter were expected HTTP 404 reads for random IDs handled by EventController. The audit interceptor wrote each request into its denormalized tables with QUORUM.

| Batch | Requests | HTTP 200 | HTTP 404 | Throughput req/s | Average ms | p95 ms | Unexpected |
|---:|---:|---:|---:|---:|---:|---:|---:|
$batchTable

Per-batch data and counts are retained in evidence.json. One slower batch is visible in the table; it is not hidden by averaging.

## Consistency comparison

Each profile ran 100 warm-up pairs followed by $($evidence.consistency.operations.ToString('N0')) measured sequential write/read pairs. Profile order was shuffled. Results describe this single local run.

| Profile | Writes succeeded | Reads succeeded | Pair availability | Exact payload reads | Stale reads | Missing reads | Unavailable write/read | Timeouts write/read | Other errors write/read | Write avg/p95 ms | Read avg/p95 ms | ops/s |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
$consistencyTable

Each measured pair first wrote a unique baseline with $($evidence.consistency.baselineWriteLevel), overwrote it with a unique value at the tested write CL, then read at the tested read CL. `correctReads` counts only exact payload matches; `staleReads` counts a returned older/different payload; `missingReads` counts successful reads that returned no row. Unavailable errors and timeouts are reported separately.

Raw response:
${fence}json
$consistencyJson
${fence}

## Read load test

The app ran the required latest-errors-by-component query against EventController data accumulated above.

| Threads | Read operations | Started at | Average ms | p95 ms | Throughput ops/s |
|---:|---:|---|---:|---:|---:|
$loadRow

## Compaction

All four audit tables report TimeWindowCompactionStrategy with one-hour windows. For the controlled storage comparison, autocompaction was disabled only for api_errors_by_component_hour on node 1. The script flushed each batch, captured tablestats, ran major compaction, waited for compaction tasks to reach zero, then captured tablestats again.

| Metric | Before major compaction | After major compaction | Change |
|---|---:|---:|---:|
$compactionTable

The row size changes are local to Cassandra node 1. Raw snapshots are tablestats-before-compaction.txt, tablestats-after-compaction.txt, and compactionstats-after.txt. Major compaction rewrites SSTables and may temporarily need additional disk space.

Table options returned by Cassandra:
${fence}json
$compactionJson
${fence}

## Node failure and repair

$outageConsistencyDescription

| Profile | Writes succeeded | Exact-value reads | Pair availability | Stale reads | Missing reads | Unavailable write/read | Timeouts write/read | Other errors write/read | Write avg ms | Read avg ms | ops/s |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
$outageConsistencyTable

Raw outage consistency results are in consistency-during-node-failure.json. An observed stale read is evidence from this run; zero stale reads does not establish a general guarantee for ONE reads.

## Partial projection recovery

The recovery demonstration deliberately writes all but the endpoint projection, confirms that it is absent, saves a repair-queue record, retries the idempotent write with the original request id, and checks that the endpoint projection is then present. Result: $projectionRecoverySummary This is application-level recovery, not an atomic Cassandra transaction. Raw result: projection-recovery.json.

The scenario stopped library-cassandra-3, sent 500 more REST requests with the app configured for QUORUM writes, observed two UN nodes, restarted the failed node, waited for all three to become UN, and ran nodetool repair library_audit from node 1. $repairProbeSummary

$repairNote

$controlledRepairNote

Repair output and node status snapshots are saved beside this report in evidence.json and nodetool-*.txt.

The compose file declares the three nodes in rack1, rack2, and rack3. Cassandra persists rack identity in node data; existing volumes do not automatically adopt changed environment values. Check the `Rack` column in `nodetool status`; to demonstrate the new logical racks, start a fresh disposable cluster with clean Cassandra volumes. The three containers still share one physical host, so this is not physical rack fault tolerance.

## Reproduction notes

This is a local run, not a hardware-independent benchmark. Keep evidence.json and the raw nodetool files with the report. Use the same request count, concurrency, Cassandra version, and machine load when comparing future runs.
"@

[IO.File]::WriteAllText($outputFile, $report, [Text.UTF8Encoding]::new($false))
Write-Output "Report rendered: $outputFile"
