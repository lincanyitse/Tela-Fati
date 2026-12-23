# 下载 sherpa-onnx 官方 Release Java API 与平台 native jar 到本地 Maven 仓库。
# 若 github.com 直连超时/重置，回退使用官方 IP 通过 curl.exe --resolve 直连（保持 TLS 证书校验，不经第三方镜像）。
param(
    [string]$Version = "2.0.3",
    [ValidateSet("auto", "all", "win-x64", "win-arm64", "linux-x64", "linux-aarch64", "osx-x64", "osx-aarch64")]
    [string]$Platform = "auto",
    [string]$MavenRepoLocal = ""
)

$ErrorActionPreference = "Stop"
if ($Platform -eq "auto") {
    $os = if ($env:OS -eq "Windows_NT") { "win" } elseif ($IsMacOS) { "osx" } else { "linux" }
    $isArm = [Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString() -eq "Arm64"
    if ($os -eq "win") { $Platform = if ($isArm) { "win-arm64" } else { "win-x64" } }
    else { $Platform = if ($isArm) { "$os-aarch64" } else { "$os-x64" } }
}

if ($MavenRepoLocal) { $repo = $MavenRepoLocal }
elseif ($env:MAVEN_REPO_LOCAL) { $repo = $env:MAVEN_REPO_LOCAL }
else { $repo = Join-Path $env:USERPROFILE ".m2\repository" }

$cacheDir = if ($env:TA_SHERPA_CACHE_DIR) { $env:TA_SHERPA_CACHE_DIR } else { Join-Path $HOME ".cache\tela-audio-deps\sherpa" }
New-Item -ItemType Directory -Force $cacheDir | Out-Null

$curl = Join-Path $env:SystemRoot "System32\curl.exe"
if (-not (Test-Path $curl)) { $curl = (Get-Command curl.exe -ErrorAction SilentlyContinue).Source }

function Test-IsZip([string]$Path) {
    if (-not (Test-Path $Path) -or (Get-Item $Path).Length -lt 1000) { return $false }
    $fs = [IO.File]::OpenRead($Path)
    try { $b1 = $fs.ReadByte(); $b2 = $fs.ReadByte() } finally { $fs.Close() }
    return ($b1 -eq 0x50 -and $b2 -eq 0x4B)
}

function Download-Asset([string]$Url, [string]$OutFile) {
    if (Test-IsZip $OutFile) { Write-Host "[sherpa] 使用缓存 $OutFile"; return }
    $tmp = "$OutFile.part"
    Remove-Item $tmp -Force -ErrorAction SilentlyContinue

    & $curl -fSL --connect-timeout 8 --max-time 600 -o $tmp $Url 2>$null
    if ($LASTEXITCODE -eq 0 -and (Test-IsZip $tmp)) { Move-Item -Force $tmp $OutFile; return }
    Remove-Item $tmp -Force -ErrorAction SilentlyContinue

    Write-Host "[sherpa] 直连 github.com 失败，回退 --resolve 官方 IP 直连..."
    foreach ($ip in @("20.27.177.113", "20.247.166.64", "140.82.114.3", "140.82.112.3", "20.200.245.247")) {
        & $curl -fSL --resolve "github.com:443:$ip" --connect-timeout 6 --max-time 600 -o $tmp $Url 2>$null
        if ($LASTEXITCODE -eq 0 -and (Test-IsZip $tmp)) {
            Move-Item -Force $tmp $OutFile
            Write-Host "[sherpa] 通过官方 IP $ip 下载成功: $OutFile"
            return
        }
        Remove-Item $tmp -Force -ErrorAction SilentlyContinue
    }
    throw "无法下载 $Url"
}

function Install-Artifact([string]$Artifact, [string]$File) {
    $targetDir = Join-Path $repo "com\k2fsa\sherpa\onnx\$Artifact\$Version"
    New-Item -ItemType Directory -Force $targetDir | Out-Null
    Copy-Item -Force $File (Join-Path $targetDir "$Artifact-$Version.jar")
    $pom = @"
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.k2fsa.sherpa.onnx</groupId>
  <artifactId>$Artifact</artifactId>
  <version>$Version</version>
  <packaging>jar</packaging>
</project>
"@
    Set-Content -Encoding ASCII (Join-Path $targetDir "$Artifact-$Version.pom") $pom
    Write-Host "[sherpa] 已安装: com.k2fsa.sherpa.onnx:$Artifact`:$Version"
}

$base = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$Version"
$jvmFile = "sherpa-onnx-jvm-$Version.jar"
Download-Asset "$base/$jvmFile" (Join-Path $cacheDir $jvmFile)
Install-Artifact "sherpa-onnx-jvm" (Join-Path $cacheDir $jvmFile)

$platforms = if ($Platform -eq "all") { @("win-x64", "win-arm64", "linux-x64", "linux-aarch64", "osx-x64", "osx-aarch64") } else { @($Platform) }
foreach ($p in $platforms) {
    $f = "sherpa-onnx-native-lib-$p-$Version.jar"
    Download-Asset "$base/$f" (Join-Path $cacheDir $f)
    Install-Artifact "sherpa-onnx-native-lib-$p" (Join-Path $cacheDir $f)
}
Write-Host "[sherpa] 完成。"
