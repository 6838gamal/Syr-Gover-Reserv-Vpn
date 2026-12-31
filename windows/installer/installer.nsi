!include "MUI2.nsh"
!include "x64.nsh"

Name "SY VPN"
OutFile "..\release-out\installer.exe"
InstallDir "$PROGRAMFILES64\SY VPN"
InstallDirRegKey HKLM "Software\SY VPN" "Install_Dir"
RequestExecutionLevel admin
Unicode true

!define MUI_ABORTWARNING
!define MUI_ICON "..\windows\runner\resources\app_icon.ico"
!define MUI_UNICON "..\windows\runner\resources\app_icon.ico"

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH

!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES

!insertmacro MUI_LANGUAGE "English"

Section "Install"
  SetOutPath "$INSTDIR"
  File /r "..\build\windows\x64\runner\Release\*"
  WriteRegStr HKLM "Software\SY VPN" "Install_Dir" "$INSTDIR"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\SY VPN" "DisplayName" "SY VPN"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\SY VPN" "UninstallString" "$INSTDIR\uninstall.exe"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\SY VPN" "Publisher" "RAHIM INTERNATIONAL GLOBAL"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\SY VPN" "DisplayVersion" "1.0.0"
  WriteUninstaller "$INSTDIR\uninstall.exe"
  CreateDirectory "$SMPROGRAMS\SY VPN"
  CreateShortcut "$SMPROGRAMS\SY VPN\SY VPN.lnk" "$INSTDIR\sy_vpn.exe"
  CreateShortcut "$SMPROGRAMS\SY VPN\Uninstall.lnk" "$INSTDIR\uninstall.exe"
  CreateShortcut "$DESKTOP\SY VPN.lnk" "$INSTDIR\sy_vpn.exe"
SectionEnd

Section "Uninstall"
  Delete "$INSTDIR\*.*"
  RMDir /r "$INSTDIR"
  Delete "$SMPROGRAMS\SY VPN\*.*"
  RMDir "$SMPROGRAMS\SY VPN"
  Delete "$DESKTOP\SY VPN.lnk"
  DeleteRegKey HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\SY VPN"
  DeleteRegKey HKLM "Software\SY VPN"
SectionEnd
