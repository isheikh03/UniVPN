# For automatic tests on a throwaway Windows, as administrator: installs the official programs that UniVPN uses for some
# VPN types, in the versions that were checked. Tells the tests about them through GITHUB_ENV.
$ErrorActionPreference = 'Stop'
trap { "::error title=VPN programs::$_ (line $($_.InvocationInfo.ScriptLineNumber))"; exit 1 }
$dir = Join-Path $env:RUNNER_TEMP 'vpn-clients'
New-Item -ItemType Directory -Force $dir | Out-Null
function Get-Checked([string] $address, [string] $sum) {
  $file = Join-Path $dir ($address -split '/')[-1]
  Invoke-WebRequest $address -OutFile $file -MaximumRetryCount 3 -RetryIntervalSec 5
  if ((Get-FileHash $file -Algorithm SHA256).Hash -ne $sum) { throw "$file is not the file that was checked" }
  $file
}
function Install([string] $file, [string[]] $options) {
  $process = Start-Process msiexec.exe -ArgumentList (@('/i', "`"$file`"", '/qn', '/norestart') + $options) -Wait -PassThru
  if ($process.ExitCode -notin 0, 3010) { throw "$file gave $($process.ExitCode)" }
}
Install (Get-Checked 'https://build.openvpn.net/downloads/releases/OpenVPN-2.7.10-I001-amd64.msi' '77b20c83628280422ca04d8979ff61e5871592283231b258eec63afd1e8f3bc3')
if ((Get-Service OpenVPNServiceInteractive).Status -ne 'Running') { Start-Service OpenVPNServiceInteractive }
Install (Get-Checked 'https://download.wireguard.com/windows-client/wireguard-amd64-1.1.1.msi' '7bfed60ad61b785c914b38b61555a975488e1d3ec472dbfb2fcdf498fca75242') @('DO_NOT_LAUNCH=1')
$shadowsocks = Get-Checked 'https://github.com/shadowsocks/shadowsocks-rust/releases/download/v1.25.0/shadowsocks-v1.25.0.x86_64-pc-windows-msvc.zip' '882151ea5c52941d4a3360ebd12c74c6d6bd1b599596089ef1811b379c705666'
Expand-Archive $shadowsocks "$dir\shadowsocks" -Force
"UNIVPN_OPENVPN_WINDOWS=adapter`nUNIVPN_WIREGUARD_WINDOWS=driver`nUNIVPN_SHADOWSOCKS_WINDOWS=$dir\shadowsocks" | Add-Content $env:GITHUB_ENV
"::notice title=VPN programs::OpenVPN, WireGuard and Shadowsocks are installed"
