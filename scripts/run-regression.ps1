param(
    [switch]$SkipBuild,
    [switch]$SkipDedicated,
    [switch]$SkipLan
)

$ErrorActionPreference = 'Stop'

function Invoke-GradleBuild {
    param(
        [hashtable]$Target,
        [string]$GradleBat,
        [string]$OriginalPath
    )

    if (-not (Test-Path $Target.javaHome)) {
        throw "Missing JDK: $($Target.javaHome)"
    }

    Write-Host "==> Building $($Target.name)"
    $env:JAVA_HOME = $Target.javaHome
    $env:Path = (Join-Path $Target.javaHome 'bin') + ';' + $OriginalPath

    Push-Location $Target.projectDir
    try {
        & $GradleBat '--no-daemon' '--project-cache-dir' $Target.projectCacheDir 'build'
        if ($LASTEXITCODE -ne 0) {
            throw "Build failed for $($Target.name)"
        }
        if ($Target.ContainsKey('jarSyncSource') -and $Target.ContainsKey('jarSyncTarget')) {
            Copy-Item -LiteralPath $Target.jarSyncSource -Destination $Target.jarSyncTarget -Force
        }
    } finally {
        Pop-Location
    }
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$buildRoot = Join-Path (Split-Path -Parent $repoRoot) 'zstdnet-build'
# JDK 实际路径由仓库根的 jdk-paths.ps1 统一解析（可用 ZSTDNET_JDK<版本> 环境变量覆盖）。
. (Join-Path $repoRoot 'jdk-paths.ps1')
$jdk17 = Resolve-ZstdnetJdk 17
$jdk21 = Resolve-ZstdnetJdk 21
$jdk25 = Resolve-ZstdnetJdk 25
# 默认 Gradle 8.8；26.1 变体需 Gradle 9.x（见各 target 的 gradleBat 覆盖）。
$gradleBat = Join-Path $buildRoot 'tools\gradle-8.8\bin\gradle.bat'
$gradleUserHome = Join-Path $buildRoot 'cache\gradle-user'

New-Item -ItemType Directory -Force -Path $gradleUserHome | Out-Null
$env:GRADLE_USER_HOME = $gradleUserHome

$targets = @(
    @{
        name = 'forge-1.18.2'
        projectDir = Join-Path $repoRoot 'mods\1.18.2\zstdnet-forge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-forge-1.18.2-regression'
        javaHome = $jdk17
    },
    @{
        name = 'forge-1.19.2'
        projectDir = Join-Path $repoRoot 'mods\1.19.2\zstdnet-forge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-forge-1.19.2-regression'
        javaHome = $jdk17
    },
    @{
        name = 'fabric-1.19.3'
        projectDir = Join-Path $repoRoot 'mods\1.19.3\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-1.19.3-regression'
        javaHome = $jdk17
    },
    @{
        name = 'forge-1.20.1'
        projectDir = Join-Path $repoRoot 'mods\1.20.1\zstdnet-forge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-forge-regression'
        javaHome = $jdk17
    },
    @{
        name = 'neoforge-1.20.1'
        projectDir = Join-Path $repoRoot 'mods\1.20.1\zstdnet-neoforge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-neoforge-1.20.1-regression'
        javaHome = $jdk17
    },
    @{
        name = 'neoforge-1.21.1'
        projectDir = Join-Path $repoRoot 'mods\1.21.1\zstdnet-neoforge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-neoforge-1.21.1-regression'
        javaHome = $jdk21
        jarSyncSource = Join-Path $buildRoot 'mods\1.21.1\zstdnet-neoforge\libs\zstdnet-1.21.1-neoforge-1.3.6.jar'
        jarSyncTarget = Join-Path $buildRoot 'mods\1.21.1\zstdnet-neoforge\libs\zstdnet-1.21.1-neoforge-1.3.6-all.jar'
    },
    @{
        name = 'fabric-1.20.1'
        projectDir = Join-Path $repoRoot 'mods\1.20.1\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-1.20.1-regression'
        javaHome = $jdk17
        jarSyncSource = Join-Path $buildRoot 'mods\1.20.1\zstdnet-fabric\libs\zstdnet-1.20.1-fabric-1.3.6.jar'
        jarSyncTarget = Join-Path $buildRoot 'mods\1.20.1\zstdnet-fabric\libs\zstdnet-1.20.1-fabric-1.3.6-all.jar'
    },
    @{
        # 1.20.4 变体同时覆盖 1.20.3（两者 intermediary 映射逐字节相同）；工具链同 1.20.1。
        name = 'fabric-1.20.4'
        projectDir = Join-Path $repoRoot 'mods\1.20.4\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-1.20.4-regression'
        javaHome = $jdk17
    },
    @{
        name = 'fabric-1.21.1'
        projectDir = Join-Path $repoRoot 'mods\1.21.1\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-1.21.1-regression'
        javaHome = $jdk21
        jarSyncSource = Join-Path $buildRoot 'mods\1.21.1\zstdnet-fabric\libs\zstdnet-1.21.1-fabric-1.3.6.jar'
        jarSyncTarget = Join-Path $buildRoot 'mods\1.21.1\zstdnet-fabric\libs\zstdnet-1.21.1-fabric-1.3.6-all.jar'
    },
    @{
        name = 'neoforge-1.21.11'
        projectDir = Join-Path $repoRoot 'mods\1.21.11\zstdnet-neoforge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-neoforge-1.21.11-regression'
        javaHome = $jdk21
    },
    @{
        # 1.21.11 仍是混淆版本，但需新版 Loom（1.15.x，经典 fabric-loom 插件 id）→ Gradle 9.x；JDK 仍是 21。
        name = 'fabric-1.21.11'
        projectDir = Join-Path $repoRoot 'mods\1.21.11\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-1.21.11-regression'
        javaHome = $jdk21
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.4.1\bin\gradle.bat'
    },
    @{
        name = 'neoforge-26.1'
        projectDir = Join-Path $repoRoot 'mods\26.1\zstdnet-neoforge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-neoforge-26.1-regression'
        javaHome = $jdk25
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.4.1\bin\gradle.bat'
    },
    @{
        name = 'fabric-26.1'
        projectDir = Join-Path $repoRoot 'mods\26.1\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-26.1-regression'
        javaHome = $jdk25
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.4.1\bin\gradle.bat'
    },
    @{
        name = 'neoforge-26.2'
        projectDir = Join-Path $repoRoot 'mods\26.2\zstdnet-neoforge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-neoforge-26.2-regression'
        javaHome = $jdk25
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.4.1\bin\gradle.bat'
    },
    @{
        name = 'fabric-26.2'
        projectDir = Join-Path $repoRoot 'mods\26.2\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-26.2-regression'
        javaHome = $jdk25
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.4.1\bin\gradle.bat'
    },
    @{
        name = 'neoforge-26.3'
        projectDir = Join-Path $repoRoot 'mods\26.3\zstdnet-neoforge'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-neoforge-26.3-regression'
        javaHome = $jdk25
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.4.1\bin\gradle.bat'
    },
    @{
        name = 'fabric-26.3'
        projectDir = Join-Path $repoRoot 'mods\26.3\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-26.3-regression'
        javaHome = $jdk25
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.4.1\bin\gradle.bat'
    },
    @{
        # 26.4 Fabric: Loom 1.19 requires Gradle 9.8+
        name = 'fabric-26.4'
        projectDir = Join-Path $repoRoot 'mods\26.4\zstdnet-fabric'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-fabric-26.4-regression'
        javaHome = $jdk25
        gradleBat = Join-Path $buildRoot 'tools\gradle-9.8.2\bin\gradle.bat'
    },
    @{
        # 插件端（版本无关，Java 17 字节码）。仅构建+单元测试；专用服/LAN 校验只针对 mod 变体，不覆盖插件。
        name = 'bukkit'
        projectDir = Join-Path $repoRoot 'mods\bukkit\zstdnet-bukkit'
        projectCacheDir = Join-Path $buildRoot 'cache\project-cache\zstdnet-bukkit-regression'
        javaHome = $jdk17
    }
)

$originalJavaHome = $env:JAVA_HOME
$originalPath = $env:Path

try {
    if (-not $SkipBuild) {
        foreach ($target in $targets) {
            $targetGradle = if ($target.ContainsKey('gradleBat')) { $target.gradleBat } else { $gradleBat }
            Invoke-GradleBuild -Target $target -GradleBat $targetGradle -OriginalPath $originalPath
        }
    }

    if (-not $SkipDedicated) {
        Write-Host "==> Dedicated startup verification"
        & powershell -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'verify-runtime-startup.ps1')
        if ($LASTEXITCODE -ne 0) {
            throw 'Dedicated startup verification failed.'
        }
    }

    if (-not $SkipLan) {
        Write-Host "==> LAN regression verification"
        & powershell -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'verify-lan-regression.ps1')
        if ($LASTEXITCODE -ne 0) {
            throw 'LAN regression verification failed.'
        }
    }
} finally {
    $env:JAVA_HOME = $originalJavaHome
    $env:Path = $originalPath
}

Write-Host ''
Write-Host 'Regression suite passed.'
