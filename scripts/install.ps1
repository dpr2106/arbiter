$ErrorActionPreference = 'Stop'

$Repo = 'dpr2106/arbiter'
$InstallDir = if ($env:ARBITER_INSTALL_DIR) { $env:ARBITER_INSTALL_DIR } else { Join-Path $env:LOCALAPPDATA 'Programs\Arbiter' }
$Asset = 'arbiter-Windows-X64.zip'
$BaseUrl = "https://github.com/$Repo/releases/latest/download"

$TmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("arbiter-install-" + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $TmpDir | Out-Null

try {
    Write-Host "Downloading $Asset (bundled runtime, zero external Java required)..."
    Invoke-WebRequest -Uri "$BaseUrl/$Asset" -OutFile (Join-Path $TmpDir $Asset)
    Invoke-WebRequest -Uri "$BaseUrl/checksums.txt" -OutFile (Join-Path $TmpDir 'checksums.txt')

    $actualHash = (Get-FileHash -Algorithm SHA256 (Join-Path $TmpDir $Asset)).Hash.ToLowerInvariant()
    $checksumLine = Get-Content (Join-Path $TmpDir 'checksums.txt') | Where-Object { $_ -match [regex]::Escape($Asset) } | Select-Object -First 1
    if (-not $checksumLine) { throw "Missing checksum entry for $Asset" }
    $expectedHash = ($checksumLine -split '\s+')[0].ToLowerInvariant()
    if ($actualHash -ne $expectedHash) {
        throw "Checksum mismatch for ${Asset}: expected $expectedHash, got $actualHash"
    }
    Write-Host "SHA-256 verified ($actualHash)."

    if (Test-Path $InstallDir) {
        Remove-Item -Recurse -Force $InstallDir
    }
    New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
    Expand-Archive -Path (Join-Path $TmpDir $Asset) -DestinationPath $InstallDir -Force

    $BinDir = Join-Path $InstallDir 'scripts'
    $UserPath = [Environment]::GetEnvironmentVariable('Path', 'User')
    $Segments = @()
    if ($UserPath) { $Segments = $UserPath -split ';' | Where-Object { $_ -ne '' } }
    if ($Segments -notcontains $BinDir) {
        [Environment]::SetEnvironmentVariable('Path', (($Segments + $BinDir) -join ';'), 'User')
        Write-Host "Added $BinDir to User PATH. Open a new terminal to invoke 'arbiter'."
    }

    & (Join-Path $BinDir 'arbiter.cmd') --version
} finally {
    Remove-Item -Recurse -Force $TmpDir -ErrorAction SilentlyContinue
}
