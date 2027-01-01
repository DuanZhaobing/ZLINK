param([string]$Sdk = "E:\SDK")
$ErrorActionPreference = "Stop"
Set-Location -LiteralPath $PSScriptRoot
$tools = Join-Path $Sdk "build-tools\34.0.0"
$android = Join-Path $Sdk "platforms\android-34\android.jar"
function Invoke-BuildTool {
    $exe,$rest = $args
    & $exe @rest
    if ($LASTEXITCODE -ne 0) { throw "Build failed: $exe ($LASTEXITCODE)" }
}
New-Item -ItemType Directory -Force build,build\app,build\classes | Out-Null
Invoke-BuildTool javac -encoding UTF-8 --release 8 -d build/classes android/Camera.java android/Gallery.java android/LinkGuard.java tests/Check.java
Invoke-BuildTool javac -encoding UTF-8 --release 8 -cp $android -d build/app android/Camera.java android/Gallery.java android/LinkGuard.java android/PhotoViewer.java android/Main.java
Invoke-BuildTool jar cf build/code.jar -C build/app .
Invoke-BuildTool "$tools\d8.bat" --min-api 29 --lib $android --output build build/code.jar
Invoke-BuildTool "$tools\aapt.exe" package -f -M android/AndroidManifest.xml -S android/res -I $android -F build/raw.apk
Push-Location build
try { Invoke-BuildTool "$tools\aapt.exe" add raw.apk classes.dex }
finally { Pop-Location }
Invoke-BuildTool "$tools\zipalign.exe" -f 4 build/raw.apk build/aligned.apk
if (!(Test-Path -LiteralPath build\testkey.jks)) {
    Invoke-BuildTool keytool -genkeypair -keystore build/testkey.jks -alias zlink -keyalg RSA -keysize 2048 -validity 3650 -dname CN=ZLinkTest
}
Invoke-BuildTool "$tools\apksigner.bat" sign --ks build/testkey.jks --ks-key-alias zlink --out ZLink-0.13.1-test.apk build/aligned.apk
Invoke-BuildTool "$tools\apksigner.bat" verify --verbose ZLink-0.13.1-test.apk
