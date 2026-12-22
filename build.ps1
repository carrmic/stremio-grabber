# Builds and signs StremioGrab.apk using the Android SDK command-line tools (no Gradle).
#
# Requirements:
#   - JDK 21: javac, java, keytool on PATH, via JAVA_HOME, or Android Studio's bundled JBR
#   - Android SDK: platform android-33 and build-tools 36.x (or newer), found through
#     ANDROID_HOME / ANDROID_SDK_ROOT or the default %LOCALAPPDATA%\Android\Sdk location
$ErrorActionPreference = "Continue"
Add-Type -AssemblyName System.IO.Compression.FileSystem

$proj = Split-Path -Parent $MyInvocation.MyCommand.Path

function Find-Exe([string]$name, [string[]]$candidates) {
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($c in $candidates) {
        if ($c -and (Test-Path $c)) { return $c }
    }
    return $null
}

# --- Android SDK ---
$sdk = $null
foreach ($c in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT,
                 (Join-Path $env:LOCALAPPDATA "Android\Sdk"),
                 (Join-Path $env:USERPROFILE "AppData\Local\Android\Sdk"),
                 "C:\Android\Sdk")) {
    if ($c -and (Test-Path $c)) { $sdk = $c; break }
}
if (-not $sdk) { throw "Android SDK not found. Set ANDROID_HOME to your SDK folder." }

# --- build-tools (prefer newest version that has aapt2 + d8) ---
$btRoot = Join-Path $sdk "build-tools"
$btCandidates = @(Get-ChildItem $btRoot -Directory -ErrorAction SilentlyContinue |
    Sort-Object {
        $v = ($_.Name -replace '[^0-9\.].*$', '')
        try { [version]$v } catch { [version]"0.0" }
    } -Descending)
$bt = $null
foreach ($d in $btCandidates) {
    if ((Test-Path (Join-Path $d.FullName "aapt2.exe")) -and
        (Test-Path (Join-Path $d.FullName "lib\d8.jar"))) {
        $bt = $d.FullName; break
    }
}
if (-not $bt) { throw "Android build-tools (aapt2, d8) not found under $btRoot." }

# --- platform android.jar (prefer android-33) ---
$platRoot = Join-Path $sdk "platforms"
$ajar = Join-Path $platRoot "android-33\android.jar"
if (-not (Test-Path $ajar)) {
    $p = Get-ChildItem $platRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName "android.jar") } |
        Sort-Object Name -Descending | Select-Object -First 1
    if ($p) { $ajar = Join-Path $p.FullName "android.jar" }
}
if (-not (Test-Path $ajar)) {
    throw "android.jar not found under $platRoot (install SDK platform android-33)."
}

# --- JDK tools ---
$javaHome = $env:JAVA_HOME
$studioJbr = Join-Path $env:ProgramFiles "Android\Android Studio\jbr"
$javac = Find-Exe "javac" @(
    (Join-Path $javaHome "bin\javac.exe"),
    (Join-Path $studioJbr "bin\javac.exe"))
$java = Find-Exe "java" @(
    (Join-Path $javaHome "bin\java.exe"),
    (Join-Path $studioJbr "bin\java.exe"))
$keytool = Find-Exe "keytool" @(
    (Join-Path $javaHome "bin\keytool.exe"),
    (Join-Path $studioJbr "bin\keytool.exe"))
if (-not $javac -or -not $java -or -not $keytool) {
    throw "JDK tools not found. Install JDK 21 and set JAVA_HOME, or install Android Studio."
}

$build = Join-Path $proj "build"
$outApk = Join-Path $proj "StremioGrab.apk"
$keystore = Join-Path $proj "stremiograb.keystore"
$ksPass = "stremiograb"
$ksAlias = "stremiograb"

if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force $build, "$build\gen", "$build\classes", "$build\dex" | Out-Null

Write-Host "== aapt2 compile =="
& "$bt\aapt2.exe" compile --dir (Join-Path $proj "res") -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "== aapt2 link =="
& "$bt\aapt2.exe" link -o "$build\unsigned.apk" -I $ajar `
    --manifest (Join-Path $proj "AndroidManifest.xml") `
    -R "$build\res.zip" --java "$build\gen" --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "== javac =="
$javaFiles = @()
$javaFiles += Get-ChildItem (Join-Path $proj "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$javaFiles += Get-ChildItem "$build\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& $javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -bootclasspath $ajar -d "$build\classes" @javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "== classes.jar =="
$classesJar = "$build\classes.jar"
[System.IO.Compression.ZipFile]::CreateFromDirectory("$build\classes", $classesJar,
    [System.IO.Compression.CompressionLevel]::Optimal, $false)

Write-Host "== d8 =="
& $java -cp "$bt\lib\d8.jar" com.android.tools.r8.D8 --min-api 24 --lib $ajar `
    --output "$build\dex" $classesJar
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "== package =="
Copy-Item "$build\unsigned.apk" "$build\withdex.apk"
Push-Location "$build\dex"
try {
    & "$bt\aapt.exe" add "$build\withdex.apk" classes.dex
    if ($LASTEXITCODE -ne 0) { throw "aapt add failed" }
} finally { Pop-Location }

& "$bt\zipalign.exe" -f 4 "$build\withdex.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

if (-not (Test-Path $keystore)) {
    Write-Host "== create keystore (stremiograb.keystore) =="
    & $keytool -genkeypair -keystore $keystore -storepass $ksPass -keypass $ksPass `
        -alias $ksAlias -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=Stremio Grabber, OU=Personal, O=Personal, L=Home, ST=Home, C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

Write-Host "== sign =="
& "$bt\apksigner.bat" sign --ks $keystore --ks-pass "pass:$ksPass" --key-pass "pass:$ksPass" `
    --ks-key-alias $ksAlias --out $outApk "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& "$bt\apksigner.bat" verify --print-certs $outApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }
Get-Item $outApk | Select-Object FullName, Length
