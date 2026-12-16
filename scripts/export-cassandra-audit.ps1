param(
  [string] $BaseUrl = 'http://localhost:8080',
  [string] $Component = 'EventController',
  [ValidateRange(1, 168)] [int] $HoursBack = 24,
  [ValidateRange(1, 1000)] [int] $PageSize = 1000,
  [ValidateRange(1, 1000000)] [int] $Limit = 100000,
  [string] $OutputPath
)

$ErrorActionPreference = 'Stop'
$username = $env:LAB_HTTP_USER
$password = $env:LAB_HTTP_PASSWORD
if ([string]::IsNullOrWhiteSpace($username) -or [string]::IsNullOrWhiteSpace($password)) {
  throw 'Set LAB_HTTP_USER and LAB_HTTP_PASSWORD before exporting the audit log.'
}

$BaseUrl = $BaseUrl.TrimEnd('/')
if ([string]::IsNullOrWhiteSpace($OutputPath)) {
  $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
  $OutputPath = Join-Path (Get-Location) "target/cassandra-audit-$stamp.csv"
}
$OutputPath = [IO.Path]::GetFullPath($OutputPath)
$outputDirectory = Split-Path $OutputPath -Parent
New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
$headers = @{
  Authorization = 'Basic ' + [Convert]::ToBase64String(
    [Text.Encoding]::UTF8.GetBytes("${username}:${password}"))
}

$componentQuery = [Uri]::EscapeDataString($Component)
$nextToken = $null
$exported = 0
$pageNumber = 0
$utf8Bom = [Text.UTF8Encoding]::new($true)
$writer = [IO.StreamWriter]::new($OutputPath, $false, $utf8Bom)
try {
  while ($exported -lt $Limit) {
    $remaining = $Limit - $exported
    $requestedPageSize = [Math]::Min($PageSize, $remaining)
    $uri = "$BaseUrl/api/audit/component?component=$componentQuery&hoursBack=$HoursBack&pageSize=$requestedPageSize"
    if ($nextToken) {
      $uri += '&pageToken=' + [Uri]::EscapeDataString($nextToken)
    }
    $page = Invoke-RestMethod -Uri $uri -Headers $headers -TimeoutSec 60
    $items = @($page.items)
    if ($items.Count -eq 0) { break }
    $pageNumber++

    $csv = $items |
      Select-Object component, endpoint, method, path, username, status,
        durationMs, error, eventTime, requestId |
      ConvertTo-Csv -NoTypeInformation
    if ($exported -eq 0) {
      foreach ($line in $csv) { $writer.WriteLine($line) }
    } else {
      foreach ($line in ($csv | Select-Object -Skip 1)) { $writer.WriteLine($line) }
    }
    $exported += $items.Count
    $nextToken = $page.nextPageToken
    Write-Progress -Activity 'Exporting Cassandra REST audit log' `
      -Status "$exported rows exported in $pageNumber pages" `
      -PercentComplete ([Math]::Min(100, 100 * $exported / $Limit))
    if (-not $nextToken) { break }
  }
} finally {
  $writer.Dispose()
}

$manifest = [ordered]@{
  exportedAt = (Get-Date).ToString('o')
  component = $Component
  hoursBack = $HoursBack
  pageSize = $PageSize
  limit = $Limit
  exportedRows = $exported
  pages = $pageNumber
  csvPath = $OutputPath
  note = 'Sorted newest first by Cassandra clustering order; the final page may end partway through a time bucket if the limit was reached.'
}
$manifestPath = [IO.Path]::ChangeExtension($OutputPath, '.json')
[IO.File]::WriteAllText(
  $manifestPath,
  ($manifest | ConvertTo-Json -Depth 5),
  [Text.UTF8Encoding]::new($false))

Write-Output "Exported $exported Cassandra audit records in $pageNumber pages."
Write-Output "CSV: $OutputPath"
Write-Output "Manifest: $manifestPath"
