; UniVPN-<version>-setup.exe: the .msi in a file that many people know better. It only unpacks the .msi and hands it to Windows, so both
; install the same program, and each can update what the other installed. With /S nothing is shown and nothing opens afterwards.
Unicode true
!include FileFunc.nsh
!include x64.nsh
Name "UniVPN"
OutFile "${OUT}"
Icon /here/univpn.ico
; Windows itself asks for administrator rights when the .msi needs them. This file never has them.
RequestExecutionLevel user
ManifestSupportedOS all
ManifestDPIAware true
SetCompress off ; The .msi is compressed already.
SilentInstall silent ; No windows of its own. The .msi shows the progress.
VIProductVersion "${VERSION}.0"
VIAddVersionKey ProductName "UniVPN"
VIAddVersionKey ProductVersion "${VERSION}"
VIAddVersionKey FileVersion "${VERSION}"
VIAddVersionKey FileDescription "UniVPN Setup"
VIAddVersionKey CompanyName "UniVPN"
VIAddVersionKey LegalCopyright "UniVPN. All rights reserved."

Section
  ${GetParameters} $0
  ClearErrors
  ${GetOptions} $0 "/S" $1
  ${If} ${Errors}
    StrCpy $2 "" ; With windows
  ${Else}
    StrCpy $2 " /qn /norestart"
  ${EndIf}
  StrCpy $3 "$SYSDIR\msiexec.exe"
  ${If} ${RunningX64}
    SetRegView 64
    StrCpy $3 "$WINDIR\Sysnative\msiexec.exe"
  ${EndIf}

  ; Windows would do nothing at all if exactly this version is there already. Opening UniVPN is what people expect then.
  ReadRegStr $4 HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${PRODUCT}" "DisplayVersion"
  ${If} $4 != ""
  ${AndIf} ${FileExists} "$PROGRAMFILES64\UniVPN\UniVPN.exe"
    ${If} $2 == ""
      Exec '"$WINDIR\explorer.exe" "$PROGRAMFILES64\UniVPN\UniVPN.exe"'
    ${EndIf}
    SetErrorLevel 0
    Quit
  ${EndIf}

  InitPluginsDir ; A new folder that is deleted at the end.
  SetOutPath $PLUGINSDIR
  ClearErrors
  File "/oname=UniVPN-${VERSION}.msi" "${MSI}"
  ${If} ${Errors}
    ${If} $2 == ""
      MessageBox MB_ICONSTOP "The UniVPN setup can't unpack its files. Make sure that there are 200 MB free on this computer."
    ${EndIf}
    SetErrorLevel 1
    Quit
  ${EndIf}
  SetOutPath $TEMP ; Windows starts the .msi from there, so that the new folder isn't in use when it is deleted.
  ExecWait '"$3" /i "$PLUGINSDIR\UniVPN-${VERSION}.msi"$2' $5
  SetErrorLevel $5
SectionEnd
