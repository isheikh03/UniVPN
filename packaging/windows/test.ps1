# Installs the new .msi, starts UniVPN, and removes it again. For a throwaway Windows only: run it as administrator.
$ErrorActionPreference = 'Stop'
trap { "::error title=Installer::$_ (line $($_.InvocationInfo.ScriptLineNumber))"; exit 1 }
$root = Resolve-Path "$PSScriptRoot\..\.."
$out = "$root\build\windows-test"
New-Item -ItemType Directory -Force $out | Out-Null
$msi = (Get-ChildItem "$root\app\build\compose\binaries\main\msi\*.msi" | Select-Object -First 1).FullName
$data = "$env:LOCALAPPDATA\UniVPN"
$exe = "$env:ProgramFiles\UniVPN\UniVPN.exe"
Start-Transcript "$out\result.txt" -UseMinimalHeader | Out-Null
try {
if (Test-Path $data) { throw "$data exists already" }

function Check($what, $ok) { if ($ok) { "ok      $what" } else { throw "FAILED  $what" } }
function Run-Msi($action, $log) {
  $code = (Start-Process msiexec.exe -ArgumentList $action, "`"$msi`"", '/qn', '/norestart', '/l*v', "`"$out\$log`"" -Wait -PassThru).ExitCode
  Check "msiexec $action gave $code" ($code -eq 0)
}
function Picture($name) {
  Add-Type -AssemblyName System.Windows.Forms, System.Drawing
  $b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
  $image = New-Object System.Drawing.Bitmap $b.Width, $b.Height
  try { [System.Drawing.Graphics]::FromImage($image).CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size); $image.Save("$out\$name.png") } catch { "No picture: $_" }
}
function Wait-For($what, $seconds, $test) {
  for ($i = 0; $i -lt $seconds * 2; $i++) { if (& $test) { return "ok      $what" }; Start-Sleep -Milliseconds 500 }
  Picture 'failure'
  if (Test-Path "$data\logs") { Get-Content "$data\logs\univpn.log" }
  throw "FAILED  $what"
}
function Windows-Open { @(Get-Process UniVPN -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowTitle -eq 'UniVPN' }).Count }

Get-Item $msi | Select-Object Name, Length
Run-Msi '/i' 'install.log'
Check 'the program is installed' (Test-Path $exe)
Check 'it is in the Start menu' (@(Get-ChildItem "$env:ProgramData\Microsoft\Windows\Start Menu\Programs" -Recurse -Filter 'UniVPN*.lnk').Count -ge 1)
Check 'its files cannot be changed without administrator rights' (!((Get-Acl $exe).Access | Where-Object { $_.IdentityReference -match 'Users|Everyone' -and $_.FileSystemRights -match 'Write|Modify|FullControl' }))

Start-Process $exe
Wait-For 'its window opens' 60 { (Windows-Open) -eq 1 }
Start-Sleep 3
Picture 'started'
$log = Get-Content "$data\logs\univpn.log" -Raw
$log
Check 'the log has no errors' ($log -match 'UniVPN started' -and $log -notmatch 'level=(ERROR|WARN)')
"Memory: {0:N0} MB" -f ((Get-Process UniVPN | Measure-Object WorkingSet64 -Sum).Sum / 1MB)

$second = Start-Process $exe -PassThru
Check 'a second start ends by itself' ($second.WaitForExit(15000))
Check 'there is still one window' ((Windows-Open) -eq 1)

Get-Process UniVPN | Where-Object { $_.MainWindowTitle -eq 'UniVPN' } | ForEach-Object { $_.CloseMainWindow() | Out-Null }
Wait-For 'closing the window ends it' 20 { !(Get-Process UniVPN -ErrorAction SilentlyContinue) }

Run-Msi '/x' 'remove.log'
Check 'the program is gone' (!(Test-Path $exe))
Check 'the data of the user stays' (Test-Path "$data\univpn.db")
} finally { Stop-Transcript | Out-Null }
