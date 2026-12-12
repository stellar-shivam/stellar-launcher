@echo off
set CSC=C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe
if not exist "%CSC%" (
  echo .NET Framework 4 csc.exe not found!
  exit /b 1
)
"%CSC%" /nologo /target:winexe /optimize+ /out:"%~dp0StellarBridge.exe" /r:System.dll /r:System.Core.dll /r:System.Drawing.dll /r:System.Windows.Forms.dll "%~dp0StellarBridge.cs"
if %ERRORLEVEL% neq 0 exit /b %ERRORLEVEL%
echo Built StellarBridge.exe successfully!
