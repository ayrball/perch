<#
.SYNOPSIS
  Sets up an Android phone as a Perch camera over USB, without touching its screen.
.DESCRIPTION
  Installs or updates Perch, gives it its permissions, starts the camera and shows the pairing code
  on this computer. Run it again to update Perch. The phone needs USB debugging.
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File tools\setup-camera.ps1 -Name "Front door"
#>
param(
    [string]$Name,        # the camera's name; the phone's model when left out
    [string]$Apk,         # the app file; the newest one in releases\ when left out
    [string]$Serial,      # which phone, when several are connected (see: adb devices)
    [switch]$MakeCamera,     # turn a phone that is a viewer into a camera
    [switch]$ShowCode,    # also print the code as text, for the viewer in a browser
    [switch]$NoPicture,   # do not open the picture with the pairing code
    [switch]$Undo         # stop Perch from opening by itself on this phone
)
$ErrorActionPreference = 'Stop'
$package = 'com.perch.cam'

function Stop-Setup([string]$text) { Write-Host "`n$text" -ForegroundColor Red; exit 1 }
function Write-Step([string]$text) { Write-Host "- $text" }

# Windows PowerShell turns every line a program writes to stderr into an error, so this catches them.
function Invoke-Adb([string[]]$arguments) {
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { return ((& $script:adb @arguments 2>&1 | ForEach-Object { "$_" }) -join "`n").Trim() } finally { $ErrorActionPreference = $old }
}
function Invoke-Phone([string]$command) { return Invoke-Adb @('-s', $script:Serial, 'shell', $command) }
function Send-Setup([string]$action, [string]$extras) {
    # 0x20: also reach an app that was never opened.
    $out = Invoke-Phone "am broadcast -f 0x20 -n $package/.receiver.SetupReceiver -a com.perch.cam.action.$action $extras"
    if ($out -match 'data="([^"]*)"') { return $Matches[1] }
    Stop-Setup "Perch did not answer. Install Perch 1.2.0 or newer on the phone."
}

# --- The tools and the phone ---
$found = Get-Command adb -ErrorAction SilentlyContinue
if ($found) { $adb = @($found)[0].Source }
elseif ($env:ANDROID_HOME -and (Test-Path "$env:ANDROID_HOME\platform-tools\adb.exe")) { $adb = "$env:ANDROID_HOME\platform-tools\adb.exe" }
elseif (Test-Path "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe") { $adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" }
else { $adb = $null }
if (-not $adb) { Stop-Setup "adb is missing. Get 'SDK Platform-Tools' from https://developer.android.com/tools/releases/platform-tools and add its folder to PATH." }

$null = Invoke-Adb @('start-server')
$devices = @((Invoke-Adb @('devices')) -split "`n" | Where-Object { $_ -match '^(\S+)\s+(device|unauthorized|offline)\s*$' } |
    ForEach-Object { $p = $_ -split '\s+'; [pscustomobject]@{ Serial = $p[0]; State = $p[1] } })
if ($Serial) { $devices = @($devices | Where-Object { $_.Serial -eq $Serial }) }
if ($devices.Count -eq 0) { Stop-Setup "No phone found. Connect it by USB, and turn on Settings > Developer options > USB debugging." }
if ($devices.Count -gt 1) { Stop-Setup "Several phones are connected: $(($devices | ForEach-Object { $_.Serial }) -join ', '). Choose one with -Serial." }
if ($devices[0].State -eq 'unauthorized') { Stop-Setup "The phone does not trust this computer yet. Accept 'Allow USB debugging' on its screen, then run this again." }
if ($devices[0].State -ne 'device') { Stop-Setup "The phone is $($devices[0].State). Unplug the cable, plug it in again, then run this again." }
$Serial = $devices[0].Serial

$sdk = [int](Invoke-Phone 'getprop ro.build.version.sdk')
Write-Host "$(Invoke-Phone 'getprop ro.product.model'), Android $(Invoke-Phone 'getprop ro.build.version.release')"
if ($sdk -lt 26) { Stop-Setup "Perch needs Android 8 or newer." }

if ($Undo) {
    $null = Invoke-Phone "appops set $package SYSTEM_ALERT_WINDOW default"
    Write-Host "Perch does not open by itself any more. After a restart it asks for a tap." -ForegroundColor Green
    exit 0
}

# --- The app ---
if (-not $Apk) {
    $Apk = Get-ChildItem (Join-Path $PSScriptRoot '..\releases\perch-*.apk') -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $Apk -or -not (Test-Path $Apk)) { Stop-Setup "The app file is missing. Name it with -Apk." }
Write-Step "Installing $(Split-Path $Apk -Leaf)"
$installed = Invoke-Adb @('-s', $Serial, 'install', '-r', $Apk)
if ($installed -match 'UPDATE_INCOMPATIBLE') { Stop-Setup "The phone has a Perch from another builder. Uninstall it first. That deletes its clips from the phone." }
if ($installed -match 'VERSION_DOWNGRADE') { Stop-Setup "The phone already has a newer Perch." }
if ($installed -notmatch 'Success') { Stop-Setup "Android did not install Perch: $installed" }

Write-Step "Giving Perch its permissions"
$wanted = @('CAMERA', 'RECORD_AUDIO')
if ($sdk -ge 33) { $wanted += 'POST_NOTIFICATIONS' }
foreach ($p in $wanted) {
    $said = Invoke-Phone "pm grant $package android.permission.$p"
    if ($said) { Stop-Setup "Android did not allow $p`: $said" }
}
$null = Invoke-Phone "appops set $package SYSTEM_ALERT_WINDOW allow"     # lets Perch open itself after a restart
$null = Invoke-Phone "dumpsys deviceidle whitelist +$package"            # no battery saving, and no question about it
$null = Invoke-Phone "appops set $package RUN_ANY_IN_BACKGROUND allow"

# --- The camera ---
$extras = ''
if ($Name) { $extras += " --es name64 $([Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($Name)))" }
if ($MakeCamera) { $extras += ' --ez switch true' }
Write-Step "Starting the camera"
$null = Invoke-Phone 'input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard'
$lock = Invoke-Phone 'locksettings verify'
$hasPin = $lock -match 'credential' -and $lock -notmatch 'verified successfully'
if ($hasPin -and (Invoke-Phone 'dumpsys trust') -match 'deviceLocked=1') {
    Stop-Setup "The phone is locked with a PIN, pattern or password. Unlock it, then run this again. Set the screen lock to None to avoid this."
}
switch (Send-Setup 'SETUP_CAMERA' $extras) {
    'ok' { }
    'viewer' { Stop-Setup "This phone is set up as a viewer. Add -MakeCamera to make it a camera." }
    default { Stop-Setup "Perch could not become a camera: $_" }
}
$null = Invoke-Phone "am start -n $package/.MainActivity"

$answer = 'no-network'
for ($i = 0; $i -lt 10 -and $answer -eq 'no-network'; $i++) { if ($i) { Start-Sleep 2 }; $answer = Send-Setup 'PAIRING_CODE' '' }
if ($answer -eq 'no-network') { Stop-Setup "The phone has no Wi-Fi. Connect it to your Wi-Fi, then run this again." }
$code, $picture = $answer -split '\|', 2
$text = $code.Substring('perch1.'.Length).Replace('-', '+').Replace('_', '/')
$camera = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($text.PadRight([int][Math]::Ceiling($text.Length / 4) * 4, '='))) | ConvertFrom-Json

# Only a camera that saves more and more seconds of video really works.
$port = Invoke-Adb @('-s', $Serial, 'forward', 'tcp:0', "tcp:$($camera.port)")
if ($port -notmatch '^\d+$') { Stop-Setup "adb could not reach Perch: $port" }
$first = $null; $works = $false; $paused = $false; $status = $null
try {
    for ($i = 0; $i -lt 30 -and -not $works; $i++) {
        Start-Sleep 1
        try { $status = Invoke-RestMethod "http://127.0.0.1:$port/api/status" -Headers @{ Authorization = "Bearer $($camera.token)" } -TimeoutSec 5 } catch { continue }
        if ($status.paused) { $paused = $true; break }
        if (-not $status.recording) { $first = $null; continue }
        if ($null -eq $first -or $status.recordingSeconds -lt $first) { $first = $status.recordingSeconds }
        $works = $status.recordingSeconds -ge $first + 2
    }
} finally { $null = Invoke-Adb @('-s', $Serial, 'forward', '--remove', "tcp:$port") }
if (-not $works -and -not $paused) { Stop-Setup "Perch is installed, but it does not record yet. Look at the phone's screen for a message." }

if ($paused) { Write-Host "`n'$($camera.name)' is ready, but recording is paused. Resume it from your viewer." -ForegroundColor Yellow }
else { Write-Host "`n'$($camera.name)' is recording in $($status.videoQuality)." -ForegroundColor Green }
if ($hasPin) {
    Write-Host "This phone has a PIN, pattern or password. After a restart, Perch starts only when somebody enters it. Set the screen lock to None to avoid that." -ForegroundColor Yellow
}
if ($ShowCode) { Write-Host "`nIn a browser, open http://$($camera.hosts[0]):$($camera.port) and paste this code:`n$code" }
if ((Invoke-Phone 'getprop ro.product.manufacturer') -match 'samsung') {
    Write-Host "Samsung phones can put apps to sleep. Add Perch in Settings > Battery > Background usage limits > Never sleeping apps." -ForegroundColor Yellow
}
if (-not $NoPicture) {
    # The code gives full access to this camera, so its picture stays in memory and never goes to the disk.
    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
    $form = New-Object Windows.Forms.Form -Property @{
        Text = 'Perch pairing code'; BackColor = 'White'; ClientSize = New-Object Drawing.Size(560, 560); StartPosition = 'CenterScreen'; TopMost = $true
    }
    $box = New-Object Windows.Forms.PictureBox -Property @{ Dock = 'Fill'; SizeMode = 'Zoom' }
    $box.Image = [Drawing.Image]::FromStream((New-Object IO.MemoryStream(, [Convert]::FromBase64String($picture))))
    $form.Controls.Add($box)
    Write-Host "`nOn your own phone, open Perch, tap Watch my cameras, and scan the code in the window. Close the window when you are done."
    $null = $form.ShowDialog()
    $form.Dispose()
}
