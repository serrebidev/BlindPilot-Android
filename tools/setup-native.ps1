$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path $PSScriptRoot -Parent
$taskSource = Join-Path $taskRoot '.deps/llama.cpp'
$taskRevision = '3bb63cbcbfb62056c84fe9e521b0f3d756d29c32'
if (!(Test-Path -LiteralPath (Join-Path $taskSource '.git'))) {
    git clone --no-checkout https://github.com/ggml-org/llama.cpp.git $taskSource
    if ($LASTEXITCODE) { throw 'Cannot clone llama.cpp.' }
} else {
    # Only an existing checkout can hold local edits; a fresh --no-checkout clone lists every
    # file as deleted, which is not a change worth keeping.
    $taskChanges = git -C $taskSource status --porcelain
    if ($LASTEXITCODE -or $taskChanges) { throw 'The llama.cpp dependency has changes; preserve them before running setup.' }
}
git -C $taskSource fetch --depth 1 origin $taskRevision
if ($LASTEXITCODE) { throw 'Cannot fetch the pinned llama.cpp revision.' }
git -C $taskSource checkout --detach $taskRevision
if ($LASTEXITCODE) { throw 'Cannot check out the pinned llama.cpp revision.' }
Write-Output "llama.cpp ready: $taskRevision"

# PRoot runs the on-device coding agent. Termux keeps only its newest builds, so take those and
# check them against the SHA-256 in the package index.
$taskMirror = 'https://packages.termux.dev/apt/termux-main'
$taskIndex = (Invoke-RestMethod "$taskMirror/dists/stable/main/binary-aarch64/Packages") -split "`n`n"
$taskLibraries = Join-Path $taskRoot 'app/src/main/jniLibs/arm64-v8a'
$taskPackages = Join-Path $taskRoot '.deps/termux'
if (Test-Path -LiteralPath $taskPackages) { Remove-Item -LiteralPath $taskPackages -Recurse -Force }
New-Item -ItemType Directory -Force $taskLibraries, $taskPackages | Out-Null
foreach ($taskEntry in @(
    @('proot', 'bin/proot', 'libproot.so'), @('proot', 'libexec/proot/loader', 'libproot-loader.so'),
    @('libtalloc', 'lib/libtalloc.so', 'libtalloc.so'), @('libandroid-shmem', 'lib/libandroid-shmem.so', 'libandroid-shmem.so'))) {
    $taskName, $taskPath, $taskLibrary = $taskEntry
    $taskFolder = Join-Path $taskPackages $taskName
    if (!(Test-Path -LiteralPath $taskFolder)) {
        New-Item -ItemType Directory $taskFolder | Out-Null
        $taskStanza = @($taskIndex | Where-Object { $_ -match "(?m)^Package: $([regex]::Escape($taskName))`r?$" })[0]
        if ($taskStanza -notmatch '(?m)^Filename: (\S+)') { throw "Termux has no $taskName package." }
        $taskFile = $Matches[1]
        if ($taskStanza -notmatch '(?m)^SHA256: ([0-9a-f]{64})') { throw "Termux gives no checksum for $taskName." }
        $taskHash = $Matches[1]
        $taskDeb = Join-Path $taskFolder 'package.deb'
        Invoke-WebRequest "$taskMirror/$taskFile" -OutFile $taskDeb
        if ((Get-FileHash $taskDeb -Algorithm SHA256).Hash -ne $taskHash) { throw "The $taskName package does not match its checksum." }
        if ($IsLinux) { dpkg-deb -x $taskDeb $taskFolder }
        else {
            $taskTar = Join-Path $env:SystemRoot 'System32/tar.exe'
            & $taskTar -xf $taskDeb -C $taskFolder
            & $taskTar -xf (Join-Path $taskFolder 'data.tar.xz') -C $taskFolder
        }
        if ($LASTEXITCODE) { throw "Cannot unpack $taskName." }
        Write-Output "$taskName ready: $(Split-Path $taskFile -Leaf)"
    }
    $taskBytes = [IO.File]::ReadAllBytes((Join-Path $taskFolder "data/data/com.termux/files/usr/$taskPath"))
    if ($taskLibrary -eq 'libproot.so') {
        # Android packages only names ending in .so, so PRoot must look for libtalloc.so.
        $taskLatin = [Text.Encoding]::GetEncoding(28591)
        $taskText = $taskLatin.GetString($taskBytes)
        if (($taskText -split "libtalloc\.so\.2`0").Count -ne 2) { throw 'PRoot no longer needs libtalloc.so.2; check tools/setup-native.ps1.' }
        $taskBytes = $taskLatin.GetBytes($taskText.Replace("libtalloc.so.2`0", "libtalloc.so`0`0`0"))
    }
    [IO.File]::WriteAllBytes((Join-Path $taskLibraries $taskLibrary), $taskBytes)
}
