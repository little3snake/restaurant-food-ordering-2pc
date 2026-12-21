param([switch]$ServicesOnly)

$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$jar = Join-Path $PSScriptRoot 'target/restaurant-2pc-1.0.jar'
if (-not (Test-Path -LiteralPath $jar)) {
    throw 'Build the JAR first with mvn package.'
}
$pgTools = (Get-Command pg_ctl.exe).Source | Split-Path
$pgHost = '127.0.0.1'
$pgPort = 56151
$pgUser = 'restaurant_lab'
$pgDb = 'restaurant_lab'
$demoDir = Join-Path $PSScriptRoot '.manual-demo'
$cluster = Join-Path $demoDir 'postgres'
$java = (Get-Command java.exe).Source
if (Test-Path 'C:/Program Files/Java/jdk-17.0.11/bin/java.exe') {
    $java = 'C:/Program Files/Java/jdk-17.0.11/bin/java.exe'
}

New-Item -ItemType Directory -Force -Path $demoDir | Out-Null
$env:PGPASSWORD = 'restaurant_lab'
$env:LAB_JDBC_URL = "jdbc:postgresql://${pgHost}:$pgPort/$pgDb"
$env:LAB_DB_USER = $pgUser
$env:LAB_DB_PASSWORD = $env:PGPASSWORD

if (-not (Test-Path -LiteralPath (Join-Path $cluster 'PG_VERSION'))) {
    $passwordFile = Join-Path $demoDir 'init-password.txt'
    try {
        Set-Content -LiteralPath $passwordFile -Value $env:PGPASSWORD -Encoding ascii
        & "$pgTools/initdb.exe" -D $cluster -U $pgUser -A scram-sha-256 --pwfile=$passwordFile --no-locale -E UTF8
        if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL initialization failed.' }
    } finally {
        Remove-Item -LiteralPath $passwordFile -ErrorAction SilentlyContinue
    }
}

& "$pgTools/pg_ctl.exe" -D $cluster status
if ($LASTEXITCODE -ne 0) {
    & "$pgTools/pg_ctl.exe" -D $cluster -l (Join-Path $demoDir 'postgres.log') -o "-p $pgPort -h $pgHost" -w start
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL startup failed. See .manual-demo/postgres.log.' }
}

$info = & "$pgTools/psql.exe" -X -w -h $pgHost -p $pgPort -U $pgUser -d postgres -Atc "SELECT 1 FROM pg_database WHERE datname = 'restaurant_lab'"
if ($LASTEXITCODE -ne 0) { throw 'Could not connect to the demo PostgreSQL.' }
if ($info -ne '1') {
    & "$pgTools/createdb.exe" -w -h $pgHost -p $pgPort -U $pgUser $pgDb
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the demo database.' }
}

function Open-DemoWindow($title, $command) {
    $payload = '$Host.UI.RawUI.WindowTitle = ' + "'" + $title + "'" + '; ' + $command
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($payload))
    Start-Process -FilePath (Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/powershell.exe') `
        -WorkingDirectory $PSScriptRoot -ArgumentList '-NoProfile', '-NoExit', '-EncodedCommand', $encoded
}

$ports = [ordered]@{ restaurant = 5001; payment = 5004; order = 5003 }
$entryPoints = @{ restaurant = 'RestaurantService'; payment = 'PaymentService'; order = 'OrderService' }
foreach ($role in $ports.Keys) {
    $url = "http://127.0.0.1:$($ports[$role])/health"
    $alreadyRunning = $false
    try {
        $alreadyRunning = (Invoke-RestMethod -Uri $url -TimeoutSec 1).service -eq $role
    } catch {
        $alreadyRunning = $false
    }
    if (-not $alreadyRunning) {
        $fault = if ($role -eq 'payment') { '$env:FAIL_FIRST_ACK = "COMMIT"; ' } else { 'Remove-Item Env:FAIL_FIRST_ACK -ErrorAction SilentlyContinue; ' }
        Open-DemoWindow "$role on $($ports[$role])" ($fault + "& '$java' -cp '$jar' lab.$($entryPoints[$role])")
        $ready = $false
        for ($attempt = 0; $attempt -lt 20; $attempt++) {
            try {
                $ready = (Invoke-RestMethod -Uri $url -TimeoutSec 1).service -eq $role
                if ($ready) { break }
            } catch {
                Start-Sleep -Milliseconds 250
            }
        }
        if (-not $ready) { throw "Service $role failed its health check. See its terminal." }
    }
}

if (-not $ServicesOnly) {
    $psql = "& '$pgTools/psql.exe' -X -w -h '$pgHost' -p '$pgPort' -U '$pgUser' -d '$pgDb'"
    Open-DemoWindow 'PostgreSQL restaurant_lab - schemas' "$psql -P pager=off -f '.\show-state.sql'; $psql -P pager=off"
    Open-DemoWindow 'Restaurant Lab - HTTP demo' "Get-Content -LiteralPath '.\manual-demo.md'"
}
