# Build and package openRPGator for Windows (portable JVM .zip + self-contained .exe bundle via jpackage)
param(
    [ValidateSet("x86_64", "arm64")]
    [string]$Arch = "x86_64",
    [string]$OutDir = "dist",
    [switch]$SkipTests,
    [switch]$PortableOnly
)

$ErrorActionPreference = "Stop"
$OrigRepoRoot = Split-Path -Parent $PSScriptRoot
$TempJunction = $null
$RepoRoot = $OrigRepoRoot

# Work around Gradle 8.x test worker classpath bug on non-ASCII Windows paths
if ($OrigRepoRoot -match '[^\x00-\x7F]') {
    $TempJunction = Join-Path $env:PUBLIC "openRPGator-winbuild-junction"
    if (Test-Path $TempJunction) { cmd /c rmdir "$TempJunction" | Out-Null }
    cmd /c mklink /J "$TempJunction" "$OrigRepoRoot" | Out-Null
    if ($LASTEXITCODE -eq 0 -and (Test-Path $TempJunction)) {
        $RepoRoot = $TempJunction
        Write-Host "Using ASCII build junction: $RepoRoot" -ForegroundColor Cyan
    }
}

Push-Location $RepoRoot

try {
    # Locate JDK 21 and Gradle if not already on PATH
    if (-not $env:JAVA_HOME) {
        $candidate = Get-ChildItem "$env:LOCALAPPDATA\openrpgator-sdk" -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -like "jdk-21*" } | Select-Object -First 1
        if ($candidate) { $env:JAVA_HOME = $candidate.FullName }
    }
    if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin")) {
        $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
    }
    if (-not (Get-Command gradle -ErrorAction SilentlyContinue)) {
        $gCandidate = Get-ChildItem "$env:LOCALAPPDATA\openrpgator-sdk" -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -like "gradle-*" } | Select-Object -First 1
        if ($gCandidate) { $env:PATH = "$($gCandidate.FullName)\bin;$env:PATH" }
    }

    # Work around Gradle 8.x worker classpath issue on non-ASCII Windows user profile paths
    if (-not $env:GRADLE_USER_HOME -and ($env:USERPROFILE -match '[^\x00-\x7F]')) {
        $env:GRADLE_USER_HOME = Join-Path $env:PUBLIC "openrpgator-gradle"
        New-Item -ItemType Directory -Force -Path $env:GRADLE_USER_HOME | Out-Null
        Write-Host "Using ASCII GRADLE_USER_HOME: $env:GRADLE_USER_HOME" -ForegroundColor Cyan
    }

    $LwjglNatives = if ($Arch -eq "arm64") { "natives-windows-arm64" } else { "natives-windows" }
    $DistAbs = if ([System.IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { Join-Path $RepoRoot $OutDir }
    New-Item -ItemType Directory -Force -Path $DistAbs | Out-Null

    Write-Host "=== openRPGator Windows build ($Arch / $LwjglNatives) ===" -ForegroundColor Green

    function Invoke-Native([string]$Label, [scriptblock]$Cmd) {
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        try {
            & $Cmd
            if ($LASTEXITCODE -ne 0) { throw "$Label failed with exit code $LASTEXITCODE" }
        } finally {
            $ErrorActionPreference = $prevPref
        }
    }

    if (-not $SkipTests) {
        Write-Host "[1/4] Running JVM unit tests..." -ForegroundColor Cyan
        Invoke-Native "Gradle tests" { & gradle --no-daemon test -PskipAndroid "-PlwjglNatives=$LwjglNatives" }
    }

    Write-Host "[2/4] Building Windows application distributions..." -ForegroundColor Cyan
    Invoke-Native "Gradle installDist" {
        & gradle --no-daemon `
            :dedicated-server:installDist `
            :server-admin:installDist `
            :map-editor:installDist `
            :script-editor:installDist `
            :desktop-client:installDist `
            :pak:installDist `
            -PskipAndroid "-PlwjglNatives=$LwjglNatives"
    }

    # ── 3. Portable JVM distribution (.zip with .bat launchers) ──
    Write-Host "[3/4] Assembling portable Windows JVM package..." -ForegroundColor Cyan
    $portableName = "openRPGator-windows-$Arch-portable"
    $portableRoot = Join-Path $DistAbs $portableName
    if (Test-Path $portableRoot) { Remove-Item -Recurse -Force $portableRoot }
    New-Item -ItemType Directory -Force -Path $portableRoot | Out-Null

    $modules = @{
        "server"        = "dedicated-server\build\install\dedicated-server"
        "server-admin"  = "server-admin\build\install\server-admin"
        "map-editor"    = "map-editor\build\install\map-editor"
        "script-editor" = "script-editor\build\install\script-editor"
        "client"        = "desktop-client\build\install\desktop-client"
        "pak"           = "pak\build\install\pak"
    }
    foreach ($kv in $modules.GetEnumerator()) {
        Copy-Item -Recurse -Force (Join-Path $RepoRoot $kv.Value) (Join-Path $portableRoot $kv.Key)
    }
    Copy-Item -Recurse -Force (Join-Path $RepoRoot "examples") (Join-Path $portableRoot "examples")
    Copy-Item -Force (Join-Path $RepoRoot "packaging\windows\README-WINDOWS.txt") (Join-Path $portableRoot "README-WINDOWS.txt")
    Copy-Item -Force (Join-Path $RepoRoot "LICENSE") (Join-Path $portableRoot "LICENSE")

    $launchers = @{
        "openRPGator-Client.bat"       = "client\bin\desktop-client.bat"
        "openRPGator-Server.bat"       = "server\bin\dedicated-server.bat"
        "openRPGator-ServerAdmin.bat"  = "server-admin\bin\server-admin.bat"
        "openRPGator-MapEditor.bat"    = "map-editor\bin\map-editor.bat"
        "openRPGator-ScriptEditor.bat" = "script-editor\bin\script-editor.bat"
        "openRPGator-PakTool.bat"      = "pak\bin\pak.bat"
    }
    foreach ($kv in $launchers.GetEnumerator()) {
        $bat = "@echo off`r`nchcp 65001 >nul`r`ncall `"%~dp0$($kv.Value)`" %*`r`n"
        [System.IO.File]::WriteAllText((Join-Path $portableRoot $kv.Key), $bat, [System.Text.Encoding]::ASCII)
    }

    $portableZip = Join-Path $DistAbs "$portableName.zip"
    if (Test-Path $portableZip) { Remove-Item -Force $portableZip }
    Compress-Archive -Path $portableRoot -DestinationPath $portableZip -CompressionLevel Optimal
    Write-Host "Created $portableZip ($([Math]::Round((Get-Item $portableZip).Length / 1MB, 2)) MB)" -ForegroundColor Green

    # ── 4. Self-contained native Windows .exe bundle (jpackage + slim jlink runtime) ──
    $hostIsArm = $env:PROCESSOR_ARCHITECTURE -eq "ARM64"
    $canJpackage = (-not $PortableOnly) -and (($Arch -eq "arm64") -eq $hostIsArm) `
        -and (Get-Command jpackage -ErrorAction SilentlyContinue) `
        -and (Get-Command jlink -ErrorAction SilentlyContinue)

    if ($canJpackage) {
        Write-Host "[4/4] Building self-contained Windows .exe bundle with jpackage + jlink..." -ForegroundColor Cyan
        $stageDir = Join-Path $DistAbs "jpackage-stage-$Arch"
        if (Test-Path $stageDir) { Remove-Item -Recurse -Force $stageDir }
        $jarInput = Join-Path $stageDir "input"
        $cfgDir   = Join-Path $stageDir "launchers"
        $runtimeDir = Join-Path $stageDir "runtime"
        $imageOut = Join-Path $stageDir "image"
        New-Item -ItemType Directory -Force -Path $jarInput, $cfgDir, $imageOut | Out-Null

        # Deduplicate all module JARs into a single shared app input directory
        foreach ($kv in $modules.GetEnumerator()) {
            Get-ChildItem (Join-Path $RepoRoot "$($kv.Value)\lib") -Filter "*.jar" | ForEach-Object {
                Copy-Item -Force $_.FullName (Join-Path $jarInput $_.Name)
            }
        }

        $clientJar = (Get-ChildItem $jarInput -Filter "desktop-client-*.jar" | Select-Object -First 1).Name
        if (-not $clientJar) { throw "desktop-client JAR not found in $jarInput" }

        # Build a slim custom JRE (~45 MB) with all modules needed by LWJGL, Swing, LuaJ, and networking
        & jlink `
            --add-modules "java.base,java.desktop,java.logging,java.management,java.naming,java.prefs,java.sql,java.xml,jdk.unsupported,jdk.crypto.ec" `
            --strip-debug --no-man-pages --no-header-files --compress=zip-6 `
            --output $runtimeDir
        if ($LASTEXITCODE -ne 0) { throw "jlink failed ($LASTEXITCODE)" }

        # Secondary native .exe launcher definitions sharing the same runtime & app JARs
        $extraLaunchers = @{
            "openRPGator-Server"       = @{ main = "rpg.engine.server.ServerMain"; console = $true }
            "openRPGator-ServerAdmin"  = @{ main = "rpg.engine.editor.server.ServerAdminMain"; console = $false }
            "openRPGator-MapEditor"    = @{ main = "rpg.engine.editor.map.MapEditorMain"; console = $false }
            "openRPGator-ScriptEditor" = @{ main = "rpg.engine.editor.script.ScriptEditorMain"; console = $false }
            "openRPGator-PakTool"      = @{ main = "rpg.engine.pak.PakTool"; console = $true }
        }

        $jpkgArgs = @(
            "--type", "app-image",
            "--dest", $imageOut,
            "--name", "openRPGator",
            "--app-version", "0.5.0",
            "--vendor", "openRPGator",
            "--input", $jarInput,
            "--main-jar", $clientJar,
            "--main-class", "rpg.engine.client.DesktopClientMain",
            "--runtime-image", $runtimeDir,
            "--java-options", "-Dfile.encoding=UTF-8",
            "--java-options", "-Dstdout.encoding=UTF-8",
            "--java-options", "-Dstderr.encoding=UTF-8"
        )

        $icoPath = Join-Path $RepoRoot "packaging\windows\openrpgator.ico"
        if (Test-Path $icoPath) {
            $jpkgArgs += @("--icon", $icoPath)
        }

        foreach ($kv in $extraLaunchers.GetEnumerator()) {
            $propFile = Join-Path $cfgDir "$($kv.Key).properties"
            $props = @(
                "main-jar=$clientJar",
                "main-class=$($kv.Value.main)",
                "java-options=-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8"
            )
            if ($kv.Value.console) { $props += "win-console=true" }
            [System.IO.File]::WriteAllLines($propFile, $props, [System.Text.Encoding]::ASCII)
            $jpkgArgs += @("--add-launcher", "$($kv.Key)=$propFile")
        }

        & jpackage @jpkgArgs
        if ($LASTEXITCODE -ne 0) { throw "jpackage failed ($LASTEXITCODE)" }

        $bundleName = "openRPGator-windows-$Arch"
        $bundleRoot = Join-Path $DistAbs $bundleName
        if (Test-Path $bundleRoot) { Remove-Item -Recurse -Force $bundleRoot }
        Move-Item (Join-Path $imageOut "openRPGator") $bundleRoot

        # Provide an explicit openRPGator-Client.exe alias alongside openRPGator.exe
        Copy-Item -Force (Join-Path $bundleRoot "openRPGator.exe") (Join-Path $bundleRoot "openRPGator-Client.exe")
        Copy-Item -Force (Join-Path $bundleRoot "app\openRPGator.cfg") (Join-Path $bundleRoot "app\openRPGator-Client.cfg")

        Copy-Item -Recurse -Force (Join-Path $RepoRoot "examples") (Join-Path $bundleRoot "examples")
        Copy-Item -Force (Join-Path $RepoRoot "packaging\windows\README-WINDOWS.txt") (Join-Path $bundleRoot "README-WINDOWS.txt")
        Copy-Item -Force (Join-Path $RepoRoot "LICENSE") (Join-Path $bundleRoot "LICENSE")

        $bundleZip = Join-Path $DistAbs "$bundleName.zip"
        if (Test-Path $bundleZip) { Remove-Item -Force $bundleZip }
        Compress-Archive -Path $bundleRoot -DestinationPath $bundleZip -CompressionLevel Optimal
        Remove-Item -Recurse -Force $stageDir

        Write-Host "Created self-contained Windows bundle: $bundleZip ($([Math]::Round((Get-Item $bundleZip).Length / 1MB, 2)) MB)" -ForegroundColor Green
    } else {
        Write-Host "[4/4] Skipping jpackage native .exe bundle (PortableOnly or cross-arch build)." -ForegroundColor Yellow
    }
}
finally {
    Pop-Location
    if ($TempJunction -and (Test-Path $TempJunction)) {
        cmd /c rmdir "$TempJunction" | Out-Null
    }
}
