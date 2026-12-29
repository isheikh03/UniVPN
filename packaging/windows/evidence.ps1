# For automatic tests on a throwaway Windows. With a name: writes down what the network looks like now, as that test has just failed.
# Without one: shows everything that was written down on the page of the GitHub run.
param([string] $name)
$folder = Join-Path (Resolve-Path "$PSScriptRoot\..\..") 'build\windows-test\evidence'
New-Item -ItemType Directory -Force $folder | Out-Null
$env:WSL_UTF8 = '1'
function Linux([string] $command) { wsl.exe -d Ubuntu-24.04 -u root -- bash -c $command 2>&1 | ForEach-Object { "$_" } }
function Get-Answer([string] $address, [int] $port) {
  $client = [Net.Sockets.TcpClient]::new()
  try { if ($client.ConnectAsync($address, $port).Wait(3000)) { "${address}:$port answers" } else { "${address}:$port is silent" } } catch { "${address}:$port $($_.Exception.InnerException.InnerException.Message)" } finally { $client.Dispose() }
}
if ($name) {
  & {
    "$name failed at $((Get-Date).ToUniversalTime().ToString('HH:mm:ss')) UTC"
    '--- routes'
    Get-NetRoute -AddressFamily IPv4 | Where-Object { $_.DestinationPrefix -notmatch '^(127|224|255)\.' } | ForEach-Object { "$($_.DestinationPrefix) > $($_.NextHop) $($_.InterfaceAlias) $($_.RouteMetric)+$($_.InterfaceMetric)" }
    foreach ($address in '10.71.2.10', '10.71.2.11') { $way = Find-NetRoute -RemoteIPAddress $address; "$address goes through $($way[1].InterfaceAlias) as $($way[0].IPAddress), $($way[1].DestinationPrefix) > $($way[1].NextHop)" }
    '--- answers'
    Get-Answer 10.71.2.10 80; Get-Answer 10.71.2.10 8443; Get-Answer 10.71.2.11 443
    Get-NetNeighbor -AddressFamily IPv4 | Where-Object { $_.InterfaceAlias -match 'WSL' -and $_.State -ne 'Permanent' } | ForEach-Object { "$($_.IPAddress) $($_.LinkLayerAddress) $($_.State)" }
    Linux "hostname -I; docker ps -a --format '{{.Names}} {{.Status}}'"
    '--- adapters'
    Get-NetAdapter -IncludeHidden | Where-Object Status -eq 'Up' | ForEach-Object { "$($_.Name) | $($_.InterfaceDescription) | $((Get-NetIPInterface -InterfaceIndex $_.ifIndex -AddressFamily IPv4 -ErrorAction SilentlyContinue).NlMtu)" }
    '--- packets'
    Linux "tail -n 45 /var/log/packets.log | cut -c12-20,27-150"
    if ($name -match 'openvpn|sophos') { '--- server'; Linux "docker exec univpn-lab-vpn tail -n 25 /var/log/$name.log | cut -c12-200" }
    if ($name -match 'IKEV2|L2TP') { '--- server'; Linux "docker exec univpn-lab-vpn tail -n 40 /var/log/charon.log | cut -c1-140; docker exec univpn-lab-vpn ps -eo pid,stat,wchan:20,args | grep -E 'charon|pppd|xl2tpd' | cut -c1-120" }
    if ($name -eq 'SSTP') { '--- server'; Linux "docker exec univpn-lab-sstp sh -c 'find / -name vpn_*.log -not -path /proc/* 2>/dev/null | xargs tail -n 25'" }
  } *>&1 | ForEach-Object { "$_" } | Set-Content "$folder\$(Get-Date -Format HHmmss)-$name.txt"
  exit 0
}
# GitHub shows ten notes of a step at most, and only the beginning of long ones.
$shown = 0
foreach ($file in Get-ChildItem $folder -Filter *.txt) {
  $text = Get-Content $file -Raw
  for ($start = 0; $start -lt $text.Length -and $start -lt 10500 -and $shown -lt 10; $start += 3500) {
    "::notice title=$($file.BaseName)::" + $text.Substring($start, [Math]::Min(3500, $text.Length - $start)).Replace('%', '%25').Replace("`r", '').Replace("`n", '%0A')
    $shown++
  }
}
exit 0
