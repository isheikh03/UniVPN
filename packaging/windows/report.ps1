# Turns the results of the tests into notes on the page of the GitHub run, so that nobody has to search the log.
$root = Resolve-Path "$PSScriptRoot\..\.."
function Note($kind, $title, $text) {
  if ($text.Length -gt 3500) { $text = $text.Substring(0, 3500) }
  "::$kind title=$title::" + $text.Replace('%', '%25').Replace("`r", '').Replace("`n", '%0A')
}
Get-ChildItem "$root\build\windows-test\stuck-*.txt" -ErrorAction SilentlyContinue | ForEach-Object { Note 'error' 'Tests hang' (Get-Content $_.FullName -Raw) }
$count = @{ tests = 0; skipped = 0; failed = 0 }
$real = @(); $left = @()
Get-ChildItem $root -Recurse -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue | Where-Object { $_.FullName -match 'test-results' } | ForEach-Object {
  $suite = ([xml](Get-Content $_.FullName -Raw)).testsuite
  $count.tests += [int]$suite.tests; $count.skipped += [int]$suite.skipped; $count.failed += [int]$suite.failures + [int]$suite.errors
  foreach ($case in $suite.testcase) { if ($case.failure) { Note 'error' "$($suite.name)" "$($case.name)`n$($case.failure.'#text')" } }
  foreach ($case in $suite.testcase) {
    $name = "$($suite.name -replace '.*\.', ''): $($case.name)"
    if ($null -ne $case.SelectSingleNode('skipped')) { $left += $name } elseif ($suite.name -match 'Windows|SafetyTest' -or $case.name -match 'real') { $real += "$name ($($case.time) s)" }
  }
  if ($suite.name -match 'RealWindows|WindowsAppTest') { Note 'notice' 'What Windows answered' ((($suite.'system-out'.'#cdata-section') -split "`n" | Where-Object { $_ -notmatch ' INFO |^\d\d:' -or $_ -match 'RemoteAccessEngine|ForWindows|OpenVpnSession' } | Where-Object { $_ -notmatch '^\s+at ' }) -join "`n") }
}
Note 'notice' 'Tests' "$($count.tests) tests, $($count.failed) failed, $($count.skipped) skipped`n`nRan against Windows:`n$($real -join "`n")`n`nSkipped:`n$($left -join "`n")"
$installer = "$root\build\windows-test\result.txt"
if (Test-Path $installer) { Note 'notice' 'Installer' (Get-Content $installer -Raw) }
$ssh = "$env:ProgramData\ssh\logs\sshd.log"
if ((Test-Path $ssh) -and $count.failed) { Note 'notice' 'SSH server' ((Get-Content $ssh -Tail 30) -join "`n") }
if ($env:UNIVPN_LAB -and $count.failed) {
  $env:WSL_UTF8 = '1'
  function Lab($title, $command) { Note 'notice' $title ((wsl.exe -d Ubuntu-24.04 -u root -- bash -c $command 2>&1 | ForEach-Object { "$_" }) -join "`n") }
  Lab 'IPsec server' "docker exec univpn-lab-vpn tail -n 400 /var/log/charon.log | grep -vE 'sending keep alive|\[CFG\].*(stroke|loaded|loading)' | cut -c1-170 | tail -n 32"
  Lab 'IPsec sign-ins' "docker exec univpn-lab-vpn grep -E 'EAP|peer config|constraint|established between' /var/log/charon.log | cut -c1-150 | tail -n 30"
  Lab 'L2TP server' "docker exec univpn-lab-vpn tail -n 25 /var/log/xl2tpd.log; docker exec univpn-lab-vpn ip -s xfrm state | head -30"
  Lab 'OpenVPN and WireGuard servers' "docker exec univpn-lab-vpn tail -n 25 /var/log/openvpn.log; docker exec univpn-lab-vpn wg show wg0 | grep -v key"
}
