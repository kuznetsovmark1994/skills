[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateRange(1,65535)][int]$ProxyPort,
    [Parameter(Mandatory)][string]$ProxyExitIp,
    [Parameter(Mandatory)][string]$RecorderPath,
    [Parameter(Mandatory)][string]$PythonPath,
    [Parameter(Mandatory)][string]$AudioStatusPath,
    [Parameter(Mandatory)][string]$DoctorStatusPath,
    [Parameter(Mandatory)][string]$StopFlagPath,
    [switch]$ManageRecorder
)
$ErrorActionPreference = 'Stop'
$localAppData = [Environment]::GetFolderPath('LocalApplicationData')
$root = Join-Path $localAppData 'BrainHub'
$build = Join-Path $PSScriptRoot 'build'
$taskName = 'Codex Proxy'
$shortcutPath = Join-Path ([Environment]::GetFolderPath('Programs')) 'Brain Hub.lnk'
if ((Test-Path -LiteralPath $root) -or (Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue)) {
    throw 'Brain Hub already has an installation or task. Use Update.ps1 for an existing installation.'
}
if (Test-Path -LiteralPath $shortcutPath) { throw 'A Brain Hub Start menu shortcut already exists.' }
$expectedAddress = [ipaddress]$ProxyExitIp
if ($expectedAddress.AddressFamily -ne 'InterNetwork' -or $expectedAddress.ToString() -cne $ProxyExitIp) {
    throw 'Provide the expected public IPv4 reported by the proxy owner.'
}
foreach ($name in 'RecorderPath','PythonPath','AudioStatusPath','DoctorStatusPath','StopFlagPath') {
    $path = Get-Variable -Name $name -ValueOnly
    if (![IO.Path]::IsPathRooted($path) -or [IO.Path]::GetPathRoot($path).Length -lt 3) {
        throw "Provide an absolute path for $name."
    }
}
if ($ManageRecorder -and [IO.Path]::GetFileName($AudioStatusPath) -ne 'status.json') {
    throw 'The managed recorder writes status.json under its configured log directory.'
}
$executables = 'BrainHub.exe'
foreach ($file in $executables) {
    if (!(Test-Path -LiteralPath (Join-Path $build $file) -PathType Leaf)) { throw 'Run Build.ps1 first.' }
}
$settings = @{
    ProxyPort = $ProxyPort; ProxyExitIp = $ProxyExitIp
    RecorderPath = $RecorderPath; PythonPath = $PythonPath; AudioStatusPath = $AudioStatusPath
    DoctorStatusPath = $DoctorStatusPath; StopFlagPath = $StopFlagPath; ManageRecorder = $ManageRecorder.IsPresent
}
$stage = Join-Path $localAppData ('BrainHub.install-' + [guid]::NewGuid().ToString('N'))
New-Item -Path $stage -ItemType Directory | Out-Null
foreach ($directory in 'control','logs','source') {
    New-Item -Path (Join-Path $stage $directory) -ItemType Directory | Out-Null
}
foreach ($file in $executables) { Copy-Item -LiteralPath (Join-Path $build $file) -Destination $stage }
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'assets\BrainHub.ico') -Destination $stage
Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'src') -Filter '*.cs' -File |
    Copy-Item -Destination (Join-Path $stage 'source')
[IO.File]::WriteAllText((Join-Path $stage 'hub-config.json'), ($settings | ConvertTo-Json), [Text.UTF8Encoding]::new($false))
[IO.Directory]::Move($stage, $root)

$registered = $false
try {
    $user = [Security.Principal.WindowsIdentity]::GetCurrent().Name
    $action = New-ScheduledTaskAction -Execute (Join-Path $root 'BrainHub.exe') -WorkingDirectory $root
    $trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
    $principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
    $taskSettings = New-ScheduledTaskSettingsSet -MultipleInstances IgnoreNew -ExecutionTimeLimit ([timespan]::Zero) `
        -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
    Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger -Principal $principal `
        -Settings $taskSettings -Description 'Brain Hub user tray' | Out-Null
    $registered = $true
    $started = Get-Date
    Start-ScheduledTask -TaskName $taskName
    $statusPath = Join-Path $root 'hub-status.json'
    $deadline = $started.AddSeconds(45)
    do {
        Start-Sleep -Milliseconds 500
        $state = $null
        if (Test-Path -LiteralPath $statusPath) {
            try { $state = Get-Content -LiteralPath $statusPath -Raw -Encoding UTF8 | ConvertFrom-Json } catch [IO.IOException] { }
        }
        $ready = $null -ne $state -and @($state.components).Count -eq 3 -and [datetime]$state.updated -ge $started
    } until ($ready -or (Get-Date) -ge $deadline)
    if (!$ready) { throw 'Brain Hub did not produce a fresh three-component status.' }

    $shell = New-Object -ComObject WScript.Shell
    $link = $shell.CreateShortcut($shortcutPath)
    $link.TargetPath = Join-Path $root 'BrainHub.exe'
    $link.Arguments = '--show'
    $link.WorkingDirectory = $root
    $link.IconLocation = Join-Path $root 'BrainHub.ico'
    $link.Save()
    $state.components | Select-Object name,state,title
} catch {
    if ($registered) {
        Stop-ScheduledTask -TaskName $taskName
        Unregister-ScheduledTask -TaskName $taskName -Confirm:$false
    }
    # Keep logs from a failed first launch in the uniquely named sibling directory.
    [IO.Directory]::Move($root, $stage)
    Write-Warning "Installation logs retained at $stage"
    throw
}
