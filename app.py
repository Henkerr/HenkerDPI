"""HenkerDPI core process: bypass engine + system tray + local IPC.

The window UI is a SEPARATE, on-demand process (ui.py) launched from the tray.
While HenkerDPI sits in the tray, only this process runs (engine + tray, ~35 MB);
no WebView2 is alive. Opening the window spawns ui.py; closing it exits ui.py and
frees all of its memory. ui.py reaches the engine only through the IPC below.

Open work: categories/domains methods, focusing an already-open ui.py window.
"""
import sys, os, json, socket, threading, subprocess, time, ctypes

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

if sys.platform == "darwin":
    from macos.engine import (BypassEngine, is_admin, METHODS, chosen_method,
                              choose_method)
else:
    from main import (BypassEngine, is_admin, METHODS, chosen_method,
                      choose_method)
import config
import updater
try:
    from lang import t
except Exception:
    def t(k, *a, **kw): return k

HERE = os.path.dirname(os.path.abspath(__file__))
UI_SCRIPT = os.path.join(HERE, "ui.py")
IPC_HOST, IPC_PORT = "127.0.0.1", 47654
IS_MAC = sys.platform == "darwin"


LOG_FILE = os.path.join(config.STATE_DIR, "engine.log")
LOG_MAX_BYTES = 1024 * 1024
_log_lock = threading.Lock()


def engine_log(msg):
    """Append one engine line to %LOCALAPPDATA%\\HenkerDPI\\engine.log.

    The packaged app has no console, so without this every "[!]" the engine
    prints is lost — and a user whose connection "drops sometimes" has nothing
    to send. Rotates once at LOG_MAX_BYTES (keeps one old file).

    "[BYPASS] <host>" lines are never written: on disk they would be a dated
    list of the blocked sites the user opened, in the very file they are asked
    to send for support. They are also the only per-packet lines, so leaving
    them out keeps disk writes off the packet thread.
    """
    try:
        print(msg)
    except Exception:
        pass
    if str(msg).startswith("[BYPASS]"):
        return
    line = "%s %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), msg)
    with _log_lock:
        try:
            if os.path.getsize(LOG_FILE) > LOG_MAX_BYTES:
                os.replace(LOG_FILE, LOG_FILE + ".1")
        except OSError:
            pass
        try:
            with open(LOG_FILE, "a", encoding="utf-8") as f:
                f.write(line)
        except OSError:
            pass


# If the engine thread exits without the user stopping it, bring it back instead
# of sitting "off" until the app is restarted by hand. The delay doubles while
# runs keep ending quickly (each start pins and restores DNS, so a tight loop
# would flap the resolver), and after ENGINE_MAX_QUICK_FAILS short-lived runs in
# a row the engine is left off so the window shows the real state.
ENGINE_RESTART_DELAY = 5.0
ENGINE_RESTART_MAX_DELAY = 300.0
ENGINE_HEALTHY_RUN = 60.0
ENGINE_MAX_QUICK_FAILS = 5


class Core:
    """Owns the bypass engine and the settings the UI reads/writes."""
    def __init__(self):
        self.engine = None
        self.thread = None
        self.running = False
        self.started = 0.0
        self._gen = 0                     # bumps on every start/stop; a stale run loop exits
        self._wake = threading.Event()
        self.settings = config.load_settings()
        self.own_sites = config.load_custom_domains()
        self._update_info = None          # set by the tray update watcher
        self._update_status = None        # None | "downloading" | "failed" — shown in the window banner
        self._icon = None                 # tray icon, so an IPC apply_update can stop it

    def _run(self, gen, engine, previous=None):
        if IS_MAC and previous is not None:
            # Off then straight back on: the old run may still be waiting on the
            # password prompt that restores the proxy settings. Two runs sharing
            # one journal would each undo the other, so let it finish first.
            previous.join()
        quick_fails = 0
        while self._gen == gen:
            began = time.time()
            try:
                engine.start()           # blocks until stop()
            except Exception as e:
                engine_log("[!] engine: %s" % e)
            if self._gen != gen:
                break
            if IS_MAC:
                # Each start on a Mac asks for the user's password, and the usual
                # reason for ending up here is that they pressed Cancel. Retrying
                # would put the dialog straight back in their face.
                _notify(self, "notify_fail_mac")
                break
            if time.time() - began >= ENGINE_HEALTHY_RUN:
                quick_fails = 0
            quick_fails += 1
            if quick_fails > ENGINE_MAX_QUICK_FAILS:
                engine_log("[!] Motor art arda baslayamadi — kapali birakildi")
                _notify(self, "notify_fail")
                break
            delay = min(ENGINE_RESTART_DELAY * 2 ** (quick_fails - 1),
                        ENGINE_RESTART_MAX_DELAY)
            engine_log("[!] Motor beklenmedik sekilde durdu — %.0f sn sonra "
                       "yeniden baslatiliyor" % delay)
            self._wake.wait(delay)
            self._wake.clear()
        if self._gen == gen:
            self.running = False

    def start(self):
        if self.running:
            return
        self._gen += 1
        self._wake.clear()                # a wake left by the last stop() must not cut the delay
        # Windows only: the macOS engine logs visited hosts in lines that do not
        # carry the [BYPASS] prefix engine_log filters, so it keeps printing.
        self.engine = BypassEngine(log_callback=engine_log if os.name == "nt" else None,
                                   verbose=False)
        self.running = True
        self.started = time.time()
        self.thread = threading.Thread(target=self._run,
                                       args=(self._gen, self.engine, self.thread),
                                       daemon=True)
        self.thread.start()

    def stop(self):
        self._gen += 1                    # the run loop must not bring it back
        self._wake.set()
        if self.engine and self.running:
            try:
                self.engine.stop()
            except Exception:
                pass
        self.running = False

    def toggle(self):
        self.stop() if self.running else self.start()

    def _save(self, reload=True):
        config.save_settings(self.settings)
        if reload and self.engine and self.running:
            if IS_MAC:
                # Re-publishing the PAC opens a password prompt; the window is
                # waiting on this call and must not freeze behind it.
                threading.Thread(target=self._reload, daemon=True).start()
            else:
                self._reload()

    def _reload(self):
        try:
            self.engine.reload_settings()
        except Exception:
            pass

    def _is_up(self):
        """Protection is really on, not merely asked for.

        On a Mac the two are apart for as long as the line is measured and the
        password prompt is open, and the window must not claim "on" meanwhile.
        """
        return self.running and (not IS_MAC or bool(self.engine and self.engine.running))

    def state(self):
        up = self._is_up()
        st = self.engine.stats if (self.engine and up) else {"bypassed": 0, "passed": 0}
        since = (getattr(self.engine, "started_at", 0.0) or self.started) if up else 0
        s = self.settings
        dns = s.get("doh_provider", "cloudflare")
        return {
            "running": up,
            "starting": self.running and not up,
            "platform": "mac" if IS_MAC else "win",
            "bypassed": st.get("bypassed", 0),
            "passed": st.get("passed", 0),
            "uptime": int(time.time() - since) if up else 0,
            "mode": s.get("mode", config.MODE_ALL),
            "dns": dns,
            "dns_name": config.DOH_PROVIDERS.get(dns, {}).get("name", "Cloudflare"),
            "dns_ip": config.DOH_PROVIDERS.get(dns, {}).get("ip", "1.1.1.1"),
            "dns_enabled": s.get("doh_enabled", True),
            "autostart": s.get("autostart", False),
            "autostart_engine": s.get("autostart_engine", False),
            "look": s.get("look", "dark"),
            "methods": METHODS,
            "method": chosen_method(s),    # "" means automatic
            "method_now": self.engine.method if up else "",
            "measuring": up and self.engine.measuring,
            "groups": s.get("enabled_categories", []),
            "own_sites": self.own_sites,
            "theme": "lite" if config.IS_LITE else "mevcut",   # one page per edition
            "edition": config.EDITION,
            "version": config.APP_VERSION,
        }

    def set_mode(self, m):        self.settings["mode"] = m; self._save()
    def set_dns(self, d):         self.settings["doh_provider"] = d; self._save()
    def set_dns_enabled(self, b): self.settings["doh_enabled"] = bool(b); self._save()
    def set_look(self, look):
        if look in ("dark", "light", "system"):
            self.settings["look"] = look; self._save(reload=False)
    def set_method(self, m):      choose_method(self.settings, m); self._save()
    def measure(self):
        if self._is_up():
            self.engine.remeasure()
    def set_groups(self, keys):
        self.settings["enabled_categories"] = [k for k in config.CATEGORIES if k in keys]
        self._save()
    def set_own_sites(self, text):
        self.own_sites = config.site_names(text)
        config.save_custom_domains(self.own_sites)
        self._save()
        return self.own_sites
    def set_theme(self, tk):
        return                            # one page per edition; kept so old pages' calls are harmless
    def set_autostart(self, b):
        b = bool(b)
        if not sync_autostart_task(b) and b:
            return False                  # task could not be made: leave the switch off
        self.settings["autostart"] = b; self._save(reload=False)
        return True
    def set_autostart_engine(self, b):
        self.settings["autostart_engine"] = bool(b); self._save(reload=False)

    def get_log(self, n=20):
        """What happened to each connection, newest first; repeats become a count.

        Kept in memory and gone once protection is off (see engine_log for why).
        """
        out = []
        for ts, host, act in list(self.engine.events) if self.running else ():
            if out and (out[-1]["host"], out[-1]["act"]) == (host, act):
                out[-1]["n"] += 1
            else:
                out.append({"host": host, "act": act, "n": 1})
            out[-1]["t"] = time.strftime("%H:%M:%S", time.localtime(ts))
        return out[:-int(n or 20) - 1:-1]

    def clear_log(self):
        if self.engine:
            self.engine.events.clear()


# ---------------------------------------------------------------- IPC (localhost)
def _dispatch(core, msg):
    m, a = msg.get("m"), msg.get("a", [])
    if m == "get_state":        return core.state()
    if m == "toggle":           core.toggle(); return core.state()
    if m == "start":            core.start(); return core.state()
    if m == "set_mode":         core.set_mode(*a); return None
    if m == "set_dns":          core.set_dns(*a); return None
    if m == "set_dns_enabled":  core.set_dns_enabled(*a); return None
    if m == "set_autostart":    return core.set_autostart(*a)
    if m == "set_autostart_engine": core.set_autostart_engine(*a); return None
    if m == "set_theme":        core.set_theme(*a); return None
    if m == "set_look":         core.set_look(*a); return None
    if m == "set_method":       core.set_method(*a); return None
    if m == "measure":          core.measure(); return None
    if m == "set_groups":       core.set_groups(*a); return None
    if m == "set_own_sites":    return core.set_own_sites(*a)
    if m == "get_log":          return core.get_log(*a)
    if m == "clear_log":        core.clear_log(); return None
    if m == "get_update":       return _update_dict(core)
    if m == "check_update":     return _check_update_now(core)
    if m == "apply_update":     return _start_apply(core)
    if m == "show_ui":          show_ui(); return None
    if m == "ping":             return "pong"
    raise ValueError("unknown method: %r" % m)


def _handle(conn, core):
    with conn:
        f = conn.makefile("rwb")
        for line in f:
            try:
                resp = {"r": _dispatch(core, json.loads(line.decode("utf-8")))}
            except Exception as e:
                resp = {"e": str(e)}
            try:
                f.write((json.dumps(resp) + "\n").encode("utf-8")); f.flush()
            except Exception:
                break


def ipc_server(core):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((IPC_HOST, IPC_PORT)); srv.listen(8)
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=_handle, args=(conn, core), daemon=True).start()


def _ipc_send(msg, timeout=0.6):
    """One-shot call to a running instance. Returns the reply, or None if none answers."""
    try:
        with socket.create_connection((IPC_HOST, IPC_PORT), timeout=timeout) as c:
            f = c.makefile("rwb")
            f.write((json.dumps(msg) + "\n").encode("utf-8")); f.flush()
            return json.loads(f.readline().decode("utf-8"))
    except Exception:
        return None


# ---------------------------------------------------------------- tray + UI proc
_ui_proc = None

def show_ui():
    """Open the window process, or no-op if it is already up."""
    global _ui_proc
    if _ui_proc and _ui_proc.poll() is None:
        if IS_MAC:
            from macos import menubar
            menubar.on_main(menubar.activate, _ui_proc.pid)
        return  # TODO: signal the running ui.py to focus its window (Windows)
    creationflags = 0x08000000 if os.name == "nt" else 0   # CREATE_NO_WINDOW
    # Frozen: there is no ui.py on disk to hand the interpreter — re-launch this
    # very exe with --ui so its main() runs the window instead of the core. In a
    # source checkout, run ui.py directly.
    if getattr(sys, "frozen", False):
        args = [sys.executable, "--ui"]
    else:
        args = [sys.executable, UI_SCRIPT]
    # env=child_env(): a onefile exe re-launching itself must NOT pass the
    # PyInstaller _MEI handoff vars, or the window process would share — and then
    # prematurely delete — this core's extraction folder (see config.child_env).
    _ui_proc = subprocess.Popen(args, cwd=HERE, creationflags=creationflags,
                                env=config.child_env())


def _tray_image():
    from PIL import Image
    png = os.path.join(HERE, "icon.png")
    if os.path.exists(png):
        try:
            return Image.open(png)                 # the real HenkerDPI wolf logo
        except Exception:
            pass
    from PIL import ImageDraw                        # fallback mark if the png is missing
    img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.ellipse((14, 16, 50, 52), outline=(77, 139, 255, 255), width=5)
    d.rectangle((30, 10, 34, 33), fill=(77, 139, 255, 255))
    return img


def _close_splash():
    """Close the PyInstaller start-up splash (frozen build with a splash only)."""
    try:
        import pyi_splash
        pyi_splash.close()
    except Exception:
        pass


def _notify(core, key):
    icon = getattr(core, "_icon", None)
    if icon is None:
        return
    try:
        icon.notify(t(key, core.settings.get("lang", "tr")), "HenkerDPI")
    except Exception:
        pass


def _announce(core):
    """Tell the user, once, whether protection really came up.

    "On" is said only after the packet driver actually opened (the engine first
    measures the line, which can take a while); a driver that never opens gets
    the failure note instead of a silent tray icon.
    """
    deadline = time.time() + 90
    while time.time() < deadline:
        eng = core.engine
        if eng is not None and getattr(eng, "_main_opened", False):
            _notify(core, "notify_on")
            return
        if not core.running:
            break                       # gave up; _run already sent notify_fail
        time.sleep(0.5)
    if core.running:
        _notify(core, "notify_fail")


def run_tray(core, announce=False):
    import pystray
    lang = core.settings.get("lang", "tr")

    def toggle(icon, item):
        core.toggle(); icon.update_menu()

    def quit_all(icon, item):
        core.stop()
        global _ui_proc
        if _ui_proc and _ui_proc.poll() is None:
            try: _ui_proc.terminate()
            except Exception: pass
        icon.stop()

    menu = pystray.Menu(
        pystray.MenuItem(t("tray_show", lang), lambda i, it: show_ui(), default=True),
        pystray.MenuItem(lambda it: t("tray_stop", lang) if core.running else t("tray_start", lang), toggle),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem(t("tray_quit", lang), quit_all),
    )
    icon = pystray.Icon("HenkerDPI", _tray_image(), "HenkerDPI", menu)
    _wire_updates(core, icon, lang)
    _wire_endsession(core, icon)
    if IS_MAC:
        _wire_menubar(core, icon)

    def setup(ic):
        ic.visible = True
        if IS_MAC:
            from macos import menubar
            menubar.on_main(menubar.set_crisp_icon, ic, os.path.join(HERE, "icon.png"))
        if announce:
            threading.Thread(target=_announce, args=(core,), daemon=True).start()

    icon.run(setup=setup)
    if IS_MAC and core.thread is not None:
        # Quitting restores the user's proxy settings, which can sit behind a
        # password prompt. Leaving now would abandon it half way.
        core.thread.join(QUIT_RESTORE_TIMEOUT)


# Longer than the 180 s macos/sysproxy.py gives the password prompt.
QUIT_RESTORE_TIMEOUT = 200.0


def _wire_menubar(core, icon):
    """Mac only: open the window on re-launch, keep Start/Stop in the menu true."""
    from macos import menubar
    menubar.install_reopen_handler(show_ui)

    def watch():
        shown = core.running
        while True:
            time.sleep(1.0)
            if core.running != shown:
                shown = core.running
                menubar.on_main(icon.update_menu)

    threading.Thread(target=watch, daemon=True).start()


_WM_ENDSESSION = 0x0016


def _wire_endsession(core, icon):
    """Exit promptly when Windows shuts down or logs the user off.

    A onefile build runs as a bootloader parent plus the real app. At shutdown
    the parent blocks the system ("PyInstaller Onefile Hidden Window - Needs to
    remove its temporary files") until the app exits, and an app that ignores
    WM_ENDSESSION never does, so every shutdown stalls on a "restart anyway"
    prompt. Stop the engine (restores DNS) within a short bound, then leave.
    Private pystray API: any failure leaves the old behaviour.
    """
    if os.name != "nt":
        return
    try:
        handlers = icon._message_handlers
    except Exception:
        return

    def on_endsession(wparam, lparam):
        if not wparam:          # shutdown was cancelled by another app
            return 0

        def _stop():
            try:
                core.stop()
            except Exception:
                pass

        th = threading.Thread(target=_stop, daemon=True)
        th.start()
        th.join(3.0)
        global _ui_proc
        if _ui_proc and _ui_proc.poll() is None:
            try:
                _ui_proc.terminate()
            except Exception:
                pass
        os._exit(0)

    try:
        handlers[_WM_ENDSESSION] = on_endsession
    except Exception:
        pass


# Windows delivers the tray callback with this lparam when the user CLICKS a
# notification we raised (it lands in the Action Center, so long after).
_NIN_BALLOONUSERCLICK = 0x0400 + 5


def _wire_updates(core, icon, lang):
    """Check GitHub for a newer release, notify via the tray, install on click.

    The always-on core is the one instance that most needs telling — it can sit
    autostarted in the tray for days with no window open. The updater self-limits
    to one real check a day, so the hourly poll is nearly free. A click on the
    notification swaps the exe in place and relaunches. Only meaningful for the
    packaged Windows exe; a source run or macOS bundle cannot swap itself.
    """
    core._icon = icon                     # so an IPC apply_update can stop the tray
    if config.IS_LITE or not updater.can_self_update():
        return

    def check_loop():
        while True:
            try:
                if updater.due_for_check():
                    info = updater.check_for_update()
                    if info and not updater.is_skipped(info.version):
                        core._update_info = info
                        try:
                            icon.notify(
                                t("update_notify", lang).format(version=info.version),
                                "HenkerDPI")
                        except Exception:
                            pass
            except Exception:
                pass
            time.sleep(3600)

    threading.Thread(target=check_loop, daemon=True).start()

    if os.name != "nt":
        return
    # pystray builds its win32 message map from bound methods in Icon.__init__,
    # so the map entry is what has to be wrapped to see the balloon click. This
    # is private API: any failure stays harmless (the notification still shows,
    # it just stops being clickable).
    try:
        from pystray._util import win32 as _pswin32
        handlers = icon._message_handlers
        original = handlers[_pswin32.WM_NOTIFY]
    except Exception:
        return

    def on_notify(wparam, lparam):
        # Clicking the toast OPENS THE WINDOW rather than silently installing:
        # the window shows an "update ready → Yükle" banner (bridge.js polls
        # get_update), so the update is visible and installs on the user's click
        # even when the flaky Win10/11 toast-click does not reach this handler.
        if lparam == _NIN_BALLOONUSERCLICK and getattr(core, "_update_info", None):
            show_ui()
            return
        return original(wparam, lparam)

    try:
        handlers[_pswin32.WM_NOTIFY] = on_notify
    except Exception:
        pass


def _update_dict(core):
    """The pending update (if any) as a plain dict for the window banner."""
    info = getattr(core, "_update_info", None)
    if not info:
        return None
    return {"version": info.version, "tag": info.tag,
            "notes_url": info.notes_url, "status": getattr(core, "_update_status", None)}


def _check_update_now(core):
    """Force an update check for the settings "check now" button.

    Returns a small status dict the window can show directly:
      {"status": "available", "version": X}  a newer release exists (and is now
                                              stored on the core, so the banner
                                              and apply_update pick it up too)
      {"status": "none",      "version": X}  reached GitHub, already newest
      {"status": "error"}                    could not reach GitHub at all
    check_for_update returns None for BOTH "up to date" and "error", so
    updater.last_check_failed() (set by its own mark_checked) tells them apart.
    """
    if config.IS_LITE:
        return {"status": "none", "version": config.APP_VERSION}
    try:
        info = updater.check_for_update(force=True)
    except Exception:
        info = None
    if info:
        core._update_info = info
        core._update_status = None
        return {"status": "available", "version": info.version,
                "can_apply": updater.can_self_update(),
                "notes_url": info.notes_url}
    if updater.last_check_failed():
        return {"status": "error"}
    return {"status": "none", "version": config.APP_VERSION}


def _start_apply(core):
    """Kick off the download+install in the background (called from the window)."""
    if config.IS_LITE or not getattr(core, "_update_info", None):
        return False
    if getattr(core, "_update_status", None) == "downloading":
        return True                       # already running — don't start twice
    threading.Thread(target=_apply_update, args=(core, getattr(core, "_icon", None)),
                     daemon=True).start()
    return True


def _apply_update(core, icon=None):
    """Download, verify and swap in the update, then relaunch the new exe."""
    info = getattr(core, "_update_info", None)
    if not info:
        return
    core._update_status = "downloading"
    try:
        core.stop()                       # engine down first, so DNS is restored
        path = updater.download_update(info)
        updater.apply_update(path)
    except Exception as e:
        print("[!] update failed:", e)
        core._update_status = "failed"
        return
    global _ui_proc
    if _ui_proc and _ui_proc.poll() is None:
        try:
            _ui_proc.terminate()
        except Exception:
            pass
    if icon:
        try:
            icon.stop()
        except Exception:
            pass
    updater.relaunch()


# ---------------------------------------------------------------- autostart
TASK_NAME = "HenkerDPI"
LEGACY_TASKS = ("HenkerDPI_V2",)
_CF = getattr(subprocess, "CREATE_NO_WINDOW", 0)

# Registered from XML rather than `schtasks /sc onlogon`, whose defaults break a
# tray app that must run for as long as the session: a 72-hour execution limit
# (Task Scheduler kills it on day three), no start on battery (a laptop that
# boots unplugged never starts it) and below-normal priority for the packet loop.
_TASK_XML = """<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo><Description>HenkerDPI</Description></RegistrationInfo>
  <Triggers>
    <LogonTrigger><Enabled>true</Enabled><UserId>{user}</UserId></LogonTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">
      <UserId>{user}</UserId>
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>HighestAvailable</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <IdleSettings><StopOnIdleEnd>false</StopOnIdleEnd><RestartOnIdle>false</RestartOnIdle></IdleSettings>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>false</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <Priority>4</Priority>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>{command}</Command>
      <Arguments>{arguments}</Arguments>
      <WorkingDirectory>{workdir}</WorkingDirectory>
    </Exec>
  </Actions>
</Task>
"""


def _task_action():
    """(command, arguments) the logon task runs: this exe, or pythonw + app.py."""
    if getattr(sys, "frozen", False):
        return sys.executable, "--autostart"
    exe = sys.executable
    pyw = os.path.join(os.path.dirname(exe), "pythonw.exe")
    if os.path.exists(pyw):
        exe = pyw                          # no console window flashing at logon
    return exe, '"%s" --autostart' % os.path.abspath(__file__)


def _current_user():
    """(DOMAIN\\user, SID) of the account this process runs as."""
    name = "%s\\%s" % (os.environ.get("USERDOMAIN", ""), os.environ.get("USERNAME", ""))
    sid = ""
    try:
        r = subprocess.run(["whoami", "/user", "/fo", "csv", "/nh"],
                           capture_output=True, text=True, encoding="oem",
                           errors="replace", creationflags=_CF)
        parts = [p.strip().strip('"') for p in (r.stdout or "").strip().split('","')]
        if len(parts) == 2:
            name, sid = parts[0] or name, parts[1]
    except Exception:
        pass
    return name, sid


def _task_owner(name):
    """None if the task does not exist, "" if it names no user (an any-user
    trigger from an old build), else the account names/SIDs it is bound to."""
    try:
        # Same codec as whoami in _current_user: both console tools write the
        # OEM code page, so a non-ASCII account name compares equal. The SID
        # (always ASCII) is the match that does not depend on it.
        r = subprocess.run(["schtasks", "/query", "/tn", name, "/xml"],
                           capture_output=True, text=True, encoding="oem",
                           errors="replace", creationflags=_CF)
    except Exception:
        return None
    if r.returncode != 0:
        return None
    import re
    return [u.strip().lower() for u in re.findall(r"<UserId>([^<]*)</UserId>", r.stdout or "")]


def _task_is_mine(owner, me=None):
    """The autostart choice is per user, so a task bound to another account on
    the same PC is never adopted, overwritten or deleted.

    A task that names a SID is decided on the SID alone: a bare or full account
    name can match a different account (PC\\ali vs AzureAD\\ali). Without a SID
    only the full DOMAIN\\user counts. A task naming no user at all (an any-user
    trigger from an old build) is adoptable."""
    if owner is None:
        return False
    if not owner:
        return True
    name, sid = me or _current_user()
    sids = [u for u in owner if u.startswith("s-1-")]
    if sids and sid:
        return sid.lower() in sids
    full = name.lower()
    return any(u == full for u in owner if not u.startswith("s-1-"))


def _user_task_name(me):
    """This account's own task name, used when TASK_NAME belongs to another
    account on the same PC, so every account can have autostart. The full SID,
    not just the RID: a local and a domain account can share a RID."""
    import re
    name, sid = me
    tail = sid if sid else re.sub(r"[^A-Za-z0-9_.-]", "_", name.split("\\")[-1])
    return "%s-%s" % (TASK_NAME, tail)


def _task_names(me):
    return (TASK_NAME, _user_task_name(me)) + LEGACY_TASKS


def had_autostart_task():
    """True if an older build left a logon task for this user — its choice is
    carried over."""
    if os.name != "nt":
        return False
    me = _current_user()
    return any(_task_is_mine(_task_owner(n), me) for n in _task_names(me))


def _delete_task(name):
    subprocess.run(["schtasks", "/delete", "/tn", name, "/f"],
                   capture_output=True, creationflags=_CF)


def _register_task(name, me):
    """Register the logon task `name` for this account. Returns True on success.

    This runs elevated, so the XML must not pass through a file an unelevated
    process could swap between the write and schtasks reading it (that would
    register ITS task, elevated). It is written with a random, exclusively
    created name into %SystemRoot%\\Temp: users may create files there but not
    modify or delete another principal's, and the elevated file's owner is
    Administrators. No PowerShell is involved, so no user-writable module path
    is loaded into the elevated process either.
    """
    import tempfile
    from xml.sax.saxutils import escape
    command, arguments = _task_action()
    # The SID when known: whoami's name is decoded through the OEM code page,
    # so an account name outside it (Cyrillic on a Turkish system) would come
    # back as "????" and fail to map. Task Scheduler takes a SID as UserId.
    user = me[1] or "%s\\%s" % (os.environ.get("USERDOMAIN", ""),
                                os.environ.get("USERNAME", ""))
    xml = _TASK_XML.format(user=escape(user), command=escape(command),
                           arguments=escape(arguments),
                           workdir=escape(os.path.dirname(command)))
    path = None
    try:
        # From the API, not the SystemRoot variable: the environment is not
        # the elevated process's to trust for a security-relevant folder.
        buf = ctypes.create_unicode_buffer(260)
        n = ctypes.windll.kernel32.GetSystemWindowsDirectoryW(buf, 260)
        windir = buf.value if 0 < n < 260 else r"C:\Windows"
        fd, path = tempfile.mkstemp(prefix="henkerdpi-task-", suffix=".xml",
                                    dir=os.path.join(windir, "Temp"))
        with os.fdopen(fd, "w", encoding="utf-16") as f:
            f.write(xml)
        r = subprocess.run(["schtasks", "/create", "/tn", name, "/xml", path, "/f"],
                           capture_output=True, text=True, encoding="oem",
                           errors="replace", creationflags=_CF, timeout=60)
        if r.returncode != 0:
            engine_log("[!] Acilis gorevi olusturulamadi: %s"
                       % (r.stderr or r.stdout).strip()[:300])
        return r.returncode == 0
    except Exception as e:
        engine_log("[!] Acilis gorevi olusturulamadi: %s" % e)
        return False
    finally:
        if path:
            try:
                os.remove(path)
            except OSError:
                pass


def sync_autostart_task(enabled):
    """Make this user's logon task match `enabled`. Returns True on success.

    Always rewritten when enabled, so a task left by an older build (wrong path,
    72-hour limit, battery rule) is replaced by the current one. The shared name
    TASK_NAME is used unless another account on this PC owns it, in which case
    this account gets its own name. This user's other task names (legacy ones,
    or the other of the two) are removed only after the new one is registered,
    so a failed registration never costs a working autostart.
    """
    if IS_MAC:
        from macos import autostart
        return autostart.set_enabled(enabled)
    if os.name != "nt":
        return False
    me = _current_user()
    owners = {n: _task_owner(n) for n in _task_names(me)}
    mine = [n for n, o in owners.items() if _task_is_mine(o, me)]
    if not enabled:
        for n in mine:
            _delete_task(n)
        return True
    shared = owners[TASK_NAME]
    target = TASK_NAME if (shared is None or TASK_NAME in mine) else _user_task_name(me)
    if owners.get(target) is not None and target not in mine:
        engine_log("[!] Acilis gorevi adi baska bir hesaba ait — dokunulmadi")
        return False
    if not _register_task(target, me):
        return False
    for n in mine:
        if n != target:
            _delete_task(n)
    return True


def _sync_autostart_on_launch(core):
    """Bring the logon task in line with the saved choice on every launch.

    A 3.0.x user who switched autostart on got only a saved setting and no task
    (the switch was a stub); a 2.x user has a task but no setting. Both end up
    with a correct task here. Also repoints the task if the exe was moved.
    """
    try:
        if "autostart" not in core.settings and had_autostart_task():
            core.settings["autostart"] = True
            config.save_settings(core.settings)
        sync_autostart_task(bool(core.settings.get("autostart")))
    except Exception as e:
        engine_log("[!] Acilis gorevi esitlenemedi: %s" % e)


def ensure_admin():
    if os.name != "nt" or is_admin():
        return
    params = " ".join('"%s"' % a for a in sys.argv[1:])
    # ShellExecute has no environment parameter — the elevated process inherits
    # this one's block as-is. Scrub the PyInstaller _MEI handoff vars first so the
    # elevated copy extracts its own folder instead of reusing (and, once this
    # launcher exits below, losing) ours. See config.scrub_pyi_env.
    config.scrub_pyi_env()
    ctypes.windll.shell32.ShellExecuteW(
        None, "runas", sys.executable, '"%s" %s' % (os.path.abspath(__file__), params), None, 1)
    sys.exit(0)


_lock_file = None


def _claim_instance_mac():
    """True if this is the only HenkerDPI running for this user.

    Same lock file as gui.py on purpose: the full app and Lite would otherwise
    both rewrite the system proxy settings and restore each other's.
    """
    global _lock_file
    import fcntl
    handle = open(os.path.join(config.STATE_DIR, "henkerdpi.lock"), "w")
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        handle.close()
        return False
    _lock_file = handle
    return True


def main():
    # CI runs this inside the built bundle, where there is no display or user.
    if IS_MAC and "--selftest" in sys.argv:
        from macos.selftest import run
        sys.exit(run(lite=True))

    # Frozen re-launch as the window process: the core spawns this exe with --ui
    # (there is no ui.py on disk in a onefile build). The window talks to the
    # core over IPC and needs no admin of its own, so this runs before
    # ensure_admin and never touches the single-instance mutex.
    if "--ui" in sys.argv:
        _close_splash()
        import ui
        ui.main()
        return

    ensure_admin()
    if os.name == "nt":
        ctypes.windll.kernel32.CreateMutexW(None, True, "Global\\HenkerDPI_SingleInstance")
        if ctypes.windll.kernel32.GetLastError() == 183:   # ERROR_ALREADY_EXISTS
            # Mutex is held — but only defer to a LIVE instance. A wedged one (mutex
            # held, IPC dead, e.g. after a crash) must not block a fresh start.
            if _ipc_send({"m": "ping"}) is not None:
                # Opening the app again means "I want it working": turn
                # protection on if it was off, then bring the window up.
                _ipc_send({"m": "start"}, timeout=3)
                _ipc_send({"m": "show_ui"})          # bring the running window to front
                _close_splash()
                print("HenkerDPI zaten çalışıyor — pencere açıldı."); return
            print("Önceki örnek yanıt vermiyor; devralınıyor.")

    if IS_MAC and not _claim_instance_mac():
        if _ipc_send({"m": "show_ui"}) is None:       # the full app holds the lock
            subprocess.run(["osascript", "-e", 'display alert "HenkerDPI" message "%s"'
                            % t("already_running")], capture_output=True)
        return

    try:
        from doh import restore_dns_from_journal
        restore_dns_from_journal()
    except Exception:
        pass

    updater.cleanup_old_version()      # delete the exe an earlier update left aside
    # Clear the onefile temp folders past runs left behind (see sweep_stale_mei).
    threading.Thread(target=config.sweep_stale_mei, daemon=True).start()

    core = Core()
    threading.Thread(target=ipc_server, args=(core,), daemon=True).start()
    if os.name == "nt" or IS_MAC:
        threading.Thread(target=_sync_autostart_on_launch, args=(core,),
                         daemon=True).start()

    boot = "--autostart" in sys.argv
    # Protection starts on EVERY launch, like GoodbyeDPI: it must never depend on
    # the window. A PC without WebView2 (or a window that fails for any reason)
    # used to leave the engine off with nothing clickable — users saw "nothing
    # happens" and deleted the app. The window is an extra, not a requirement.
    # Not on a Mac: starting asks for the password there, so it waits for the
    # button, or at login for the user's own "autostart_engine" choice.
    if not IS_MAC or (boot and core.settings.get("autostart_engine")):
        core.start()
    if not boot:
        show_ui()               # a launch by hand always opens the window
    _close_splash()
    run_tray(core, announce=not boot and not IS_MAC)   # blocks on the main thread


if __name__ == "__main__":
    main()
