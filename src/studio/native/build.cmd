@echo off
setlocal
set "INSTALL="
for /f "usebackq delims=" %%I in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "INSTALL=%%I"
if not defined INSTALL (
    echo [studio] missing Visual C++ x64 tools. Use -PwithoutLoopback to build without window and desktop capture.
    exit /b 1
)
call "%INSTALL%\VC\Auxiliary\Build\vcvars64.bat" >nul
if errorlevel 1 exit /b 1
cl /nologo /W4 /std:c++20 /utf-8 /O2 /MT /EHsc /DUNICODE /D_UNICODE /Fe:studio-capture.exe "%~dp0loopback.cpp" "%~dp0graphics.cpp" ole32.lib mmdevapi.lib windowsapp.lib d3d11.lib gdiplus.lib user32.lib
