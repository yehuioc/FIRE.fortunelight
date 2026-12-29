@echo off
setlocal
cd /d "%~dp0"
set PYTHONUTF8=1
if exist ".venv\Scripts\python.exe" (
  ".venv\Scripts\python.exe" -B run.py --pair-remote --pair-window
) else (
  python -B run.py --pair-remote --pair-window
)
if errorlevel 1 pause
