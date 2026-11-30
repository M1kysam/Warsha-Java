$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $buildPath = Join-Path $PSScriptRoot 'build/classes'
    New-Item -ItemType Directory -Force $buildPath | Out-Null
    $sources = (Get-ChildItem -File 'src/warsha/*.java').FullName
    & javac --release 21 -encoding UTF-8 -d $buildPath $sources
    if ($LASTEXITCODE -ne 0) { throw 'Java compilation failed. Use JDK 21 or newer.' }
    & jar --create --file warsha.jar --main-class warsha.Main -C $buildPath . -C $PSScriptRoot web
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the application JAR.' }
    Write-Host 'Built warsha.jar. Launch it with java -jar warsha.jar'
}
finally {
    Pop-Location
}
