$ErrorActionPreference = "Stop"

$python = ".venv\Scripts\python.exe"
if (-not (Test-Path $python)) {
  throw "Python venv not found. Create it first: python -m venv .venv"
}

# Avoid file lock failures during rebuild.
Get-Process | Where-Object { $_.ProcessName -eq "tts-reader-uia" } | Stop-Process -Force -ErrorAction SilentlyContinue

& $python -m pip install --only-binary=:all: pyinstaller uiautomation onnxruntime numpy
if ($LASTEXITCODE -ne 0) {
  throw "Failed to install build dependencies."
}

& $python scripts\prepare_paddle_models.py
if ($LASTEXITCODE -ne 0) {
  throw "Failed to prepare PP-OCRv5 models."
}

& $python -m PyInstaller `
  --clean `
  --noconfirm `
  tts-reader-uia.spec

if ($LASTEXITCODE -ne 0) {
  throw "PyInstaller UIA build failed."
}

Write-Output "Build completed: dist\tts-reader-uia.exe"
