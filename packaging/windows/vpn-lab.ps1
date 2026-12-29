# For automatic tests on a throwaway Windows, as administrator: starts the VPN lab in WSL 2 and makes Windows trust its certificate.
# Without WSL 2 the VPN tests are skipped, and the page of the run says so.
$ErrorActionPreference = 'Stop'
$root = Resolve-Path "$PSScriptRoot\..\.."
$out = "$root\build\windows-test"
New-Item -ItemType Directory -Force $out | Out-Null
$log = "$out\vpn-lab.log"
function Tail { (Get-Content $log -Tail 12 -ErrorAction SilentlyContinue) -replace "`0", '' -join '%0A' }
trap { "::warning title=VPN lab::$_ (line $($_.InvocationInfo.ScriptLineNumber))%0A$(Tail)"; exit 0 }
$env:WSL_UTF8 = '1'
function Linux([string] $command) {
  wsl.exe -d Ubuntu-24.04 -u root -- bash -c $command 2>&1 | ForEach-Object { "$_" } | Tee-Object -Append $log
  if ($LASTEXITCODE) { throw "Linux: $command gave $LASTEXITCODE" }
}
wsl.exe --version 2>&1 | ForEach-Object { "$_" } | Tee-Object -Append $log
wsl.exe --set-default-version 2 2>&1 | ForEach-Object { "$_" } | Tee-Object -Append $log
wsl.exe --install -d Ubuntu-24.04 --no-launch 2>&1 | ForEach-Object { "$_" } | Tee-Object -Append $log
Linux 'true'
# Keeps Linux running while the tests do.
Start-Process wsl.exe -ArgumentList '-d', 'Ubuntu-24.04', '-u', 'root', '--', 'sleep', 'infinity' -WindowStyle Hidden
$path = (wsl.exe -d Ubuntu-24.04 -u root -- wslpath -u ("$root" -replace '\\', '/')).Trim()
Linux "rm -rf /root/lab && cp -r '$path/scripts/vpn-lab' /root/lab && bash /root/lab/windows.sh"
$address = (wsl.exe -d Ubuntu-24.04 -u root -- hostname -I).Trim().Split(' ')[0]
# One route for 10.71.2.8 to 10.71.2.11. It must not begin at the address of a server: OpenVPN and Windows add a route to the server
# and remove it afterwards, and then Windows also takes away one that only begins at the same address.
route.exe add 10.71.2.8 mask 255.255.255.252 $address | Out-Null
Add-Content "$env:SystemRoot\System32\drivers\etc\hosts" "`r`n10.71.2.10 vpn.lab.test`r`n10.71.2.11 sstp.lab.test`r`n10.71.2.10 other.lab.test`r`n10.71.2.11 other-sstp.lab.test"
wsl.exe -d Ubuntu-24.04 -u root -- cat /var/lib/univpn-lab/out/ca.crt | Set-Content -Encoding ascii "$out\lab-ca.crt"
Import-Certificate -FilePath "$out\lab-ca.crt" -CertStoreLocation Cert:\LocalMachine\Root | Out-Null
New-Item -ItemType Directory -Force "$out\lab" | Out-Null
# The file of a Sophos firewall sends the way to the server through the router of the internet. Here the server is elsewhere, so this line would cut it off.
foreach ($file in 'openvpn.ovpn', 'sophos.ovpn', 'wireguard4.conf') { wsl.exe -d Ubuntu-24.04 -u root -- cat "/var/lib/univpn-lab/out/$file" | Where-Object { $_ -notmatch '^route remote_host .* net_gateway' } | Set-Content -Encoding ascii "$out\lab\$file" }
if ((Invoke-WebRequest 'http://10.71.2.10/' -TimeoutSec 10 -SkipHttpErrorCheck).StatusCode -ne 200) { throw 'The VPN server does not answer' }
"The server sees this computer as $([Text.Encoding]::ASCII.GetString((Invoke-WebRequest 'http://10.71.2.10/').Content))" | Tee-Object -Append $log
if (!(Test-NetConnection sstp.lab.test -Port 443 -InformationLevel Quiet)) { throw 'The SSTP server does not answer' }
# What arrives in Linux and leaves it, for evidence.ps1.
Start-Process wsl.exe -ArgumentList '-d', 'Ubuntu-24.04', '-u', 'root', '--', 'bash', '-c', '"tcpdump -i eth0 -nn -q -tttt -l net 10.71.2.0/24 > /var/log/packets.log 2>&1"' -WindowStyle Hidden
"UNIVPN_LAB=windows`nUNIVPN_LAB_FILES=$out\lab`nUNIVPN_LAB_EVIDENCE=$PSScriptRoot\evidence.ps1" | Add-Content $env:GITHUB_ENV
"::notice title=VPN lab::$(Tail)"
