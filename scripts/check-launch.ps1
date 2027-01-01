#Requires -Version 7.4
# CI smoke test after start.cmd --build-only. Never use the user's H2 database.
$ErrorActionPreference = 'Stop'
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$listener.Start()
try { $port = $listener.LocalEndpoint.Port } finally { $listener.Stop() }
$base = "http://127.0.0.1:$port"
$launcher = Start-Process -FilePath cmd.exe -WindowStyle Hidden -PassThru `
    -WorkingDirectory (Split-Path $PSScriptRoot -Parent) `
    -ArgumentList "/d /c start.cmd --no-browser --lang=en --port=$port" `
    -Environment @{ CI = 'true'; SPRING_DATASOURCE_URL = 'jdbc:h2:mem:launcher' }
try {
    $deadline = [DateTime]::UtcNow.AddSeconds(90)
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($launcher.HasExited) { throw "start.cmd exited early with code $($launcher.ExitCode)" }
        try {
            # The API can return 503 while startup checks are still running.
            $status = Invoke-RestMethod "$base/api/readiness" -TimeoutSec 2 -NoProxy `
                -MaximumRedirection 0 -SkipHttpErrorCheck -StatusCodeVariable code
            if ($code -eq 200 -and $status.application -eq 'RelayDesk' -and $status.ready -eq $true) {
                $page = Invoke-WebRequest "$base/?lang=en" -TimeoutSec 5 -NoProxy -MaximumRedirection 0
                if ($page.StatusCode -ne 200 -or $page.Content -notmatch '<!doctype html>' -or
                    $page.Content -notmatch 'RelayDesk' -or $page.Content -notmatch 'id="app"') {
                    throw 'Missing RelayDesk console'
                }
                Write-Host "RelayDesk ready on $base (GET /api/readiness $code, GET /?lang=en $($page.StatusCode))"
                return
            }
        } catch [System.Net.Http.HttpRequestException], [System.Threading.Tasks.TaskCanceledException] {
            # The server may not yet be listening while Spring Boot starts.
        }
        Start-Sleep -Seconds 1
    }
    throw 'RelayDesk did not become ready in 90 seconds'
} finally {
    if (-not $launcher.HasExited) { $launcher.Kill($true); $launcher.WaitForExit() }
    $launcher.Dispose()
}
