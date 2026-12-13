$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    node --check browser-extension/popup.js
    if ($LASTEXITCODE -ne 0) { throw 'Popup syntax check failed' }
    node tests/browser-regressions.cjs
    if ($LASTEXITCODE -ne 0) { throw 'Extension tests failed' }
    & .\desktop-app\gradlew.bat -p desktop-app -PportableBuild --project-cache-dir "$PSScriptRoot\.packaging\cache" windowsImage
    if ($LASTEXITCODE -ne 0) { throw 'Desktop checks or packaging failed' }
    $version = (Get-Content -Raw -Encoding UTF8 browser-extension/manifest.json | ConvertFrom-Json).version
    $name = "CourseAssistant-$version-win-x64"
    $target = Join-Path $PSScriptRoot "release\$name"
    if ((Test-Path $target) -or (Test-Path "$target.zip")) {
        $target += '-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
    }
    New-Item -ItemType Directory -Path $target | Out-Null
    Copy-Item -Path '.packaging/build/windows/CourseAssistant/*' -Destination $target -Recurse
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::CreateFromDirectory($target, "$target.zip", [IO.Compression.CompressionLevel]::Optimal, $true)
    Write-Output "$target.zip"
} finally {
    Pop-Location
}
