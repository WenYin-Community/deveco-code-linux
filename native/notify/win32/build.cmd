@echo off
setlocal enabledelayedexpansion

rem Locate the MSVC x64 environment: vswhere first, then a known install path.
set "VCVARS="
set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
if exist "%VSWHERE%" (
  for /f "usebackq tokens=*" %%i in (`"%VSWHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -find VC\Auxiliary\Build\vcvars64.bat`) do set "VCVARS=%%i"
)
if not defined VCVARS if exist "%ProgramFiles%\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat" (
  set "VCVARS=%ProgramFiles%\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
)
if not defined VCVARS (
  echo vcvars64.bat not found; install the MSVC x64 build tools. 1>&2
  exit /b 1
)

call "%VCVARS%" >nul || exit /b 1
rem /d1trimfile cannot take a trailing backslash inside a quoted argument: the
rem \" sequence is read as an escaped quote and the path is split again. Strip it
rem from every prefix before passing it.
set "TRIM_SDK=%WindowsSdkDir%"
if "%TRIM_SDK:~-1%"=="\" set "TRIM_SDK=%TRIM_SDK:~0,-1%"
set "TRIM_TOOLS=%VCToolsInstallDir%"
if "%TRIM_TOOLS:~-1%"=="\" set "TRIM_TOOLS=%TRIM_TOOLS:~0,-1%"
set "TRIM_SRC=%~dp0"
if "%TRIM_SRC:~-1%"=="\" set "TRIM_SRC=%TRIM_SRC:~0,-1%"
echo toolset=%VCToolsVersion% sdk=%WindowsSDKVersion%
rem /Brepro removes the timestamp, /d1trimfile removes the build machine's SDK,
rem toolset and checkout paths. Two machines with the same toolchain then produce
rem the same bytes; a different toolset or SDK changes codegen and the hash, so
rem the versions echoed above are part of the reproducibility contract.
cl /nologo /std:c++20 /utf-8 /EHsc /O2 /MT /LD /Brepro ^
  "/d1trimfile:%TRIM_SDK%" "/d1trimfile:%TRIM_TOOLS%" "/d1trimfile:%TRIM_SRC%" ^
  /DUNICODE /D_UNICODE /DWIN32_LEAN_AND_MEAN /DNOMINMAX notify_shim.cpp ^
  /link ole32.lib oleaut32.lib windowsapp.lib /OUT:notify_shim.dll
if errorlevel 1 exit /b 1

rem The hosts bind these by name (JNA / bun:ffi); a missing export turns every
rem notification into a silent fallback, so fail before the artifact is copied.
rem Verify one symbol at a time: `findstr /c:a /c:b` is an OR, so a single
rem surviving export would pass a combined check (that exact regression shipped
rem once). A missing dumpbin must fail as well instead of skipping verification.
where dumpbin >nul 2>nul || (
  echo dumpbin not found; run this script from a vcvars64 shell. 1>&2
  exit /b 1
)
set "EXPORTS=%TEMP%\notify_shim_exports.txt"
dumpbin /nologo /exports notify_shim.dll > "%EXPORTS%"
if errorlevel 1 (
  del "%EXPORTS%" >nul 2>nul
  exit /b 1
)
for %%s in (Init Show ShowEx Close LastError Poll Setting ApiVersion) do (
  findstr /r /c:"[ ]DevNotify%%s$" "%EXPORTS%" >nul || (
    echo missing export DevNotify%%s in notify_shim.dll 1>&2
    del "%EXPORTS%" >nul 2>nul
    exit /b 1
  )
)
del "%EXPORTS%" >nul 2>nul

rem Both packaging pipelines ship this file from native/notify/prebuilt.
set "TARGET=..\prebuilt\win32-x64\notify_shim.dll"
if not exist "%TARGET%\.." mkdir "%TARGET%\.."
copy /y notify_shim.dll "%TARGET%" >nul || exit /b 1
echo copied to %TARGET%

rem Refresh the win32 line of prebuilt/SHA256SUMS; the darwin line is owned by
rem the macOS build and must survive. Both packaging pipelines verify this file,
rem so a stale artifact now fails the build instead of shipping.
rem certutil instead of PowerShell/Get-FileHash: vcvars' environment can break
rem module auto-loading inside this script.
set "SHIM_HASH="
for /f "usebackq skip=1 tokens=* delims=" %%h in (`certutil -hashfile notify_shim.dll SHA256`) do (
  if not defined SHIM_HASH set "SHIM_HASH=%%h"
)
if not defined SHIM_HASH (
  echo could not hash notify_shim.dll 1>&2
  exit /b 1
)
set "SHIM_HASH=%SHIM_HASH: =%"
set "SUMS=..\prebuilt\SHA256SUMS"
set "SUMS_TMP=%TEMP%\notify_shim_sums.tmp"
set "SUMS_FOUND="
break > "%SUMS_TMP%"
for /f "usebackq tokens=* delims=" %%l in ("%SUMS%") do (
  echo %%l | findstr /c:"win32-x64/notify_shim.dll" >nul
  if errorlevel 1 (
    echo %%l>>"%SUMS_TMP%"
  ) else (
    set "SUMS_FOUND=1"
    echo %SHIM_HASH%  win32-x64/notify_shim.dll>>"%SUMS_TMP%"
  )
)
if not defined SUMS_FOUND echo %SHIM_HASH%  win32-x64/notify_shim.dll>>"%SUMS_TMP%"
move /y "%SUMS_TMP%" "%SUMS%" >nul || exit /b 1
echo updated prebuilt/SHA256SUMS
exit /b 0
