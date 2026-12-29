# Tries ways to use the VPN client of Windows with the servers of the VPN lab, whose passwords are public. Only for a throwaway Windows.
$ErrorActionPreference = 'Continue'
$env:WSL_UTF8 = '1'
function Note($title, $text) { if ($text.Length -gt 3800) { $text = $text.Substring(0, 3800) }; "::notice title=$title::" + $text.Replace('%', '%25').Replace("`r", '').Replace("`n", '%0A') }
function Lab($command) { (wsl.exe -d Ubuntu-24.04 -u root -- bash -c $command 2>&1 | ForEach-Object { "$_" }) -join "`n" }
Add-Type -TypeDefinition @'
using System; using System.Text; using System.Threading; using System.Collections.Generic; using System.Runtime.InteropServices;
public static class Ras {
  const string D = "rasapi32.dll"; const CharSet U = CharSet.Unicode;
  [DllImport(D, CharSet = U)] static extern int RasSetEntryPropertiesW(string book, string name, byte[] e, int size, IntPtr d, int n);
  [DllImport(D, CharSet = U)] static extern int RasDeleteEntryW(string book, string name);
  [DllImport(D, CharSet = U)] static extern int RasSetCredentialsW(string book, string name, byte[] c, bool clear);
  [DllImport(D, CharSet = U)] static extern int RasSetCustomAuthDataW(string book, string name, byte[] data, int size);
  [DllImport(D, CharSet = U)] static extern int RasGetEapUserIdentityW(string book, string name, int flags, IntPtr window, out IntPtr identity);
  [DllImport(D, CharSet = U)] static extern int RasDialW(IntPtr ext, string book, byte[] p, int kind, Step step, ref IntPtr c);
  [DllImport(D)] static extern int RasHangUpW(IntPtr c);
  [DllImport(D)] static extern int RasGetConnectStatusW(IntPtr c, byte[] s);
  [DllImport("eappcfg.dll")] static extern int EapHostPeerCredentialsXml2Blob(int flags, IntPtr node, int size, byte[] config, out int outSize, out IntPtr blob, byte[] type, out IntPtr error);
  [DllImport(D, CharSet = U)] static extern int RasGetEntryPropertiesW(string book, string name, byte[] e, ref int size, IntPtr d, IntPtr n);
  delegate void Step(int message, int state, int error);
  static void Put(byte[] b, int at, int v) { BitConverter.GetBytes(v).CopyTo(b, at); }
  static void Put(byte[] b, int at, string v) { Encoding.Unicode.GetBytes(v).CopyTo(b, at); }
  static readonly byte[] Custom = Convert.FromHexString("314442431A00000008000000010000000000000000000000");
  public static string Try(string book, string name, string server, int strategy, string device, int options, int more, bool custom, bool save, string how, IntPtr node, bool keep, int wait, int hold, string url) {
    var text = new StringBuilder(); var e = new byte[6724]; int r; int had = 6724; Put(e, 0, 6724);
    if (keep) { r = RasGetEntryPropertiesW(book, name, e, ref had, IntPtr.Zero, IntPtr.Zero); if (r != 0) { text.Append("(new entry) "); e = new byte[6724]; } }
    Put(e, 0, 6724); Put(e, 4, options); Put(e, 38, server); Put(e, 324, 12); Put(e, 328, 1); Put(e, 1892, "vpn"); Put(e, 1926, device);
    Put(e, 3496, 2); Put(e, 3500, 1); if (strategy == 7) Put(e, 3504, 26); Put(e, 4044, strategy); Put(e, 4048, more);
    r = RasSetEntryPropertiesW(book, name, e, e.Length, IntPtr.Zero, 0); if (r != 0) text.Append("entry=" + r + " ");
    if (custom) { r = RasSetCustomAuthDataW(book, name, Custom, Custom.Length); if (r != 0) text.Append("custom=" + r + " "); }
    if (save) { var c = new byte[1068]; Put(c, 0, 1068); Put(c, 4, 3); Put(c, 8, "sam"); Put(c, 522, "right-Pass1"); r = RasSetCredentialsW(book, name, c, false); if (r != 0) text.Append("credentials=" + r + " "); }
    if (strategy == 3) { var c = new byte[1068]; Put(c, 0, 1068); Put(c, 4, 16); Put(c, 522, "lab shared key"); r = RasSetCredentialsW(book, name, c, false); if (r != 0) text.Append("key=" + r + " "); }
    var p = new byte[2120]; Put(p, 0, 2120); Put(p, 4, name); Put(p, 1034, "sam"); Put(p, 1548, "right-Pass1");
    IntPtr ext = IntPtr.Zero, blob = IntPtr.Zero; int size = 0;
    if (how == "identity") {
      IntPtr id; r = RasGetEapUserIdentityW(book, name, 2, IntPtr.Zero, out id); text.Append("identity=" + r + " ");
      if (r == 0) { size = Marshal.ReadInt32(id, 516); blob = id + 520; text.Append("user=" + Marshal.PtrToStringUni(id) + " size=" + size + " "); }
    }
    if (how == "xml") {
      IntPtr error; r = EapHostPeerCredentialsXml2Blob(0, node, 0, null, out size, out blob, new byte[16], out error); text.Append("xml=" + r.ToString("x") + " size=" + size + " ");
      if (r == 0) { var b = new byte[Math.Min(size, 64)]; Marshal.Copy(blob, b, 0, b.Length); text.Append(Convert.ToHexString(b) + " "); }
    }
    if (blob != IntPtr.Zero) { ext = Marshal.AllocHGlobal(60); for (int i = 0; i < 60; i++) Marshal.WriteByte(ext, i, 0); Marshal.WriteInt32(ext, 0, 60); Marshal.WriteInt32(ext, 32, size); Marshal.WriteInt64(ext, 36, blob.ToInt64()); }
    var done = new ManualResetEvent(false); var steps = new List<string>(); int last = -1;
    Step step = (m, s, x) => { lock (steps) steps.Add(s + (x == 0 ? "" : ":" + x)); if (x != 0 || s >= 0x2000) { last = x; done.Set(); } };
    IntPtr conn = IntPtr.Zero; var time = DateTime.Now;
    r = RasDialW(ext, book, p, 0, step, ref conn);
    if (r != 0) text.Append("dial=" + r + " "); else if (!done.WaitOne(40000)) text.Append("timeout ");
    text.Append((r == 0 && last == 0 ? "CONNECTED" : "failed") + " after " + (int)(DateTime.Now - time).TotalMilliseconds + " ms"); if (last != 0) lock (steps) text.Append(" steps " + string.Join(" ", steps));
    if (last == 0 && hold > 0) {
      var until = DateTime.Now.AddMilliseconds(hold); int good = 0, bad = 0;
      using (var http = new System.Net.Http.HttpClient { Timeout = TimeSpan.FromSeconds(2) }) while (DateTime.Now < until) { try { http.GetStringAsync(url).Wait(); good++; } catch (Exception) { bad++; } Thread.Sleep(300); }
      text.Append(" web " + good + "/" + (good + bad));
    }
    var hang = DateTime.Now;
    if (conn != IntPtr.Zero) { RasHangUpW(conn); for (int i = 0; i < 200; i++) { var s = new byte[608]; Put(s, 0, 608); if (RasGetConnectStatusW(conn, s) != 0) break; Thread.Sleep(50); } }
    text.Append(" down " + (int)(DateTime.Now - hang).TotalMilliseconds);
    for (int i = 0; i < 100 && Array.Exists(System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces(), n => n.Name == name); i++) Thread.Sleep(50);
    text.Append(" adapter gone " + (int)(DateTime.Now - hang).TotalMilliseconds); GC.KeepAlive(step); if (!keep) RasDeleteEntryW(book, name); Thread.Sleep(wait); return text.ToString();
  }
}
'@
$xml = @'
<EapHostUserCredentials xmlns="http://www.microsoft.com/provisioning/EapHostUserCredentials" xmlns:eapCommon="http://www.microsoft.com/provisioning/EapCommon" xmlns:baseEap="http://www.microsoft.com/provisioning/BaseEapMethodUserCredentials"><EapMethod><eapCommon:Type>26</eapCommon:Type><eapCommon:AuthorId>0</eapCommon:AuthorId></EapMethod><Credentials xmlns:eapUser="http://www.microsoft.com/provisioning/EapUserPropertiesV1" xmlns:baseEap="http://www.microsoft.com/provisioning/BaseEapUserPropertiesV1" xmlns:MsChapV2="http://www.microsoft.com/provisioning/MsChapV2UserPropertiesV1"><baseEap:Eap><baseEap:Type>26</baseEap:Type><MsChapV2:EapType><MsChapV2:Username>sam</MsChapV2:Username><MsChapV2:Password>right-Pass1</MsChapV2:Password><MsChapV2:LogonDomain></MsChapV2:LogonDomain></MsChapV2:EapType></baseEap:Eap></Credentials></EapHostUserCredentials>
'@
$node = [IntPtr]::Zero
try {
  $document = New-Object -ComObject Msxml2.DOMDocument.6.0
  $document.async = $false
  if (!$document.loadXML($xml)) { "XML: $($document.parseError.reason)" }
  $unknown = [Runtime.InteropServices.Marshal]::GetIUnknownForObject($document.documentElement)
  $iid = [Guid]'2933BF80-7B36-11D2-B20E-00C04F983E60'
  [Runtime.InteropServices.Marshal]::QueryInterface($unknown, [ref]$iid, [ref]$node) | Out-Null
} catch { "XML: $_" }
$book = "$env:TEMP\explore.pbk"
New-Item -ItemType File -Force $book | Out-Null
$ike = 'WAN Miniport (IKEv2)'
$text = ''
foreach ($t in @(
    @('as UniVPN', 0x21000, 5, $false, $false, ''), @('custom data', 0x21000, 5, $true, $false, ''), @('saved', 0x21000, 5, $false, $true, ''),
    @('custom data, saved', 0x21000, 5, $true, $true, ''), @('identity', 0x21000, 5, $true, $false, 'identity'), @('saved, identity', 0x21000, 5, $true, $true, 'identity'),
    @('xml', 0x21000, 5, $true, $false, 'xml'), @('xml without custom data', 0x21000, 5, $false, $false, 'xml'), @('no more options, custom data', 0x20000, 0, $true, $false, ''))) {
  $text += "$($t[0]): " + [Ras]::Try($book, 'try ike', 'vpn.lab.test', 7, $ike, $t[1], $t[2], $t[3], $t[4], $t[5], $node, $false, 0, 3000, "http://10.99.0.1/") + "`n"
}
Note 'IKEv2 variants' $text
Note 'IKEv2 on the server' (Lab "docker exec univpn-lab-vpn grep -vE 'keep alive|\[(KNL|MGR|JOB|LIB|DMN)\]' /var/log/charon.log | grep -v 'EF(' | grep -v fragment | tail -n 60 | cut -c1-170")
foreach ($kind in @(@('L2TP', 3, 'vpn.lab.test', 0x10, 'http://10.99.0.1/'), @('SSTP', 5, 'sstp.lab.test', 0, 'http://10.71.2.20/'))) {
  $text = ''
  foreach ($t in @(@('used 4 s', 4000, 0), @('used 4 s, 3 s pause', 4000, 3000), @('used 12 s', 12000, 0))) {
    foreach ($try in 1..7) {
      $all = $try % 2 -eq 0
      $options = 0x20001400; $more = 5 -bor $kind[3]
      if ($all) { $options = $options -bor 0x10; $more = $more -bor 0x2000 }
      $text += "$($t[0]) all=$all`: " + [Ras]::Try($book, "try $($kind[0])", $kind[2], $kind[1], "WAN Miniport ($($kind[0]))", $options, $more, $false, $false, '', [IntPtr]::Zero, $false, $t[2], $t[1], $kind[4]) + "`n"
    }
  }
  Note "$($kind[0]) after use" $text
}
Note 'PPP on the server' (Lab "docker exec univpn-lab-vpn tail -n 400 /var/log/pppd.log | grep -vE 'Connect time|Sent |Using interface|Modem' | uniq -c | tail -n 70")
Note 'SSTP on the server' (Lab "docker exec univpn-lab-sstp sh -c 'find / -name *.log -path *server_log* 2>/dev/null | xargs tail -n 45' | cut -c1-230")
Note 'Windows log' ((Get-WinEvent -FilterHashtable @{ LogName = 'Application'; ProviderName = 'RasClient' } -MaxEvents 90 -ErrorAction SilentlyContinue | Where-Object { $_.Message -match 'fail|error' } | Sort-Object TimeCreated | ForEach-Object { $_.Message -replace '\s+', ' ' -replace 'CoId=\{.*?\}: ', '' } | Select-Object -Unique) -join "`n")
exit 0
