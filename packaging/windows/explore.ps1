# Dials the servers of the VPN lab with Windows' own tools, to compare with what UniVPN does. Only for a throwaway Windows.
$ErrorActionPreference = 'Continue'
$env:WSL_UTF8 = '1'
function Note($title, $text) { if ($text.Length -gt 3800) { $text = $text.Substring(0, 3800) }; "::notice title=$title::" + $text.Replace('%', '%25').Replace("`r", '').Replace("`n", '%0A') }
function Lab($command) { (wsl.exe -d Ubuntu-24.04 -u root -- bash -c $command 2>&1 | ForEach-Object { "$_" }) -join "`n" }
$book = "$env:APPDATA\Microsoft\Network\Connections\Pbk\rasphone.pbk"
Add-VpnConnection -Name ref-ikev2 -ServerAddress vpn.lab.test -TunnelType Ikev2 -AuthenticationMethod Eap -EncryptionLevel Required -Force
Add-VpnConnection -Name ref-sstp -ServerAddress sstp.lab.test -TunnelType Sstp -AuthenticationMethod MSChapv2 -EncryptionLevel Required -Force
Add-VpnConnection -Name ref-l2tp -ServerAddress vpn.lab.test -TunnelType L2tp -L2tpPsk 'lab shared key' -AuthenticationMethod MSChapv2 -EncryptionLevel Required -Force
$lines = Get-Content $book
Note 'Entries Windows makes' (($lines | Where-Object { $_ -match '^\[|^(VpnStrategy|DataEncryption|CustomAuth|AuthRestr|IpPrior|Ipv6Prior|IpNBT|Ipv6?Interface|ExcludedProtocols|PreferredDevice|LcpExt|SwCompr|NegotiateM|UseRas|Type|BaseProtocol|ShareMs|BindMs|ms_|Options|DisableIKE|UseCountry|AlwaysOn|NumCustom|PlumbIKE|CacheCred)' }) -join "`n")
$text = ''
foreach ($split in $true, $false) {
  foreach ($kind in 'ref-sstp', 'ref-l2tp', 'ref-ikev2') {
    Set-VpnConnection -Name $kind -SplitTunneling $split -Force
    foreach ($try in 1, 2) {
      $time = Get-Date
      $answer = (rasdial.exe $kind sam right-Pass1 2>&1 | Where-Object { "$_".Trim() } | Select-Object -Last 3) -join ' / '
      $text += "$kind split=$split try=$try code=$LASTEXITCODE after $([int]((Get-Date) - $time).TotalSeconds) s: $answer`n"
      if (!$LASTEXITCODE) { $text += "   " + ((Get-NetIPAddress -InterfaceAlias $kind -ErrorAction SilentlyContinue | ForEach-Object IPAddress) -join ', ') + "`n" }
      rasdial.exe $kind /disconnect | Out-Null
    }
  }
}
Note 'rasdial' $text
Note 'Windows log' ((Get-WinEvent -FilterHashtable @{ LogName = 'Application'; ProviderName = 'RasClient' } -MaxEvents 14 -ErrorAction SilentlyContinue | Sort-Object TimeCreated | ForEach-Object { $_.Message -replace '\s+', ' ' -replace 'CoId=\{.*?\}: ', '' }) -join "`n")
Note 'IKEv2 on the server' (Lab "docker exec univpn-lab-vpn grep -E '\[(IKE|ENC|NET)\]' /var/log/charon.log | grep -A200 'IKE_SA_INIT' | grep -vE 'keep alive' | cut -c1-150 | head -n 40")
Note 'PPP on the server' (Lab "docker exec univpn-lab-vpn tail -n 40 /var/log/pppd.log; docker exec univpn-lab-sstp sh -c 'ls /usr/vpnserver/server_log /var/log/vpnserver 2>/dev/null; tail -n 40 /usr/vpnserver/server_log/*.log 2>/dev/null' | cut -c1-200 | tail -n 30")
foreach ($kind in 'ref-sstp', 'ref-l2tp', 'ref-ikev2') { Remove-VpnConnection -Name $kind -Force }
exit 0
