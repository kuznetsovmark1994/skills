[CmdletBinding()]
param()
$ErrorActionPreference='Stop'
$vswhere=Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
if(!(Test-Path -LiteralPath $vswhere)){throw 'Visual Studio Build Tools with the C++ workload and Windows SDK are required.'}
$installation=& $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if(!$installation){throw 'Visual Studio C++ tools not found.'}
$build=Join-Path $PSScriptRoot 'build'
New-Item -ItemType Directory -Path $build -Force | Out-Null
$batch=Join-Path $build 'proxyguard-build.cmd'
@'
@echo off
call "%BRAINHUB_WFP_VCVARS%" >nul
if errorlevel 1 exit /b %errorlevel%
cl.exe /nologo /W4 /WX /O2 /EHsc /std:c++17 /MT /utf-8 /DUNICODE /D_UNICODE /Fo"%BRAINHUB_WFP_BUILD%\ProxyGuard.obj" /Fe"%BRAINHUB_WFP_BUILD%\ProxyGuard.exe" "%BRAINHUB_WFP_SOURCE%" /link fwpuclnt.lib ws2_32.lib user32.lib iphlpapi.lib userenv.lib advapi32.lib
exit /b %errorlevel%
'@ | Set-Content -LiteralPath $batch -Encoding ascii
$env:BRAINHUB_WFP_VCVARS=Join-Path $installation 'VC\Auxiliary\Build\vcvars64.bat'
$env:BRAINHUB_WFP_BUILD=$build
$env:BRAINHUB_WFP_SOURCE=Join-Path $PSScriptRoot 'src\ProxyGuard.cpp'
& $env:ComSpec /d /c $batch
if($LASTEXITCODE -ne 0){throw 'ProxyGuard build failed.'}
Get-FileHash -LiteralPath (Join-Path $build 'ProxyGuard.exe') -Algorithm SHA256
