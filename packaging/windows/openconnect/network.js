// OpenConnect runs this instead of the usual vpnc-script when the VPN is up. It changes nothing: it only writes down what
// the server offered, for the part of UniVPN that started OpenConnect. That part checks every value and sets up the adapter.
// Windows runs it with JScript, which knows only very old JavaScript.
var env = WScript.CreateObject("WScript.Shell").Environment("Process");
var files = WScript.CreateObject("Scripting.FileSystemObject");
var folder = env("UNIVPN_FOLDER"), reason = env("reason");
if (!folder || reason == "pre-init") WScript.Quit(0);

var names = ["TUNIDX", "VPNGATEWAY", "INTERNAL_IP4_ADDRESS", "INTERNAL_IP4_NETMASKLEN", "INTERNAL_IP4_MTU", "INTERNAL_IP4_DNS",
  "INTERNAL_IP6_ADDRESS", "INTERNAL_IP6_NETMASK", "CISCO_DEF_DOMAIN"];
function networks(list) {
  var count = Math.min(parseInt(env(list), 10) || 0, 2000);
  for (var i = 0; i < count; i++) names.push(list + "_" + i + "_ADDR", list + "_" + i + "_MASKLEN");
}
networks("CISCO_SPLIT_INC");
networks("CISCO_IPV6_SPLIT_INC");

// Written under another name first, so that nobody reads half of it.
var file = folder + "\\" + reason;
var out = files.CreateTextFile(file + ".new", true, true);
for (var i = 0; i < names.length; i++) {
  var value = env(names[i]);
  if (value) out.WriteLine(names[i] + "=" + value.replace(/[\r\n]/g, " "));
}
out.Close();
if (files.FileExists(file)) files.DeleteFile(file);
files.MoveFile(file + ".new", file);
WScript.Quit(0);
