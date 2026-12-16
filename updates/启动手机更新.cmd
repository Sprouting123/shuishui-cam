@echo off
setlocal
if defined SHUI_PYTHON (set "PY=%SHUI_PYTHON%") else (set "PY=python")
"%PY%" -I -B -X utf8 "%~dp0serve_update.py" --show-qr %*
if errorlevel 1 pause
