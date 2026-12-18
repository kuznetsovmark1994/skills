[CmdletBinding()]
param([ValidateSet('Install','Status','Remove','RemoveClaude','RemoveClaudeHardening')][string]$Action='Install')
$ErrorActionPreference='Stop'
$hub=Join-Path $env:LOCALAPPDATA 'BrainHub'
if(!(Test-Path -LiteralPath (Join-Path $hub 'BrainHub.exe'))){throw 'Brain Hub installation not found.'}
$guard=Join-Path $hub 'guard'
$exe=Join-Path $guard 'ProxyGuard.exe'
$receipt=Join-Path $guard ($Action.ToLowerInvariant()+'-'+(Get-Date -Format yyyyMMdd-HHmmss)+'.log')

if($Action -ne 'Install'){
    if(!(Test-Path -LiteralPath $exe)){throw 'ProxyGuard executable not found.'}
    if($Action -eq 'Status'){
        $statusOutput=@(& $exe status)
        if($LASTEXITCODE -eq 0){$statusOutput;return}
        if(($statusOutput -join ' ') -notmatch '0x5$'){throw ($statusOutput -join ' ')}
    }
    $verb=switch($Action){
        'RemoveClaude' {'remove-additional'}
        'RemoveClaudeHardening' {'remove-claude-hardening'}
        default {$Action.ToLowerInvariant()}
    }
    $process=Start-Process -FilePath $exe -ArgumentList @($verb,('"'+$receipt+'"')) -Verb RunAs -WindowStyle Hidden -PassThru -Wait
    if(Test-Path -LiteralPath $receipt){Get-Content -LiteralPath $receipt}
    if($process.ExitCode -ne 0){throw "ProxyGuard $Action failed."}
    return
}

$build=Join-Path $PSScriptRoot 'build\ProxyGuard.exe'
if(!(Test-Path -LiteralPath $build)){throw 'Run Build-ProxyGuard.ps1 first.'}
$status=Get-Content -Raw -LiteralPath (Join-Path $hub 'status.json')|ConvertFrom-Json
$ip=[Net.IPAddress]::None
if($status.status -ne 'healthy' -or ![Net.IPAddress]::TryParse([string]$status.exitIp,[ref]$ip)){
    throw 'Brain Hub has no verified Xray connection.'
}
$chrome=@($env:ProgramFiles,${env:ProgramFiles(x86)},$env:LOCALAPPDATA) | ForEach-Object {
    Join-Path $_ 'Google\Chrome\Application\chrome.exe'
} | Where-Object {Test-Path -LiteralPath $_} | Select-Object -First 1
if(!$chrome){throw 'Google Chrome installation not found.'}

New-Item -ItemType Directory -Path $guard -Force | Out-Null
Copy-Item -LiteralPath $build -Destination $exe -Force
$checks=Join-Path (Join-Path $PSScriptRoot 'build') ('proxyguard-verify-'+[Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $checks | Out-Null
$confirmation=Join-Path $checks 'confirmed'

function Invoke-ChromeCheck([string]$Mode,[string]$Url,[Net.Sockets.TcpListener]$Listener){
    $profile=Join-Path $checks ($Mode+'-'+[Guid]::NewGuid().ToString('N'))
    $proxyArg=if($Mode -eq 'proxy'){'--proxy-server=http://127.0.0.1:18080'}else{'--no-proxy-server'}
    $start=[Diagnostics.ProcessStartInfo]::new($chrome)
    $start.Arguments=$proxyArg+' --headless --timeout=5000 --disable-quic --disable-background-networking --disable-extensions --disable-sync --no-first-run --no-default-browser-check --user-data-dir="'+$profile+'" --dump-dom '+$Url
    $start.UseShellExecute=$false
    $start.CreateNoWindow=$true
    $start.RedirectStandardOutput=$true
    $start.RedirectStandardError=$true
    $browser=[Diagnostics.Process]::Start($start)
    try {
        $output=$browser.StandardOutput.ReadToEndAsync()
        $diagnostics=$browser.StandardError.ReadToEndAsync()
        $arrived=$false
        $clock=[Diagnostics.Stopwatch]::StartNew()
        while(!$browser.WaitForExit(100)){
            if($null -ne $Listener -and $Listener.Pending()){
                $arrived=$true
                $peer=$Listener.AcceptTcpClient()
                $peer.Dispose()
            }
            if($clock.Elapsed.TotalSeconds -gt 10){throw "Chrome $Mode probe timed out."}
        }
        if(!$output.Wait(500) -or !$diagnostics.Wait(500)){throw "Chrome $Mode probe produced incomplete output."}
        $expected='(?:>|[\r\n])ip='+[regex]::Escape($ip.ToString())+'(?:<|[\r\n])'
        [pscustomobject]@{
            SocketArrived=$arrived -or ($null -ne $Listener -and $Listener.Pending())
            ExpectedExit=$browser.ExitCode -eq 0 -and $output.Result -match $expected
        }
    } finally {
        if(!$browser.HasExited){
            $browser.Kill($true)
            $browser.WaitForExit(3000) | Out-Null
        }
        $browser.Dispose()
    }
}

function Get-AppRoute([string]$Filter,[string]$PathPattern){
    $paths=Get-CimInstance Win32_Process -Filter $Filter
    $running=@($paths | Where-Object {$_.ExecutablePath -match $PathPattern})
    $connections=@(Get-NetTCPConnection -State Established -ErrorAction SilentlyContinue | Where-Object OwningProcess -in $running.ProcessId)
    [pscustomobject]@{
        Processes=$running.Count
        ThroughProxy=@($connections | Where-Object {$_.RemoteAddress -eq '127.0.0.1' -and $_.RemotePort -eq 18080}).Count
        Other=@($connections | Where-Object {$_.RemoteAddress -ne '127.0.0.1' -or $_.RemotePort -ne 18080}).Count
    }
}

$codexFilter="Name='ChatGPT.exe' OR Name='codex.exe'"
$codexPaths='\\OpenAI\.Codex_.*\\app\\ChatGPT\.exe$|\\OpenAI\\Codex\\bin\\.+\\codex\.exe$'
$claudeFilter="Name='Claude.exe'"
$claudePath='\\Claude_.*_pzs8sxrjxfjjc\\app\\Claude\.exe$'
$listener=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
$listener.Start()
try {
    $url='http://127.0.0.1:'+$listener.LocalEndpoint.Port+'/'
    $already=& $exe status 2>$null
    $baselineKnown=$LASTEXITCODE -eq 0 -and ($already -join ' ') -match 'Persistent block filters: 0/'
    if($baselineKnown){
        $baseline=Invoke-ChromeCheck 'direct' $url $listener
        if(!$baseline.SocketArrived){throw 'The isolated Chrome direct probe failed before any new policy was applied.'}
        while($listener.Pending()){
            $peer=$listener.AcceptTcpClient()
            $peer.Dispose()
        }
    }
    $codexBefore=Get-AppRoute $codexFilter $codexPaths
    $process=Start-Process -FilePath $exe -ArgumentList @('apply',('"'+$receipt+'"'),('"'+$confirmation+'"')) -Verb RunAs -WindowStyle Hidden -PassThru
    try {
        $ready=$false
        while(!$process.HasExited){
            if((Test-Path -LiteralPath $receipt) -and (Get-Content -Raw -LiteralPath $receipt) -match 'Ready for post-install validation'){
                $ready=$true
                break
            }
            Start-Sleep -Milliseconds 250
        }
        if(!$ready){throw 'WFP preflight failed.'}
        $positive=Invoke-ChromeCheck 'proxy' 'https://www.cloudflare.com/cdn-cgi/trace' $null
        if(!$positive.ExpectedExit){throw 'Chrome could not verify the expected exit through Xray.'}
        $negative=Invoke-ChromeCheck 'direct' $url $listener
        if($negative.SocketArrived){throw 'Chrome bypass reached the local direct test listener.'}
        $codexAfter=Get-AppRoute $codexFilter $codexPaths
        if($codexAfter.Other -ne 0 -or ($codexBefore.ThroughProxy -gt 0 -and $codexAfter.ThroughProxy -eq 0)){
            throw 'Live Codex connections did not verify.'
        }
        $claude=Get-AppRoute $claudeFilter $claudePath
        if($claude.ThroughProxy -eq 0){
            # TODO(agent): start Claude Desktop here (MSIX alias) so its live connections can be verified.
            Start-Process -FilePath 'explorer.exe' -ArgumentList 'shell:AppsFolder\Claude_pzs8sxrjxfjjc!Claude'
            $deadline=[DateTime]::UtcNow.AddSeconds(23)
            do {
                Start-Sleep -Milliseconds 750
                $claude=Get-AppRoute $claudeFilter $claudePath
            }while($claude.ThroughProxy -eq 0 -and [DateTime]::UtcNow -lt $deadline)
        }
        if($claude.ThroughProxy -eq 0 -or $claude.Other -ne 0){throw 'Claude Desktop did not verify through Xray.'}
        Set-Content -LiteralPath $confirmation -Value 'Validated'
        $process.WaitForExit(5000) | Out-Null
        if(!$process.HasExited -or $process.ExitCode -ne 0){throw 'Policy install confirmation failed.'}
        [pscustomobject]@{ChromeProxy='Verified';ChromeDirect='Blocked';CodexProxyConnections=$codexAfter.ThroughProxy;ClaudeProxyConnections=$claude.ThroughProxy;Receipt=$receipt}
    } catch {
        if(!$process.HasExited){$process.WaitForExit(65000) | Out-Null}
        throw
    } finally {
        if(Test-Path -LiteralPath $receipt){Get-Content -LiteralPath $receipt}
        $process.Dispose()
    }
} finally {
    $listener.Stop()
}
