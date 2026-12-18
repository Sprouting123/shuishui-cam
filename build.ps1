param(
    [string]$Base = (Join-Path $env:TEMP 'ShuishuiCam-Build-v1'),
    [string]$JavaHome = '',
    [string]$BuildTools = '',
    [string]$AndroidJar = ''
)
$ErrorActionPreference = 'Stop'
if (!$JavaHome) { $JavaHome = (Get-ChildItem -LiteralPath "$Base/jdk" -Directory | Select-Object -First 1).FullName }
if (!$BuildTools) { $BuildTools = Join-Path $Base 'tools/android-15' }
if (!$AndroidJar) { $AndroidJar = Join-Path $Base 'platform/android-35/android.jar' }
$job = Join-Path $Base ('build-' + [guid]::NewGuid().ToString('N'))
$deps = Join-Path $Base 'cat-detector-deps'
foreach ($name in @('gen','classes','tests','dex')) {
    New-Item -ItemType Directory -Path "$job/$name" -Force | Out-Null
}
$ProgressPreference = 'SilentlyContinue'
function Get-CachedFile($url,$file,$sha256) {
    if (Test-Path -LiteralPath $file) {
        $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash
        if ($hash -eq $sha256) { return }
        Remove-Item -LiteralPath $file -Force
    }
    New-Item -ItemType Directory -Path (Split-Path -Parent $file) -Force | Out-Null
    Write-Host "Downloading $(Split-Path -Leaf $file) ..."
    try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
    Invoke-WebRequest -Uri $url -OutFile $file -UseBasicParsing
    $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash
    if ($hash -ne $sha256) {
        Remove-Item -LiteralPath $file -Force
        throw "SHA-256 mismatch for $url (got $hash)"
    }
}
function Expand-ZipEntry($zipPath,$entryName,$destPath) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
    try {
        $entry = $zip.GetEntry($entryName)
        if (!$entry) { throw "missing $entryName in $zipPath" }
        New-Item -ItemType Directory -Path (Split-Path -Parent $destPath) -Force | Out-Null
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $destPath, $true)
    } finally { $zip.Dispose() }
}
function Invoke-BuildStep($toolPath,[string[]]$toolArgs) {
    # Windows PowerShell 5.1 turns native stderr (such as javac notes) into
    # terminating errors when ErrorActionPreference is Stop. Judge by exit code.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $toolPath @toolArgs 2>&1 | ForEach-Object { Write-Host $_ }
        $code = $LASTEXITCODE
    } finally { $ErrorActionPreference = $previous }
    if ($code -ne 0) { throw "$toolPath failed ($code)" }
}
$java = "$JavaHome/bin/java.exe"
$javac = "$JavaHome/bin/javac.exe"
$aapt = "$BuildTools/aapt2.exe"
$baseApk = "$job/basic.apk"
$output = "$PSScriptRoot/ShuishuiCam.apk"
Push-Location -LiteralPath $PSScriptRoot
try {
    # TensorFlow Lite runtime and the EfficientDet-Lite0 cat model are cached under $Base.
    $tfliteAar = Join-Path $deps 'tensorflow-lite-2.14.0.aar'
    $tfliteApiAar = Join-Path $deps 'tensorflow-lite-api-2.14.0.aar'
    $modelFile = Join-Path $deps 'efficientdet_lite0_metadata_1.tflite'
    Get-CachedFile 'https://repo1.maven.org/maven2/org/tensorflow/tensorflow-lite/2.14.0/tensorflow-lite-2.14.0.aar' $tfliteAar '709DB81FBFBA461B1ED27E9C1E83817C2D7CC60469074EAA36C88FB8DBEA4886'
    Get-CachedFile 'https://repo1.maven.org/maven2/org/tensorflow/tensorflow-lite-api/2.14.0/tensorflow-lite-api-2.14.0.aar' $tfliteApiAar '1D1FFFFE9D15969882C856249A3018CCD2199319E195A63B7B58699FC8CB836F'
    Get-CachedFile 'https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/lite-model_efficientdet_lite0_detection_metadata_1.tflite' $modelFile '2E04C53BFEAC0AC2A30C057C7E2A777594CE39BAAAC35A92F74FB1E8C4FC4E0B'
    $tfliteJar = Join-Path $job 'tflite-runtime.jar'
    $tfliteApiJar = Join-Path $job 'tflite-api.jar'
    Expand-ZipEntry $tfliteAar 'classes.jar' $tfliteJar
    Expand-ZipEntry $tfliteApiAar 'classes.jar' $tfliteApiJar
    $extra = Join-Path $job 'apk-extra'
    Expand-ZipEntry $tfliteAar 'jni/arm64-v8a/libtensorflowlite_jni.so' "$extra/lib/arm64-v8a/libtensorflowlite_jni.so"
    Expand-ZipEntry $tfliteAar 'jni/armeabi-v7a/libtensorflowlite_jni.so' "$extra/lib/armeabi-v7a/libtensorflowlite_jni.so"
    New-Item -ItemType Directory -Path "$extra/assets" -Force | Out-Null
    Copy-Item -LiteralPath $modelFile -Destination "$extra/assets/cat_model.tflite" -Force
    if (Test-Path -LiteralPath "$PSScriptRoot/assets") {
        Copy-Item -Path "$PSScriptRoot/assets/*" -Destination "$extra/assets" -Force
    }
    Invoke-BuildStep $aapt @('compile','--dir','res','-o',"$job/res.zip")
    Invoke-BuildStep $aapt @('link','-o',$baseApk,'-I',$AndroidJar,'--manifest','AndroidManifest.xml','--java',"$job/gen","$job/res.zip")
    $files = (Get-ChildItem -Path 'src',"$job/gen" -Filter '*.java' -Recurse -File).FullName
    Invoke-BuildStep $javac (@('--release','8','-encoding','UTF-8','-classpath',"$AndroidJar;$tfliteJar;$tfliteApiJar",'-d',"$job/classes") + $files)
    $tests = (Get-ChildItem -Path 'tests' -Filter '*.java' -Recurse -File).FullName
    Invoke-BuildStep $javac (@('--release','8','-encoding','UTF-8','-classpath',"$job/classes;$AndroidJar",'-d',"$job/tests") + $tests)
    foreach ($file in $tests) {
        $name = [IO.Path]::GetFileNameWithoutExtension($file)
        Invoke-BuildStep $java @('-ea','-classpath',"$job/tests;$job/classes;$AndroidJar","cn.shuishui.cam.$name")
    }
    Invoke-BuildStep "$JavaHome/bin/jar.exe" @('cf',"$job/app.jar",'-C',"$job/classes",'.')
    Invoke-BuildStep $java @('-cp',"$BuildTools/lib/d8.jar",'com.android.tools.r8.D8','--release','--min-api','26','--lib',$AndroidJar,'--output',"$job/dex","$job/app.jar",$tfliteJar,$tfliteApiJar)
    Invoke-BuildStep "$JavaHome/bin/jar.exe" @('uf',$baseApk,'-C',"$job/dex",'classes.dex')
    Invoke-BuildStep "$JavaHome/bin/jar.exe" @('uf',$baseApk,'-C',$extra,'.')
    Invoke-BuildStep "$BuildTools/zipalign.exe" @('-f','4',$baseApk,"$job/unsigned.apk")
    $ks = Join-Path $PSScriptRoot '.local/shuishui-test.p12'
    if (!(Test-Path -LiteralPath $ks)) {
        New-Item -ItemType Directory -Path "$PSScriptRoot/.local" -Force | Out-Null
        Invoke-BuildStep "$JavaHome/bin/keytool.exe" @('-genkeypair','-storetype','PKCS12','-keystore',$ks,'-storepass','android','-alias','local','-keyalg','RSA','-keysize','3072','-validity','3650','-dname','CN=Shuishui Camera Local Test')
    }
    $sign = "$BuildTools/lib/apksigner.jar"
    Invoke-BuildStep $java @('-jar',$sign,'sign','--ks',$ks,'--ks-pass','pass:android','--v4-signing-enabled','false','--out',"$job/signed.apk","$job/unsigned.apk")
    Invoke-BuildStep $java @('-jar',$sign,'verify','--verbose','--print-certs',"$job/signed.apk")
    Invoke-BuildStep "$BuildTools/zipalign.exe" @('-c','4',"$job/signed.apk")
    Invoke-BuildStep $aapt @('dump','permissions',"$job/signed.apk")
    Copy-Item -LiteralPath "$job/signed.apk" -Destination $output -Force
    Get-FileHash -LiteralPath $output -Algorithm SHA256
} finally { Pop-Location }
