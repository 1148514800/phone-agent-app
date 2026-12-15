@echo off
setlocal
cd /d "%~dp0\.."

uv sync --python 3.12
if errorlevel 1 exit /b 1

uv run pyinstaller --noconfirm --clean packaging\novel_reader.spec
if errorlevel 1 exit /b 1

echo Build complete: %CD%\dist\NovelReader\NovelReader.exe
endlocal
