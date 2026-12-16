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
foreach ($name in @('gen','classes','tests','dex')) {
    New-Item -ItemType Directory -Path "$job/$name" -Force | Out-Null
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
    Invoke-BuildStep $aapt @('compile','--dir','res','-o',"$job/res.zip")
    Invoke-BuildStep $aapt @('link','-o',$baseApk,'-I',$AndroidJar,'--manifest','AndroidManifest.xml','--java',"$job/gen","$job/res.zip")
    $files = (Get-ChildItem -Path 'src',"$job/gen" -Filter '*.java' -Recurse -File).FullName
    Invoke-BuildStep $javac (@('--release','8','-encoding','UTF-8','-classpath',$AndroidJar,'-d',"$job/classes") + $files)
    $tests = (Get-ChildItem -Path 'tests' -Filter '*.java' -Recurse -File).FullName
    Invoke-BuildStep $javac (@('--release','8','-encoding','UTF-8','-classpath',"$job/classes;$AndroidJar",'-d',"$job/tests") + $tests)
    foreach ($file in $tests) {
        $name = [IO.Path]::GetFileNameWithoutExtension($file)
        Invoke-BuildStep $java @('-ea','-classpath',"$job/tests;$job/classes;$AndroidJar","cn.shuishui.cam.$name")
    }
    Invoke-BuildStep "$JavaHome/bin/jar.exe" @('cf',"$job/app.jar",'-C',"$job/classes",'.')
    Invoke-BuildStep $java @('-cp',"$BuildTools/lib/d8.jar",'com.android.tools.r8.D8','--release','--min-api','26','--lib',$AndroidJar,'--output',"$job/dex","$job/app.jar")
    Invoke-BuildStep "$JavaHome/bin/jar.exe" @('uf',$baseApk,'-C',"$job/dex",'classes.dex')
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
