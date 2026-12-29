[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$keystore = Join-Path $root 'keystore\dabboard-release.p12'
$output = Join-Path $root 'artifacts\android-play'
$bundleDir = Join-Path $root 'app\build\outputs\bundle\release'
$name = 'SweetKeyTrainer-Signed.aab'
$destination = Join-Path $output $name

if (!(Test-Path -LiteralPath $keystore)) {
    throw 'Signing files are missing. Restore the existing SweetKey Trainer signing key; do not create a replacement key for an update.'
}

$pass = $env:DABBOARD_KEYSTORE_PASS
if (!$pass) {
    $passFile = Join-Path $root 'keystore\dabboard-release.pass'
    if (Test-Path -LiteralPath $passFile) { $pass = (Get-Content -LiteralPath $passFile -Raw).Trim() }
}
if (!$pass) { throw 'The SweetKey Trainer signing password could not be found.' }

foreach ($stale in $bundleDir, $destination, "$destination.sha256") {
    if (Test-Path -LiteralPath $stale) { Remove-Item -LiteralPath $stale -Recurse -Force }
}

Push-Location -LiteralPath $root
try { & .\gradlew.bat :app:bundleRelease --no-daemon }
finally { Pop-Location }
if ($LASTEXITCODE -ne 0) { throw 'Gradle bundleRelease failed.' }

$bundles = @(Get-ChildItem -LiteralPath $bundleDir -Filter '*.aab' -File)
if ($bundles.Count -ne 1) { throw "Expected one AAB in $bundleDir but found $($bundles.Count)." }
$bundle = $bundles[0].FullName

$previous = $env:DABBOARD_CHECK_PASS
try {
    $env:DABBOARD_CHECK_PASS = $pass
    $expected = (keytool -list -v -keystore $keystore -storetype PKCS12 -alias dabboard-release '-storepass:env' DABBOARD_CHECK_PASS | Select-String 'SHA256:' | Select-Object -First 1).Line.Trim()
} finally { $env:DABBOARD_CHECK_PASS = $previous }
$actual = (keytool -printcert -jarfile $bundle | Select-String 'SHA256:' | Select-Object -First 1).Line.Trim()
if (!$actual -or $actual -ne $expected) { throw 'The AAB is not signed with the SweetKey Trainer release key.' }

New-Item -ItemType Directory -Path $output -Force | Out-Null
Copy-Item -LiteralPath $bundle -Destination $destination -Force
$hash = (Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash
"$hash  $name" | Set-Content -LiteralPath "$destination.sha256" -Encoding ASCII
Write-Output "Play upload bundle: $destination"
Write-Output "SHA256: $hash"
Write-Output 'This AAB is for Play Console upload and cannot be installed directly on a phone.'
