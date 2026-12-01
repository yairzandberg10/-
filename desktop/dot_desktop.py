"""Dot for Windows 11: a single window plus a system-tray icon.

- Runs the Dot itself (daemon + API) inside the app. Closing the window only hides it, and Dot keeps
  working in the background (tray icon).
- Native Windows 11 title bar recoloured to match the app (DWM caption color), dark or light by system setting.
- Windows notifications (toast) for everything Dot reports.
- "Start with Windows" from the tray menu (a registry Run key, no admin rights needed).
"""
from __future__ import annotations

import os
import socket
import sys
import threading
import time
import urllib.request

APP = "Dot"
PORT = int(os.environ.get("DOT_PORT", "4747"))


def port_alive(port: int) -> bool:
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/ping", timeout=1) as r:
            return r.status == 200
    except Exception:
        return False


def windows_light_theme() -> bool:
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                           r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize")
        return bool(winreg.QueryValueEx(k, "AppsUseLightTheme")[0])
    except Exception:
        return False


def style_titlebar(hwnd: int, light: bool) -> None:
    """Windows 11: title bar in the app's colours (DWMWA_CAPTION_COLOR / TEXT_COLOR / BORDER_COLOR)."""
    try:
        import ctypes
        dwm = ctypes.windll.dwmapi

        def setattr_(attr, value):
            v = ctypes.c_int(value)
            dwm.DwmSetWindowAttribute(hwnd, attr, ctypes.byref(v), ctypes.sizeof(v))

        rgb = lambda h: int(h[4:6] + h[2:4] + h[0:2], 16)  # noqa: E731  "rrggbb" -> COLORREF 0x00bbggrr
        bg, ink = ("ebe4d8", "1c1a17") if light else ("161512", "ece5d8")
        setattr_(20, 0 if light else 1)          # DWMWA_USE_IMMERSIVE_DARK_MODE
        setattr_(35, rgb(bg))                    # DWMWA_CAPTION_COLOR
        setattr_(36, rgb(ink))                   # DWMWA_TEXT_COLOR
        setattr_(34, rgb(bg))                    # DWMWA_BORDER_COLOR
        setattr_(33, 2)                          # DWMWA_WINDOW_CORNER_PREFERENCE = round
    except Exception:
        pass


RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"


def autostart(enable: bool | None = None) -> bool:
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_ALL_ACCESS)
        if enable is None:
            try:
                winreg.QueryValueEx(k, APP)
                return True
            except FileNotFoundError:
                return False
        if enable:
            winreg.SetValueEx(k, APP, 0, winreg.REG_SZ, f'"{sys.executable}" --hidden')
        else:
            try:
                winreg.DeleteValue(k, APP)
            except FileNotFoundError:
                pass
        return enable
    except Exception:
        return False


def make_icon_image(size: int = 64):
    from PIL import Image, ImageDraw
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle((0, 0, size - 1, size - 1), radius=size // 4, fill=(22, 21, 18, 255))
    r = size * 0.2
    c = size / 2
    d.ellipse((c - r, c - r, c + r, c + r), fill=(255, 90, 54, 255))
    return img


def start_backend(stop: threading.Event):
    from dot import config
    from dot.agent import Dot
    from dot.cli import run_daemon
    cfg = config.load()
    cfg.server["port"] = PORT
    dot = Dot(cfg)
    t = threading.Thread(target=run_daemon, kwargs=dict(dot=dot, serve_api=True, stop=stop, quiet=True),
                         daemon=True)
    t.start()
    for _ in range(50):
        if port_alive(PORT):
            break
        time.sleep(0.1)
    return dot


def main() -> None:
    import webview  # pywebview: uses Edge WebView2, which ships with Windows 11

    hidden = "--hidden" in sys.argv
    stop = threading.Event()
    dot = None
    if not port_alive(PORT):
        dot = start_backend(stop)

    light = windows_light_theme()
    win = webview.create_window(
        APP, f"http://127.0.0.1:{PORT}/", width=1180, height=760, min_size=(820, 560),
        background_color="#EBE4D8" if light else "#11100E", hidden=hidden, text_select=True)

    state = {"quitting": False}

    def on_shown():
        try:
            style_titlebar(int(win.native.Handle.ToInt64()), light)
        except Exception:
            pass

    def on_closing():
        if state["quitting"] or dot is None:
            return True
        win.hide()          # keep running in the background
        return False

    win.events.shown += on_shown
    win.events.closing += on_closing

    icon = None
    try:
        import pystray

        def show(_=None):
            win.show(); win.restore()

        def quit_(_=None):
            state["quitting"] = True
            stop.set()
            icon.stop()
            win.destroy()

        def toggle_auto(_item):
            autostart(not autostart())

        icon = pystray.Icon(APP, make_icon_image(), "Dot", menu=pystray.Menu(
            pystray.MenuItem("פתח את דוט", show, default=True),
            pystray.MenuItem("הפעל עם Windows", toggle_auto, checked=lambda _i: autostart()),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("יציאה", quit_),
        ))
        icon.run_detached()
    except Exception:
        pass

    # Dot notifications -> Windows toast
    if dot is not None and icon is not None:
        orig = dot.notify.send

        def send(title, body, priority=1):
            orig(title, body, priority)
            try:
                if priority >= 2 or not dot.notify.quiet():
                    icon.notify(body[:250], title[:60])
            except Exception:
                pass
        dot.notify.send = send

    webview.start(private_mode=False, storage_path=os.path.join(os.path.expanduser("~"), ".dot", "webview"))
    stop.set()


if __name__ == "__main__":
    if "--mcp-permission" in sys.argv:
        # Claude Code launches Dot.exe as an MCP server for permission requests -> approvals on the phone
        from dot.permission_mcp import serve
        serve()
        sys.exit(0)
    if sys.platform == "win32":
        try:  # sharp text on high-DPI displays
            import ctypes
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except Exception:
            pass
    socket.setdefaulttimeout(None)
    main()
