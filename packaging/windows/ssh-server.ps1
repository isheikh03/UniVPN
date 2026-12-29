# For automatic tests on a throwaway Windows, as administrator: starts the OpenSSH server of Windows, only reachable from
# this computer, with new keys, and a small website. Tells the tests about them through GITHUB_ENV.
$ErrorActionPreference = 'Stop'
$server = "$env:ProgramData\ssh"
trap {
  $log = Get-Content "$server\logs\sshd.log" -Tail 15 -ErrorAction SilentlyContinue
  "::error title=SSH server::$_ (line $($_.InvocationInfo.ScriptLineNumber))%0A" + ($log -join '%0A')
  exit 1
}
$sshd = "$env:SystemRoot\System32\OpenSSH\sshd.exe"
if (!(Test-Path $sshd) -or !(Get-Service sshd -ErrorAction SilentlyContinue)) {
  'Adding the OpenSSH server of Windows'
  Add-WindowsCapability -Online -Name (Get-WindowsCapability -Online -Name 'OpenSSH.Server*').Name | Out-Null
}
$dir = Join-Path $env:RUNNER_TEMP 'ssh'
New-Item -ItemType Directory -Force $dir, "$dir\www", $server | Out-Null
$keygen = "$env:SystemRoot\System32\OpenSSH\ssh-keygen.exe"
& $keygen -q -t ed25519 -N '' -f "$dir\host"
& $keygen -q -t rsa -b 4096 -N '' -f "$dir\user"
if (!(Test-Path "$dir\host") -or !(Test-Path "$dir\user")) { throw 'ssh-keygen made no keys' }

# The server refuses a key that others could read.
Copy-Item "$dir\host" "$server\univpn_test_host"
Copy-Item "$dir\user.pub" "$server\univpn_test_users"
foreach ($file in 'univpn_test_host', 'univpn_test_users') {
  # The numbers mean Windows itself and the administrators, in every language.
  icacls "$server\$file" /inheritance:r /grant '*S-1-5-18:F' '*S-1-5-32-544:F' | Out-Null
}
@"
Port 2222
ListenAddress 127.0.0.1
HostKey __PROGRAMDATA__/ssh/univpn_test_host
AuthorizedKeysFile __PROGRAMDATA__/ssh/univpn_test_users
PasswordAuthentication no
AllowTcpForwarding yes
SyslogFacility LOCAL0
LogLevel VERBOSE
"@ | Set-Content -Encoding ascii "$server\sshd_config"
Restart-Service sshd

'through the tunnel' | Set-Content "$dir\www\index.html"
Start-Process "$env:JAVA_HOME\bin\jwebserver.exe" -ArgumentList '-p', '8000', '-d', "$dir\www" -WindowStyle Hidden
foreach ($port in 2222, 8000) {
  for ($i = 0; !(Test-NetConnection 127.0.0.1 -Port $port -InformationLevel Quiet -WarningAction SilentlyContinue); $i++) {
    if ($i -gt 10) { throw "Nothing answers at port $port" }
    Start-Sleep 1
  }
}
@"
UNIVPN_SSH=$env:USERNAME@127.0.0.1:2222
UNIVPN_SSH_KEY=$dir\user
UNIVPN_SSH_HOST_KEY=$dir\host.pub
UNIVPN_SSH_PAGE=http://127.0.0.1:8000/index.html
"@ | Add-Content $env:GITHUB_ENV
'The SSH server and the website answer.'
