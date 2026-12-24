# 在原生 PowerShell（无需 Git Bash）下构建自研 C wrapper tela_audio。
# 支持 Windows w64devkit (MinGW gcc) 或 Visual Studio MSVC。
param(
    [string]$BuildDir = "",
    [string]$Generator = "",
    [string]$Arch = "",
    [int]$Jobs = 8
)

$ErrorActionPreference = "Stop"
$Root = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if (-not $BuildDir) { $BuildDir = Join-Path $Root "native\build" }

$W64 = $env:W64DEVKIT_HOME
if (-not $W64) { $W64 = Join-Path $env:USERPROFILE "Softwares\w64devkit" }

$cmakeCmd = (Get-Command cmake -ErrorAction SilentlyContinue).Source
if (-not $cmakeCmd) {
    $localCmake = Join-Path $W64 "bin\cmake.exe"
    if (Test-Path $localCmake) { $cmakeCmd = $localCmake }
}
if (-not $cmakeCmd) { throw "找不到 cmake：请安装 CMake 或设置 W64DEVKIT_HOME 指向 w64devkit 目录" }

# 把 w64devkit bin 放进 PATH（提供 gcc/make/ninja/ar 等）
if (Test-Path (Join-Path $W64 "bin\gcc.exe")) {
    $w64Bin = Join-Path $W64 "bin"
    if (($env:Path -split ';') -notcontains $w64Bin) { $env:Path = "$w64Bin;$env:Path" }
}

$genArgs = @()
$archArgs = @()
$compilerArgs = @()
if ($Arch) {
    if (-not $Generator -or $Generator -notlike "Visual Studio*") {
        throw "-Arch 仅支持 Visual Studio 系列生成器（-A 参数为 VS 专属），请同时传 -Generator ""Visual Studio 17 2022"""
    }
    $archArgs = @("-A", $Arch)
}
if ($Generator) {
    $genArgs = @("-G", $Generator)
} else {
    $ninja = Get-Command ninja -ErrorAction SilentlyContinue
    $gcc = Get-Command gcc -ErrorAction SilentlyContinue
    $make = Get-Command make -ErrorAction SilentlyContinue
    if ($ninja -and $gcc) {
        $genArgs = @("-G", "Ninja")
        $env:CC = $gcc.Source
        $compilerArgs = @("-DCMAKE_C_COMPILER_WORKS=TRUE", "-DCMAKE_C_COMPILER_ID=GNU")
    } elseif ($make -and $gcc) {
        $genArgs = @("-G", "Unix Makefiles")
        $env:CC = $gcc.Source
        $compilerArgs = @("-DCMAKE_C_COMPILER_WORKS=TRUE", "-DCMAKE_C_COMPILER_ID=GNU")
    }
}

Write-Host "[build-native] CMake configure -> $BuildDir (gen=$($genArgs -join ' '))"
& $cmakeCmd -S (Join-Path $Root "native") -B $BuildDir @genArgs @archArgs @compilerArgs -DCMAKE_BUILD_TYPE=Release -Wno-deprecated -Wno-policy
if ($LASTEXITCODE -ne 0) { throw "CMake configure 失败 (exit=$LASTEXITCODE)" }

& $cmakeCmd --build $BuildDir --config Release --parallel $Jobs
if ($LASTEXITCODE -ne 0) { throw "CMake build 失败 (exit=$LASTEXITCODE)" }

$dllRelease = Join-Path $BuildDir "Release\tela_audio.dll"
if (Test-Path $dllRelease) {
    Copy-Item -Force $dllRelease (Join-Path $BuildDir "tela_audio.dll")
    $exeRelease = Join-Path $BuildDir "Release\test_ta.exe"
    if (Test-Path $exeRelease) { Copy-Item -Force $exeRelease (Join-Path $BuildDir "test_ta.exe") }
}

$testExe = Join-Path $BuildDir "test_ta.exe"
if (-not (Test-Path $testExe)) { $testExe = Join-Path $BuildDir "Release\test_ta.exe" }
if (-not (Test-Path $testExe)) { throw "未找到 test_ta 测试程序" }

$dllFile = Join-Path $BuildDir "tela_audio.dll"
$dllDir = if (Test-Path $dllFile) { Split-Path $dllFile -Parent } else { Split-Path $testExe -Parent }
$env:Path = "$dllDir;$env:Path"
Write-Host "[build-native] 运行原生 C 测试 $testExe"
& $testExe
if ($LASTEXITCODE -ne 0) { throw "原生 C 测试失败 (exit=$LASTEXITCODE)" }
Write-Host "[build-native] 完成。产物目录: $BuildDir"
