param([string[]]$Tasks = @(':app:assembleDebug', ':app:assembleRelease', ':app:testDebugUnitTest', ':app:lintDebug'), [string]$JavaHome = '')
$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
$toolsRoot = Join-Path $projectRoot '.tools'
$jdk = Get-ChildItem -LiteralPath $toolsRoot -Directory -ErrorAction SilentlyContinue | Where-Object { $_.Name -like 'jdk-17*' } | Select-Object -First 1
if (-not $JavaHome -and $jdk) { $JavaHome = $jdk.FullName }
if (-not $JavaHome) { throw '需要 JDK17或21：将官方 Adoptium Windows x64 JDK17 解压到 android/.tools/jdk-17...，或用 -JavaHome 指定已安装 JDK。' }
$gradle = Join-Path $toolsRoot 'gradle-8.11.1/bin/gradle.bat'
if (-not (Test-Path -LiteralPath $gradle)) { throw '需要将 Gradle 8.11.1 官方 bin zip 解压至 android/.tools。' }
New-Item -ItemType Directory -Force (Join-Path $toolsRoot 'tmp'), (Join-Path $toolsRoot 'home'), (Join-Path $projectRoot '.gradle-home') | Out-Null
$env:JAVA_HOME = $JavaHome
$env:ANDROID_HOME = Join-Path $toolsRoot 'sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_USER_HOME = Join-Path $toolsRoot 'home/.android'
$env:GRADLE_USER_HOME = Join-Path $projectRoot '.gradle-home'
$env:TEMP = Join-Path $toolsRoot 'tmp'
$env:TMP = $env:TEMP
$env:JAVA_TOOL_OPTIONS = "-Duser.home=$($toolsRoot.Replace('\','/'))/home -Djava.io.tmpdir=$($toolsRoot.Replace('\','/'))/tmp"
Push-Location -LiteralPath $projectRoot
try { & $gradle --no-daemon --console=plain @Tasks; if ($LASTEXITCODE -ne 0) { throw "Android 构建未通过，退出码 $LASTEXITCODE" } }
finally { Pop-Location }
