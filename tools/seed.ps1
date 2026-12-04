# Shares a made-up "film" from this PC, for trying torrents in an emulator without the internet. It is not a
# video: the app downloads it, and then says that it does not begin as a video does. -Film shares a real one.
# It listens on 127.0.0.1:6891 only (the emulator reaches that as 10.0.2.2); the torrent has no tracker and
# the seeder announces it nowhere. The magnet link to paste into the app is written to magnet.txt in the
# work folder, and a .torrent file beside it. Runs until -Stop is given from another window, or an hour.
#   .\tools\seed.ps1                 seed 80 MB at 1500 KB/s
#   .\tools\seed.ps1 -Megabytes 300  a bigger file
#   .\tools\seed.ps1 -Kbps 250       a slower one
#   .\tools\seed.ps1 -Film C:\a.mkv  a real video in place of the made-up one (shared under the same name)
#   .\tools\seed.ps1 -Stop           stop the one that is running
param([int]$Megabytes = 80, [int]$Kbps = 1500, [string]$Film = "", [switch]$Stop)

$root = Split-Path $PSScriptRoot -Parent
$work = Join-Path ([IO.Path]::GetTempPath()) "torrent-cast-seed"
New-Item -ItemType Directory -Force $work | Out-Null
$stopFile = Join-Path $work "stop"
if ($Stop) {
    New-Item -ItemType File -Force $stopFile | Out-Null
    "Asked the seeder to stop."
    exit 0
}
Remove-Item $stopFile -ErrorAction SilentlyContinue
"Work folder: $work  (magnet.txt appears there once the seeder is up)"
$env:TORRENT_CAST_SEED = $work
$env:TORRENT_CAST_SEED_MB = "$Megabytes"
$env:TORRENT_CAST_SEED_KBPS = "$Kbps"
$env:TORRENT_CAST_SEED_FILM = if ($Film) { (Resolve-Path $Film).Path } else { "" }
try {
    & (Join-Path $root "build.ps1") testDebugUnitTest --tests "app.torrentcast.LocalSeeder"
    $code = $LASTEXITCODE
} finally {
    Remove-Item Env:\TORRENT_CAST_SEED, Env:\TORRENT_CAST_SEED_MB, Env:\TORRENT_CAST_SEED_KBPS, Env:\TORRENT_CAST_SEED_FILM -ErrorAction SilentlyContinue
}
exit $code
