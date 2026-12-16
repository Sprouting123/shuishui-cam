param([string]$JavaHome = (Join-Path $env:TEMP 'ShuishuiCam-Build-v1/jdk/jdk-17.0.21.1+2'))
$ErrorActionPreference = 'Stop'
$src = Join-Path $PSScriptRoot '../src/cn/shuishui/cam'
$out = Join-Path $PSScriptRoot '.classes'
New-Item -ItemType Directory -Path $out -Force | Out-Null
$tests = (Get-ChildItem -LiteralPath $PSScriptRoot -Recurse -Filter '*.java' -File).FullName
& "$JavaHome/bin/javac.exe" -source 8 -target 8 -Xlint:-options -encoding UTF-8 -d $out "$src/ClipRecorder.java" "$src/Avc.java" "$src/Diag.java" @tests
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
& "$JavaHome/bin/java.exe" '-Dfile.encoding=UTF-8' -ea -cp $out cn.shuishui.cam.RecorderCheck
if ($LASTEXITCODE -ne 0) { throw "RecorderCheck failed" }
