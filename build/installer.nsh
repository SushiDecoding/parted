!include "WinMessages.nsh"
!include "StrFunc.nsh"

!ifdef BUILD_UNINSTALLER
  !ifndef UnStrStr_INCLUDED
    ${UnStrStr}
  !endif
  !ifndef UnStrRep_INCLUDED
    ${UnStrRep}
  !endif
!else
  !ifndef StrStr_INCLUDED
    ${StrStr}
  !endif
!endif

!macro customInstall
  ReadRegStr $0 HKCU "Environment" "Path"
  StrCpy $1 ";$0;"
  StrCpy $2 ";$INSTDIR\cli;"
  ${StrStr} $3 "$1" "$2"
  ${If} $3 == ""
    ${If} $0 == ""
      StrCpy $0 "$INSTDIR\cli"
    ${Else}
      StrCpy $0 "$0;$INSTDIR\cli"
    ${EndIf}
    WriteRegExpandStr HKCU "Environment" "Path" "$0"
    SendMessage ${HWND_BROADCAST} ${WM_SETTINGCHANGE} 0 "STR:Environment" /TIMEOUT=5000
  ${EndIf}
!macroend

!macro customUnInstall
  ReadRegStr $0 HKCU "Environment" "Path"
  StrCpy $1 ";$0;"
  ${UnStrStr} $2 "$1" ";$INSTDIR\cli;"
  ${If} $2 != ""
    ${UnStrRep} $0 "$1" ";$INSTDIR\cli;" ";"
    ${If} $0 != ""
      StrCpy $1 $0 1
      ${If} $1 == ";"
        StrCpy $0 $0 "" 1
      ${EndIf}
      StrLen $1 $0
      ${If} $1 > 0
        IntOp $1 $1 - 1
        StrCpy $2 $0 1 $1
        ${If} $2 == ";"
          StrCpy $0 $0 -1
        ${EndIf}
      ${EndIf}
    ${EndIf}
    ${If} $0 == ""
      WriteRegExpandStr HKCU "Environment" "Path" ""
    ${Else}
      WriteRegExpandStr HKCU "Environment" "Path" "$0"
    ${EndIf}
    SendMessage ${HWND_BROADCAST} ${WM_SETTINGCHANGE} 0 "STR:Environment" /TIMEOUT=5000
  ${EndIf}
!macroend
