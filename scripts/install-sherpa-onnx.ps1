param(
    [string]$Version = "2.0.3",
    [ValidateSet("win-x64", "win-arm64", "linux-x64", "linux-aarch64", "osx-x64", "osx-aarch64")]
    [string]$Platform = "win-x64"
)

# Downloads sherpa-onnx official release Java assets and installs them into the
# local Maven repository. sherpa-onnx is not published to Maven Central; the
# coordinates below mirror the official release asset names:
#   com.k2fsa.sherpa.onnx:sherpa-onnx-jvm
#   com.k2fsa.sherpa.onnx:sherpa-onnx-native-lib-<platform>

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"

$baseUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$Version"
$workDir = Join-Path $env:TEMP "sherpa-onnx-$Version"
New-Item -ItemType Directory -Force $workDir | Out-Null

$mvn = (Get-Command mvn -ErrorAction SilentlyContinue).Source
if (-not $mvn) {
    $mvn = Get-ChildItem "$env:USERPROFILE\.m2\wrapper\dists\*\*\bin\mvn.cmd" -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $mvn) { throw "mvn not found: install Maven or Maven Wrapper first." }

$assets = @(
    @{ artifactId = "sherpa-onnx-jvm"; file = "sherpa-onnx-jvm-$Version.jar" },
    @{ artifactId = "sherpa-onnx-native-lib-$Platform"; file = "sherpa-onnx-native-lib-$Platform-$Version.jar" }
)

foreach ($asset in $assets) {
    $target = Join-Path $workDir $asset.file
    if (-not (Test-Path $target)) {
        $url = "$baseUrl/$($asset.file)"
        Write-Host "Downloading $url"
        Invoke-WebRequest -Uri $url -OutFile $target -TimeoutSec 600
    }
    Write-Host "Installing $($asset.artifactId):$Version"
    & $mvn -q org.apache.maven.plugins:maven-install-plugin:3.1.3:install-file `
        "-Dfile=$target" `
        "-DgroupId=com.k2fsa.sherpa.onnx" `
        "-DartifactId=$($asset.artifactId)" `
        "-Dversion=$Version" `
        "-Dpackaging=jar"
    if ($LASTEXITCODE -ne 0) { throw "install-file failed: $($asset.artifactId)" }
}

Write-Host "Done: com.k2fsa.sherpa.onnx:sherpa-onnx-jvm:$Version and native-lib-$Platform installed."
