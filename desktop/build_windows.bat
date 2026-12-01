@echo off
REM Builds Dot on Windows (requires Python 3.11+). The result: dist\Dot\Dot.exe
cd /d %~dp0\..
python -m pip install --upgrade pywebview pystray pillow pyinstaller faster-whisper edge-tts || exit /b 1
python desktop\make_icon.py || exit /b 1
python -m PyInstaller --noconfirm --onedir --windowed --name Dot --icon desktop\dot.ico ^
  --paths . --add-data "dot\web;dot\web" --hidden-import dot.channels.telegram --hidden-import dot.permission_mcp ^
  --hidden-import dot.voice --hidden-import pystray._win32 --hidden-import edge_tts ^
  --collect-all faster_whisper --collect-all ctranslate2 --collect-data edge_tts ^
  desktop\dot_desktop.py || exit /b 1
echo.
echo Done: dist\Dot\Dot.exe
