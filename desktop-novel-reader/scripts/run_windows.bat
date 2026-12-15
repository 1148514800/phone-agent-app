@echo off
setlocal
cd /d "%~dp0\.."

if not exist ".venv" (
  uv sync --python 3.12
  if errorlevel 1 exit /b 1
)

uv run novel-reader %*
endlocal
