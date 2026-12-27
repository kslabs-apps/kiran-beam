@echo off
rem Builds kslive.dll: build.cmd <folder for the result>. Needs Visual Studio's C++ build tools.
setlocal
set "OUT=%~1"
if "%OUT%"=="" exit /b 2
if not exist "%OUT%" mkdir "%OUT%"
set "WHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
for /f "usebackq delims=" %%i in (`"%WHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VS=%%i"
if "%VS%"=="" (echo No C++ build tools found & exit /b 3)
call "%VS%\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 4
set "OBJ=%TEMP%\kslive-%RANDOM%"
mkdir "%OBJ%"
cl /nologo /LD /MT /O2 /EHsc /std:c++20 /W3 /WX /utf-8 /MP /DUNICODE /D_UNICODE /Fo"%OBJ%\\" "%~dp0KsLive.cpp" "%~dp0KsOutline.cpp" /Fe:"%OUT%\kslive.dll" ^
  /link /INCREMENTAL:NO /IMPLIB:"%OBJ%\kslive.lib" windowsapp.lib d3d11.lib dxgi.lib mfplat.lib mfuuid.lib mf.lib strmiids.lib dwmapi.lib winmm.lib user32.lib gdi32.lib version.lib ole32.lib oleaut32.lib
set "CODE=%ERRORLEVEL%"
rmdir /s /q "%OBJ%"
exit /b %CODE%
