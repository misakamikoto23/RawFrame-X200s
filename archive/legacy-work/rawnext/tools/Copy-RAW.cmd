@echo off
setlocal
pushd "%~dp0"
where python >nul 2>nul
if errorlevel 1 (
  echo This utility requires Python 3.9 or later and Android SDK Platform-Tools.
) else (
  python -B -X utf8 rawframe.py
)
popd
pause
endlocal
