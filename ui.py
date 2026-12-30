"""HenkerDPI window process.

Loads the HTML UI in a WebView2/WKWebView window and proxies every call the page
makes to the always-on core process (app.py) over the local IPC socket. When the
window closes, webview.start() returns and this process exits fully, so no webview
memory is held while HenkerDPI sits in the tray.

The window is FRAMELESS (no OS titlebar): the page draws its own min/close chrome
(bridge.js) and is dragged via a `pywebview-drag-region` strip. It opens sized to
its one page so the app fills its frame with no black surround.
"""
import os, sys, json, socket, threading, time
import webview

HERE = os.path.dirname(os.path.abspath(__file__))
UI_DIR = os.path.join(HERE, "ui")
ICON = os.path.join(HERE, "icon.ico")
IPC = ("127.0.0.1", 47654)
CHECK_TIMEOUT = 30              # an update check waits for GitHub

# Frameless window size per page (content == window). Keep in sync with
# THEME_SIZE in ui/bridge.js. The full edition has one page (mevcut), Lite has lite.
SIZES = {"mevcut": (408, 688), "lite": (380, 560)}
DEFAULT_SIZE = (408, 664)

WIN = None


def _destroy_window():
    time.sleep(0.05)
    try: WIN.destroy()
    except Exception: pass
    # If the window is still there after a moment, end this process anyway:
    # the core keeps running in the menu bar and nothing else needs this window.
    time.sleep(3)
    os._exit(0)


def _call(method, *args):
    s = socket.create_connection(IPC, timeout=CHECK_TIMEOUT if method == "check_update" else 4)
    try:
        s.sendall((json.dumps({"m": method, "a": list(args)}) + "\n").encode("utf-8"))
        line = s.makefile("rb").readline()
        resp = json.loads(line.decode("utf-8"))
        if "e" in resp:
            raise RuntimeError(resp["e"])
        return resp.get("r")
    finally:
        s.close()


class Api:
    """Exposed to the page as window.pywebview.api.*.

    Engine calls forward to the core over IPC; the win_* calls act on THIS window.
    """
    def get_state(self):          return _call("get_state")
    def toggle(self):             return _call("toggle")
    def set_mode(self, m):        return _call("set_mode", m)
    def set_dns(self, d):         return _call("set_dns", d)
    def set_dns_enabled(self, b): return _call("set_dns_enabled", b)
    def set_autostart(self, b):   return _call("set_autostart", b)
    def set_autostart_engine(self, b): return _call("set_autostart_engine", b)
    def set_theme(self, tk):      return _call("set_theme", tk)
    def set_look(self, look):     return _call("set_look", look)
    def set_method(self, m):      return _call("set_method", m)
    def measure(self):            return _call("measure")
    def set_groups(self, keys):   return _call("set_groups", keys)
    def set_own_sites(self, text): return _call("set_own_sites", text)
    def get_log(self, n=20):      return _call("get_log", n)
    def clear_log(self):          return _call("clear_log")
    def get_update(self):         return _call("get_update")
    def check_update(self):       return _call("check_update")
    def apply_update(self):       return _call("apply_update")

    def win_minimize(self):
        if WIN:
            try: WIN.minimize()
            except Exception: pass

    def win_close(self):
        # Destroying the window from inside a js_api call can deadlock on macOS
        # (the call waits for the main loop, which waits for the call). Return
        # first, destroy from another thread, and force the process out if the
        # window is still alive a moment later.
        if WIN:
            threading.Thread(target=_destroy_window, daemon=True).start()

    def win_resize(self, w, h):
        if WIN:
            try: WIN.resize(int(w), int(h))
            except Exception: pass


def _saved_theme():
    if os.path.exists(os.path.join(HERE, "lite.edition")) or \
            os.environ.get("HENKERDPI_EDITION", "").lower() == "lite":
        return "lite"
    # Earlier versions saved a theme choice (console, bento, ...); those pages are
    # gone, so the full edition always opens mevcut whatever settings.json says.
    return "mevcut"


# ------------------------------------------------------------ WebView2 guard
# Without the Edge WebView2 Runtime (debloated / LTSC / offline Windows 10, or
# .NET < 4.6.2) pywebview silently falls back to MSHTML = Internet Explorer 11.
# IE cannot parse our modern JS, so the window opens but bridge.js never runs:
# no button responds and protection is never turned on — "nothing happens".
# Detect that before creating the window and offer to install the runtime.
WV2_BOOTSTRAP = "https://go.microsoft.com/fwlink/p/?LinkId=2124703"
WV2_PAGE = "https://developer.microsoft.com/microsoft-edge/webview2/"

_MSG = {
    "tr": {
        "ask": "HenkerDPI penceresi için Microsoft Edge WebView2 Runtime gerekiyor "
               "ve bu bilgisayarda yok.\n\nŞimdi Microsoft'tan indirip kurayım mı? "
               "(yaklaşık 1-2 dakika)\n\nKoruma bundan bağımsız olarak açık ve "
               "çalışıyor; bu yalnızca pencere için gerekli.",
        "fail": "WebView2 otomatik kurulamadı.\n\nTamam'a basınca indirme sayfası "
                "açılacak; \"Evergreen Bootstrapper\"ı kurup HenkerDPI'yi yeniden açın.",
    },
    "en": {
        "ask": "The HenkerDPI window needs the Microsoft Edge WebView2 Runtime, "
               "which is missing on this PC.\n\nDownload and install it from "
               "Microsoft now? (about 1-2 minutes)\n\nProtection is already on and "
               "working either way; this is only needed for the window.",
        "fail": "WebView2 could not be installed automatically.\n\nPress OK to open "
                "the download page; install the \"Evergreen Bootstrapper\", then "
                "reopen HenkerDPI.",
    },
}


def _msg(key):
    try:
        from lang import load_lang_pref
        code = "tr" if load_lang_pref() == "tr" else "en"
    except Exception:
        code = "tr"
    return _MSG[code][key]


def _log(text):
    try:
        import config, time
        with open(os.path.join(config.STATE_DIR, "engine.log"), "a",
                  encoding="utf-8") as f:
            f.write("%s [ui] %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), text))
    except Exception:
        pass


def _webview2_ok():
    """True when pywebview will render with Edge Chromium (WebView2)."""
    if os.name != "nt":
        return True
    try:
        from webview.platforms import winforms
        return getattr(winforms, "renderer", "") == "edgechromium"
    except Exception as e:
        _log("webview init failed: %r" % (e,))
        return False


def _box(text, flags):
    import ctypes
    return ctypes.windll.user32.MessageBoxW(None, text, "HenkerDPI", flags | 0x40000)


def _install_webview2():
    """Download Microsoft's signed Evergreen bootstrapper and run it silently."""
    import subprocess, tempfile, urllib.request
    path = os.path.join(tempfile.gettempdir(), "MicrosoftEdgeWebview2Setup.exe")
    try:
        urllib.request.urlretrieve(WV2_BOOTSTRAP, path)
        # Only run it if Windows says it is validly signed by Microsoft.
        ps = ("$s=Get-AuthenticodeSignature -LiteralPath '%s';"
              "if($s.Status -eq 'Valid' -and $s.SignerCertificate.Subject -like "
              "'*O=Microsoft Corporation*'){exit 0}else{exit 1}" % path)
        chk = subprocess.run(["powershell", "-NoProfile", "-Command", ps],
                             creationflags=0x08000000, timeout=60)
        if chk.returncode != 0:
            _log("webview2 bootstrapper signature check failed")
            return False
        r = subprocess.run([path, "/silent", "/install"], timeout=600)
        _log("webview2 bootstrapper exit %s" % r.returncode)
        return r.returncode == 0
    except Exception as e:
        _log("webview2 install failed: %r" % (e,))
        return False
    finally:
        try: os.remove(path)
        except OSError: pass


def _relaunch():
    """Start a fresh window process (this one already chose IE and can't switch)."""
    import subprocess
    if getattr(sys, "frozen", False):
        import config
        args, env = [sys.executable, "--ui"], config.child_env()
    else:
        args, env = [sys.executable, os.path.abspath(__file__)], None
    subprocess.Popen(args, cwd=HERE, env=env, creationflags=0x08000000)


def _ensure_webview2():
    """Return True to go on and open the window, False to exit this process."""
    if _webview2_ok():
        return True
    _log("WebView2 runtime missing — window would fall back to IE")
    if _box(_msg("ask"), 0x04 | 0x30) != 6:          # MB_YESNO|MB_ICONWARNING, IDYES
        return False
    if _install_webview2():
        _relaunch()
        return False
    _box(_msg("fail"), 0x10)                          # MB_ICONERROR
    import webbrowser
    webbrowser.open(WV2_PAGE)
    return False


def _skip_reverse_dns():
    """Mac: keep the page server from stalling before it listens.

    http.server looks up the host name of 127.0.0.1 between bind() and listen().
    Inside the .app that query can hang in mDNS (36 s measured), and the window
    stays blank for all of it. Nothing here uses the name it returns.
    """
    if sys.platform == "darwin":
        socket.getfqdn = lambda name="": name or "localhost"


def main():
    global WIN
    _skip_reverse_dns()
    if not _ensure_webview2():
        return
    theme = _saved_theme()
    w, h = SIZES.get(theme, DEFAULT_SIZE)
    url = os.path.join(UI_DIR, theme + ".html")
    if not os.path.exists(url):
        url = os.path.join(UI_DIR, "index.html")
    WIN = webview.create_window(
        "HenkerDPI", url=url, js_api=Api(),
        width=w, height=h, min_size=(340, 520),
        resizable=False, frameless=True, easy_drag=False,
        background_color="#0a0b0d",
    )
    # returns when the window closes -> process exits, RAM freed.
    # icon= sets the taskbar icon to the wolf logo; older pywebview lacks the kwarg.
    try:
        webview.start(icon=ICON) if os.path.exists(ICON) else webview.start()
    except TypeError:
        webview.start()


if __name__ == "__main__":
    main()
