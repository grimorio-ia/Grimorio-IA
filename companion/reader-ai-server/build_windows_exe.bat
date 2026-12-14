@echo off
setlocal
cd /d "%~dp0"

set "BUILD_INFO_FILE=%~dp0companion_build_info.py"
set "RELEASE_TAG=%MIHON_AI_RELEASE_TAG%"
if defined RELEASE_TAG (
  > "%BUILD_INFO_FILE%" echo RELEASE_TAG = "%RELEASE_TAG%"
  if errorlevel 1 exit /b 1
)

set "RUNTIME_DIR=%MIHONAI_RUNTIME_DIR%"
if not defined RUNTIME_DIR set "RUNTIME_DIR=%TEMP%\mihon-realesrgan-runtime-ncnn20261020"
set "CLOUDFLARED_EXE=%TEMP%\cloudflared.exe"

if not exist "%CLOUDFLARED_EXE%" (
  echo Downloading Cloudflare Tunnel runtime
  powershell -NoProfile -Command "Invoke-WebRequest -UseBasicParsing -Uri 'https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe' -OutFile '%CLOUDFLARED_EXE%'"
  if errorlevel 1 exit /b 1
)

echo Verifying or building modern Windows runtime in %RUNTIME_DIR%
set "RUNTIME_POWERSHELL=pwsh"
where pwsh >nul 2>&1 || set "RUNTIME_POWERSHELL=powershell"
%RUNTIME_POWERSHELL% -NoProfile -ExecutionPolicy Bypass -File "%~dp0prepare_windows_runtime.ps1" -RuntimeDir "%RUNTIME_DIR%"
if errorlevel 1 exit /b 1

if not exist "%RUNTIME_DIR%\models\realesr-animevideov3-x2.bin" (
  echo Runtime models not found in %RUNTIME_DIR%
  exit /b 1
)

set "PYTHON_CMD=python"
where python >nul 2>&1 || set "PYTHON_CMD=py -3"

set "BUBBLE_MODEL_DIR=%TEMP%\grimorio-bubble-model"
if defined GRIMORIO_BUBBLE_MODEL_DIR set "BUBBLE_MODEL_DIR=%GRIMORIO_BUBBLE_MODEL_DIR%"
call %PYTHON_CMD% prepare_bubble_model.py "%BUBBLE_MODEL_DIR%"
if errorlevel 1 exit /b 1
call %PYTHON_CMD% prepare_contour_model.py companion "%BUBBLE_MODEL_DIR%\contour"
if errorlevel 1 exit /b 1

call %PYTHON_CMD% -m pip install --upgrade pip pillow pyinstaller onnxruntime-directml==1.24.4
if errorlevel 1 exit /b 1
set "BOOK_WORKER_DIR=%GRIMORIO_BOOK_WORKER_DIR%"
if not defined BOOK_WORKER_DIR set "BOOK_WORKER_DIR=%~dp0book-worker-runtime"
set BOOK_WORKER_ARG=
if exist "%BOOK_WORKER_DIR%\renderer.jar" set BOOK_WORKER_ARG=--add-data "%BOOK_WORKER_DIR%;book-worker"

call %PYTHON_CMD% -m PyInstaller ^
  --clean ^
  --onefile ^
  --name MihonAiCompanion ^
  --add-data "%RUNTIME_DIR%;runtime" ^
  --add-data "%BUBBLE_MODEL_DIR%;bubble-model" ^
  %BOOK_WORKER_ARG% ^
  --collect-binaries onnxruntime ^
  --add-binary "%CLOUDFLARED_EXE%;." ^
  reader_ai_companion.py
if errorlevel 1 exit /b 1

echo.
echo Built exe: dist\MihonAiCompanion.exe
exit /b 0
