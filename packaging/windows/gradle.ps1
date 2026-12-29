# Runs Gradle for the workflow. When it fails, the reason becomes a note on the page of the run.
$root = Resolve-Path "$PSScriptRoot\..\.."
$log = "$root\build\windows-test\gradle-$($args[0].Replace(':', '')).log"
New-Item -ItemType Directory -Force (Split-Path $log) | Out-Null
# Tests that hang are ended after a while, and leave a note of what they were waiting for.
$stuck = "$root\build\windows-test\stuck.txt"
$watch = Start-ThreadJob -ArgumentList $stuck {
  param($stuck)
  Start-Sleep -Seconds 660
  & "$env:JAVA_HOME\bin\jps.exe" -l | Where-Object { $_ -match 'GradleWorkerMain' } | ForEach-Object {
    $id = [int]$_.Split(' ')[0]
    (& "$env:JAVA_HOME\bin\jstack.exe" $id) -join "`n" -split "`n`n" | Where-Object { $_ -match 'app\.univpn' } | ForEach-Object { ($_ -split "`n" | Select-Object -First 24) -join "`n" } | Add-Content $stuck
    Stop-Process -Id $id -Force
  }
}
# One after the other: the tests of all modules use the same Windows, and one VPN would disturb the next.
& "$root\gradlew.bat" --console=plain --no-parallel @args 2>&1 | ForEach-Object { "$_" } | Tee-Object $log
$code = $LASTEXITCODE
$watch | Stop-Job -PassThru | Remove-Job
if (Test-Path $stuck) {
  $text = Get-Content $stuck -Raw
  "::error title=Tests hang::" + $text.Substring(0, [Math]::Min(3500, $text.Length)).Replace('%', '%25').Replace("`r", '').Replace("`n", '%0A')
}
if ($code) {
  $lines = Get-Content $log
  $start = ($lines | Select-String -Pattern '^\* What went wrong|^e: |^FAILURE' | Select-Object -First 1).LineNumber
  $text = ($lines | Select-Object -Skip ([Math]::Max(0, $start - 1)) -First 45) -join "`n"
  if ($text.Length -gt 3500) { $text = $text.Substring(0, 3500) }
  "::error title=Gradle::" + $text.Replace('%', '%25').Replace("`r", '').Replace("`n", '%0A')
}
exit $code
