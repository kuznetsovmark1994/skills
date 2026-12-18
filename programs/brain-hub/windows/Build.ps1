[CmdletBinding()]
param([switch]$SkipTests)
$ErrorActionPreference='Stop'
$compiler=Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if(!(Test-Path -LiteralPath $compiler)){throw '.NET Framework 4.x C# compiler is required on Windows x64'}
$build=Join-Path $PSScriptRoot 'build'
New-Item -ItemType Directory -Path $build -Force | Out-Null
$refs=@('/reference:System.Web.Extensions.dll','/reference:System.Windows.Forms.dll','/reference:System.Drawing.dll','/reference:System.Management.dll')
$common=@('/nologo','/optimize+','/platform:x64','/codepage:65001')+$refs
$sources=@('ProxyApp.cs','ProxyEngine.cs','HubSettings.cs','HubComponents.cs','HubView.cs','ChromeLauncher.cs','ConnectionMonitor.cs') | ForEach-Object {Join-Path $PSScriptRoot ('src\'+$_)}
& $compiler @common /target:winexe ('/win32icon:'+(Join-Path $PSScriptRoot 'assets\BrainHub.ico')) ('/out:'+(Join-Path $build 'BrainHub.exe')) @sources
if($LASTEXITCODE -ne 0){throw 'Hub compilation failed'}
# Tests were tied to the original personal setup and were removed; add your own HubTests.cs here.
Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'BrainHub.exe') | Select-Object Hash,Path
