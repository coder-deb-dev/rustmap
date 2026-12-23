# Builds build\rustmap.jar. Needs Rust, JDK 25 and an installed Minecraft 26.3.
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$cargo = "$env:USERPROFILE\.cargo\bin\cargo.exe"
$jdk = (Get-ChildItem "$env:USERPROFILE\.jdks\jdk-25*" | Select-Object -Last 1).FullName
$mc = "$env:APPDATA\.minecraft"

# The bundled GNU linker fails on paths over 260 characters, so build in a short one.
$env:CARGO_TARGET_DIR = "$env:TEMP\rustmap-target"
Push-Location native
& $cargo test --quiet; if ($LASTEXITCODE) { throw 'Rust tests failed' }
& $cargo build --release --quiet; if ($LASTEXITCODE) { throw 'Rust build failed' }
Pop-Location

if (Test-Path build) { Remove-Item build -Recurse -Force }
New-Item -ItemType Directory build\classes\native | Out-Null
Copy-Item "$env:CARGO_TARGET_DIR\release\rustmap.dll" build\classes\native
$libs = (Get-ChildItem "$mc\libraries" -Recurse -Filter *.jar).FullName -join ';'
& "$jdk\bin\javac" --release 25 -nowarn -proc:none -cp "$mc\versions\26.3\26.3.jar;$libs" -d build\classes (Get-ChildItem src\rustmap\*.java).FullName
if ($LASTEXITCODE) { throw 'Java build failed' }
[IO.File]::WriteAllText("$PWD\build\manifest.txt", "Premain-Class: rustmap.Agent`n")
& "$jdk\bin\jar" --create --file build\rustmap.jar --manifest build\manifest.txt -C build\classes .
if ($LASTEXITCODE) { throw 'jar failed' }
Get-Item build\rustmap.jar | Select-Object FullName, Length
