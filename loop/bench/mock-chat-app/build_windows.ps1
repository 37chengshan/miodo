$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$BuildDir = Join-Path $Root "build"
if (Test-Path $BuildDir) { Remove-Item -Recurse -Force $BuildDir }
New-Item -ItemType Directory -Force -Path "$BuildDir\classes", "$BuildDir\dex" | Out-Null

$Sdk = "F:\Android_Local\Sdk"
$BuildTools = (Get-ChildItem "$Sdk\build-tools" | Sort-Object Name -Descending | Select-Object -First 1).FullName
$PlatformJar = (Get-ChildItem "$Sdk\platforms\android-*\android.jar" | Sort-Object FullName -Descending | Select-Object -First 1).FullName
$Keystore = "F:\DevCaches\.android\debug.keystore"

Write-Host "Using build-tools=$BuildTools platform=$PlatformJar"

& "$BuildTools\aapt2.exe" link `
    --manifest "$Root\AndroidManifest.xml" `
    -I $PlatformJar `
    -o "$BuildDir\base.apk" `
    --auto-add-overlay

$JavaFiles = Get-ChildItem -Recurse -Filter "*.java" "$Root\src" | ForEach-Object { $_.FullName }
& javac -encoding UTF-8 --release 11 -cp $PlatformJar -d "$BuildDir\classes" $JavaFiles

$ClassFiles = Get-ChildItem -Recurse -Filter "*.class" "$BuildDir\classes" | ForEach-Object { $_.FullName }
& "$BuildTools\d8.bat" --min-api 31 --lib $PlatformJar --output "$BuildDir\dex" $ClassFiles

Copy-Item "$BuildDir\base.apk" "$BuildDir\unaligned.apk"
Push-Location "$BuildDir\dex"
& jar uf "$BuildDir\unaligned.apk" classes.dex
Pop-Location

& "$BuildTools\zipalign.exe" -f 4 "$BuildDir\unaligned.apk" "$BuildDir\aligned.apk"
& "$BuildTools\apksigner.bat" sign `
    --ks $Keystore `
    --ks-key-alias androiddebugkey `
    --ks-pass pass:android `
    --key-pass pass:android `
    --out "$BuildDir\benchchat-debug.apk" `
    "$BuildDir\aligned.apk"

Write-Host "BUILT: $BuildDir\benchchat-debug.apk"
