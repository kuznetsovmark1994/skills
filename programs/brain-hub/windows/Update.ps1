[CmdletBinding()]
param()
$ErrorActionPreference='Stop'
$root=Join-Path $env:LOCALAPPDATA 'BrainHub'
$build=Join-Path $PSScriptRoot 'build'
$taskName='Codex Proxy'
$configPath=Join-Path $root 'hub-config.json'
$externalProxy=Test-Path -LiteralPath $configPath -PathType Leaf
$prerequisites=@((Join-Path $build 'BrainHub.exe'))
if(!$externalProxy){$prerequisites+=@((Join-Path $root 'xray.exe'),(Join-Path $root 'config\client.json'))}
foreach($p in $prerequisites){if(!(Test-Path -LiteralPath $p)){throw "Missing prerequisite: $p. Build first; this updater requires the existing native installation."}}
$task=Get-ScheduledTask -TaskName $taskName
if($task.Actions.Execute -ne (Join-Path $root 'BrainHub.exe')){throw 'Unexpected task executable; inspect before updating'}
$proxyPath=Join-Path $root 'status.json'
if($externalProxy){
    $config=Get-Content -LiteralPath $configPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $previousProxy=try{Get-Content -LiteralPath $proxyPath -Raw -Encoding UTF8 | ConvertFrom-Json}catch{$null}
    $expectedExits=@($config.ProxyExitIp) + @($config.FallbackProxyExitIps)
    $externalWasHealthy=$previousProxy.status -eq 'healthy' -and $previousProxy.exitIp -and $previousProxy.exitIp -in $expectedExits -and
        [datetime]$previousProxy.updated -gt (Get-Date).AddSeconds(-35)
}
$stamp=Get-Date -Format yyyyMMdd-HHmmss
$backup=Join-Path $root ('backups\hub-'+$stamp)
New-Item -ItemType Directory -Path $backup,(Join-Path $backup 'source') -Force | Out-Null
$files=@('BrainHub.exe','BrainHub.ico')
foreach($f in $files){$p=Join-Path $root $f;if(Test-Path -LiteralPath $p){Copy-Item -LiteralPath $p -Destination $backup}}
Get-ChildItem -LiteralPath (Join-Path $root 'source') -File -Filter '*.cs' | Copy-Item -Destination (Join-Path $backup 'source')
Export-ScheduledTask -TaskName $taskName | Set-Content -LiteralPath (Join-Path $backup 'task.xml') -Encoding UTF8
$recordersBefore=@(Get-CimInstance Win32_Process -Filter "Name='pythonw.exe'" | Where-Object {$_.CommandLine -like '*recorder.py*'} | Select-Object -ExpandProperty ProcessId)
function Stop-Center {
    Disable-ScheduledTask -TaskName $taskName | Out-Null
    Stop-ScheduledTask -TaskName $taskName
    $deadline=(Get-Date).AddSeconds(12)
    do {Start-Sleep -Milliseconds 250;$active=Get-Process -Name BrainHub -ErrorAction SilentlyContinue | Where-Object Path -eq (Join-Path $root 'BrainHub.exe')}while($active -and (Get-Date) -lt $deadline)
    if($active){throw 'Center is still running; not replacing its executable'}
}
try {
    Stop-Center
    foreach($f in @('BrainHub.exe')){Copy-Item -LiteralPath (Join-Path $build $f) -Destination $root -Force}
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'assets\BrainHub.ico') -Destination $root -Force
    Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'src') -Filter '*.cs' -File | Copy-Item -Destination (Join-Path $root 'source') -Force
    $started=Get-Date
    Enable-ScheduledTask -TaskName $taskName | Out-Null
    Start-ScheduledTask -TaskName $taskName
    # Require a fresh report from all components and preserve a working proxy route.
    $deadline=(Get-Date).AddSeconds(90);$ok=$false
    do {
        Start-Sleep -Seconds 1
        $path=Join-Path $root 'hub-status.json'
        if((Test-Path -LiteralPath $path) -and (Test-Path -LiteralPath $proxyPath)){try{
            $state=Get-Content -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json
            $proxy=Get-Content -LiteralPath $proxyPath -Raw -Encoding UTF8 | ConvertFrom-Json
            $proxyReady=$proxy.status -in 'healthy','paused'
            if($externalProxy){
                $reportedExit=$proxy.status -eq 'healthy' -and $proxy.exitIp -and $proxy.exitIp -in $expectedExits
                $reportedOutage=!$externalWasHealthy -and $proxy.status -in 'upstream-unavailable','unexpected-exit'
                $proxyReady=$proxy.proxyPort -eq $config.ProxyPort -and ($reportedExit -or $reportedOutage)
            }
            $ok=([datetime]$state.updated -gt $started) -and @($state.components).Count -eq 3 -and
                ([datetime]$proxy.updated -gt $started) -and $proxyReady
        }catch{$ok=$false}}
    }while(!$ok -and (Get-Date) -lt $deadline)
    if(!$ok){throw 'No fresh component report from the updated center'}
} catch {
    $failure=$_
    Stop-Center
    foreach($f in $files){$p=Join-Path $backup $f;if(Test-Path -LiteralPath $p){Copy-Item -LiteralPath $p -Destination $root -Force}}
    Get-ChildItem -LiteralPath (Join-Path $backup 'source') -Filter '*.cs' -File | Copy-Item -Destination (Join-Path $root 'source') -Force
    Enable-ScheduledTask -TaskName $taskName | Out-Null
    Start-ScheduledTask -TaskName $taskName
    throw $failure
}
$recordersAfter=@(Get-CimInstance Win32_Process -Filter "Name='pythonw.exe'" | Where-Object {$_.CommandLine -like '*recorder.py*'} | Select-Object -ExpandProperty ProcessId)
$result=[pscustomobject]@{updated=(Get-Date).ToString('o');backup=$backup;recorderPidsBefore=$recordersBefore;recorderPidsAfter=$recordersAfter;components=$state.components}
$result | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $build 'last-update.json') -Encoding UTF8
$result | ConvertTo-Json -Depth 6
