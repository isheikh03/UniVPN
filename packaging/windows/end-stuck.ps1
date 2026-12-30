# Runs next to the tests. Ends each test process that takes too long, however many there are, and writes down what it was waiting for.
# report.ps1 shows that, also when GitHub stops the run.
param([string] $folder, [string] $log, [int] $limit = 540, [int] $pause = 15)
$ErrorActionPreference = 'Continue'
$seen = @{}

# A program that hangs may also keep the tools waiting that look into it.
function Get-Output([string] $tool, [string[]] $arguments) {
  $file = [IO.Path]::GetTempFileName()
  try {
    $process = Start-Process "$env:JAVA_HOME/bin/$tool.exe" -ArgumentList $arguments -RedirectStandardOutput $file -RedirectStandardError "$file.err" -PassThru
    if (!$process.WaitForExit(20000)) { $process.Kill(); return "$tool got no answer" }
    $text = Get-Content $file -Raw
    if ($text) { $text } else { "$tool said: $(Get-Content "$file.err" -Raw)" }
  } catch { "${tool}: $_" } finally { Remove-Item $file, "$file.err" -Force -ErrorAction SilentlyContinue }
}

while ($true) {
  Start-Sleep -Seconds $pause
  foreach ($line in (Get-Output 'jps' '-l') -split "\r?\n" -match 'GradleWorkerMain') {
    $id = [int]$line.Split(' ')[0]
    $process = Get-Process -Id $id -ErrorAction SilentlyContinue
    if (!$process -or $seen[$id] -or ((Get-Date) - $process.StartTime).TotalSeconds -lt $limit) { continue }
    $seen[$id] = $true
    $task = (Get-Content $log -ErrorAction SilentlyContinue | Select-String '^> Task (\S+:test)' | Select-Object -Last 1).Matches.Groups[1].Value
    $file = Join-Path $folder "stuck-$($seen.Count).txt"
    "$task was ended after $limit seconds" | Set-Content $file
    $threads = (Get-Output 'jstack' '-l', "$id") -replace "`r", '' -split '\n(?=")'
    # The thread of the tests first. It names the test.
    $own = @($threads | Where-Object { $_ -match 'app\.univpn' -or $_ -match '^jstack' } | Sort-Object { $_ -notmatch '^"Test worker"' } -Stable)
    if (!$own) { $own = @($threads | Where-Object { $_ -match '^"Test worker"' }) }
    $own | ForEach-Object { ''; ($_ -split "`n" -match '\S' | Select-Object -First 30) -join "`n" } | Add-Content $file
    Stop-Process -Id $id -Force
    if (!$process.WaitForExit(15000)) { "`nWindows can't end this process either." | Add-Content $file }
  }
}
