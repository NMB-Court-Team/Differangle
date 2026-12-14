@echo off
setlocal
set "INSTALL="
for /f "usebackq delims=" %%I in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "INSTALL=%%I"
if not defined INSTALL (
    echo [studio] missing Visual C++ x64 tools. Use -PwithoutLoopback to build without system audio.
    exit /b 1
)
call "%INSTALL%\VC\Auxiliary\Build\vcvars64.bat" >nul
if errorlevel 1 exit /b 1
cl /nologo /W4 /std:c++17 /utf-8 /O2 /MT /EHsc /DUNICODE /D_UNICODE /Fe:studio-audio.exe "%~dp0loopback.cpp" ole32.lib mmdevapi.lib
