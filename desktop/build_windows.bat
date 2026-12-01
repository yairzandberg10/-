@echo off
REM Builds Dot.exe on Windows (requires Python 3.11+). The result: dist\Dot.exe
cd /d %~dp0\..
python -m pip install --upgrade pywebview pystray pillow pyinstaller || exit /b 1
python desktop\make_icon.py || exit /b 1
python -m PyInstaller --noconfirm --onefile --windowed --name Dot --icon desktop\dot.ico ^
  --add-data "dot\web;dot\web" --hidden-import dot.channels.telegram --hidden-import pystray._win32 ^
  desktop\dot_desktop.py || exit /b 1
echo.
echo Done: dist\Dot.exe
