[CmdletBinding()]
param(
    [string]$NdkZip,
    [string]$Distro = 'Ubuntu',
    [ValidateRange(1, 64)][int]$Jobs = 8
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$pin = '071aa74ff49c1699a91c65d527981fcc84a44a1c'
$ndkSha256 = '753611F410D002CFCD3F3DC2EF49AAD532089D3180B436C060A90BF0FCB64DF2'
$source = Join-Path $repo '.local/qubevm-source'
$tools = Join-Path $repo '.local/toolchains'
$archive = Join-Path $tools 'android-ndk-r30-linux.zip'

function Assert-Exit([string]$Operation) {
    if ($LASTEXITCODE -ne 0) { throw "$Operation failed with exit code $LASTEXITCODE." }
}

if ($NdkZip) {
    $zip = (Resolve-Path -LiteralPath $NdkZip).Path
    if ((Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash -ne $ndkSha256) {
        throw 'NDK r30 Linux x86_64 archive failed SHA-256 verification.'
    }
    New-Item -ItemType Directory -Path $tools -Force | Out-Null
    if ($zip -ne $archive) { Copy-Item -LiteralPath $zip -Destination $archive }
}

if (-not (Test-Path -LiteralPath (Join-Path $source '.git'))) {
    New-Item -ItemType Directory -Path $source -Force | Out-Null
    git -C $source init --quiet
    Assert-Exit 'QubeVM source cache initialization'
}

$previousGitPrompt = $env:GIT_TERMINAL_PROMPT
try {
    $env:GIT_TERMINAL_PROMPT = '0'
    git -C $source cat-file -e "$pin^{commit}" 2>$null
    if ($LASTEXITCODE -ne 0) {
        git -C $source -c credential.helper= fetch --quiet --depth=1 https://github.com/rhn-1k/QubeVM.git $pin
        Assert-Exit 'Fetch pinned public QubeVM source'
    }
} finally {
    $env:GIT_TERMINAL_PROMPT = $previousGitPrompt
}

Push-Location -LiteralPath $repo
try {
    wsl.exe -d $Distro --exec bash scripts/prepare-phase0-wsl.sh
    Assert-Exit 'Prepare WSL toolchain'
    $work = (Get-Content -LiteralPath '.local/wsl-build-dir.txt' -Raw).Trim()
    if ($work -notmatch '^/var/tmp/pocketvm-phase0-[A-Za-z0-9]+$') { throw 'Invalid WSL build directory.' }
    wsl.exe -d $Distro --exec bash scripts/build-phase0-native.sh $work $Jobs
    Assert-Exit 'Build Android ARM64 QEMU'
} finally {
    Pop-Location
}
