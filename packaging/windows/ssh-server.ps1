# For automatic tests on a throwaway Windows: starts the SSH server that comes with Git, only reachable from this computer,
# with new keys, and a small website. Tells the tests about them through GITHUB_ENV.
$ErrorActionPreference = 'Stop'
trap { "::error title=SSH server::$_ (line $($_.InvocationInfo.ScriptLineNumber))"; exit 1 }
$dir = Join-Path $env:RUNNER_TEMP 'ssh'
New-Item -ItemType Directory -Force $dir | Out-Null
$git = 'C:\Program Files\Git\usr\bin'
& "$git\ssh-keygen.exe" -q -t ed25519 -N '' -f "$dir\host"
& "$git\ssh-keygen.exe" -q -t rsa -b 4096 -N '' -f "$dir\user"
if (!(Test-Path "$dir\host") -or !(Test-Path "$dir\user")) { throw 'ssh-keygen made no keys' }
$posix = & "$git\cygpath.exe" -u $dir
@"
Port 2222
ListenAddress 127.0.0.1
HostKey $posix/host
AuthorizedKeysFile $posix/user.pub
PidFile $posix/pid
StrictModes no
PasswordAuthentication no
AllowTcpForwarding yes
LogLevel VERBOSE
"@ | Set-Content -Encoding ascii "$dir\config"
Start-Process "$git\sshd.exe" -ArgumentList '-D', '-f', "$posix/config", '-E', "$posix/log" -WindowStyle Hidden
New-Item -ItemType Directory -Force "$dir\www" | Out-Null
'through the tunnel' | Set-Content "$dir\www\index.html"
Start-Process "$env:JAVA_HOME\bin\jwebserver.exe" -ArgumentList '-p', '8000', '-d', "$dir\www" -WindowStyle Hidden
foreach ($port in 2222, 8000) {
  for ($i = 0; !(Test-NetConnection 127.0.0.1 -Port $port -InformationLevel Quiet -WarningAction SilentlyContinue); $i++) {
    if ($i -gt 10) { Get-Content "$dir\log" -ErrorAction SilentlyContinue; throw "Nothing answers at port $port" }
    Start-Sleep 1
  }
}
$user = & "$git\whoami.exe"
@"
UNIVPN_SSH=$user@127.0.0.1:2222
UNIVPN_SSH_KEY=$dir\user
UNIVPN_SSH_HOST_KEY=$dir\host.pub
UNIVPN_SSH_PAGE=http://127.0.0.1:8000/index.html
"@ | Add-Content $env:GITHUB_ENV
