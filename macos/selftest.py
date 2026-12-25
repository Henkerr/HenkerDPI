"""Offline checks that the macOS build is wired together correctly.

Run from CI against the source tree and again against the frozen bundle. The
bundle run is the one that matters: gui.py reaches the macOS engine through a
`sys.platform` branch, which PyInstaller's static analysis cannot see, so a
missing hiddenimport produces an app that builds cleanly and dies on launch.
Nothing here touches the network or system settings, so it is safe in CI.
"""

import struct
import sys


def run(log=print, lite=False) -> int:
    failures = []

    def check(label, fn):
        try:
            fn()
            log("  ok    %s" % label)
        except Exception as e:
            log("  FAIL  %s -- %s: %s" % (label, type(e).__name__, e))
            failures.append(label)

    log("HenkerDPI macOS selftest")

    # 1. Every module the engine needs must import inside the bundle.
    def imports():
        import dnsq, tunecache, sni, config, lang            # noqa: F401
        from macos import desync, proxy, sysproxy, engine    # noqa: F401
        from macos import autotune_mac                       # noqa: F401
    check("modules import", imports)

    # 1b. Lite swaps the Tk window for a web view and a menu-bar item. app.py
    #     imports both lazily, so only this proves the bundle carries them.
    def lite_ui():
        import os
        import pystray, webview                              # noqa: F401
        from macos import autostart, menubar                 # noqa: F401
        import webview.platforms.cocoa                       # noqa: F401
        import ui
        import config
        for name in ("lite.html", "bridge.js", "logo.png"):
            if not os.path.exists(os.path.join(ui.UI_DIR, name)):
                raise AssertionError("ui/%s is not bundled" % name)
        if getattr(sys, "frozen", False) and not config.IS_LITE:
            raise AssertionError("the lite.edition marker is not bundled")
        if autostart.path_is_temporary("/Applications/HenkerDPI Lite.app/x"):
            raise AssertionError("/Applications was refused as a login item")
        for path in ("/Volumes/HenkerDPI Lite/x",
                     "/private/var/folders/a/T/AppTranslocation/B/d/x"):
            if not autostart.path_is_temporary(path):
                raise AssertionError("%s was accepted as a login item" % path)
    if lite:
        check("Lite window and menu bar", lite_ui)

    # 2. The Windows-only half must NOT be reachable, or the bundle is carrying
    #    a pydivert dependency it can never satisfy.
    def no_windivert():
        if "pydivert" in sys.modules:
            raise AssertionError("pydivert was imported on macOS")
    check("no pydivert", no_windivert)

    # 3. ClientHello parsing -- shared with the Windows build.
    def sni_parse():
        from sni import extract_sni
        host = b"gateway.discord.gg"
        ext = (struct.pack("!HH", 0, len(host) + 5) +
               struct.pack("!H", len(host) + 3) + b"\x00" +
               struct.pack("!H", len(host)) + host)
        body = (b"\x03\x03" + b"\x00" * 32 + b"\x00" +
                struct.pack("!H", 2) + b"\x13\x01" + b"\x01\x00" +
                struct.pack("!H", len(ext)) + ext)
        hs = b"\x01" + struct.pack("!I", len(body))[1:] + body
        hello = b"\x16\x03\x01" + struct.pack("!H", len(hs)) + hs
        got = extract_sni(hello)
        if got != host.decode():
            raise AssertionError("got %r" % got)
    check("SNI extraction", sni_parse)

    # 4. TLS record re-framing must preserve every byte and stay well-formed.
    def reframe():
        from macos.desync import reframe_tls_records
        raw = b"\x16\x03\x01" + struct.pack("!H", 10) + b"0123456789"
        out = reframe_tls_records(raw, 4)
        expected = (b"\x16\x03\x01\x00\x040123" +
                    b"\x16\x03\x01\x00\x06456789")
        if out != expected:
            raise AssertionError(out.hex())
        if reframe_tls_records(b"GET / HTTP/1.1\r\n\r\n", 3) is not None:
            raise AssertionError("non-TLS input must be refused")
        if reframe_tls_records(raw, 0) is not None:
            raise AssertionError("a zero-length fragment must be refused")
    check("TLS record re-framing", reframe)

    # 5. The PAC must be syntactically plausible and never route DoH to itself.
    def pac():
        import dnsq
        from config import MODE_ALL
        from macos.proxy import DesyncProxy
        resolver = dnsq.DohResolver()
        px = DesyncProxy(resolver, settings_snapshot=lambda: (MODE_ALL, set()),
                         log=lambda m: None)
        px.port = 8080
        script = px.pac_script()
        if "FindProxyForURL" not in script:
            raise AssertionError("no PAC entry point")
        if script.count("{") != script.count("}"):
            raise AssertionError("unbalanced braces in PAC")
        for server in resolver.servers:
            if 'host == "%s"' % server not in script:
                raise AssertionError("resolver %s not DIRECT" % server)
        # Every PROXY decision must carry its own escape hatch. Browsers cache
        # the PAC body and only re-fetch on a network change, so a bare PROXY
        # directive strands every request on a dead port for as long as that
        # cache lives -- the one failure mode choosing PAC was meant to rule
        # out.
        for line in script.splitlines():
            if "PROXY" in line and "; DIRECT" not in line:
                raise AssertionError("PROXY without a DIRECT fallback: %s"
                                     % line.strip())
    check("PAC generation", pac)

    # 6. The restore script must put a saved proxy back and quote odd names.
    def restore():
        from macos import sysproxy
        script = sysproxy._restore_script({
            "USB 10/100": {"auto": {"url": "", "enabled": False},
                           "secure": {"enabled": True, "server": "10.0.0.1",
                                      "port": "3128"},
                           "bypass": ["*.local"]}})
        for fragment in ("-setautoproxystate 'USB 10/100' off",
                         "-setsecurewebproxy 'USB 10/100' 10.0.0.1 3128",
                         "'*.local'"):
            if fragment not in script:
                raise AssertionError("missing %r in:\n%s" % (fragment, script))
        if sysproxy._parse_bypass("There aren't any bypass domains set.") != []:
            raise AssertionError("the empty-list sentence was stored as a domain")
        # Losing the journal must still take our PAC off. _restore_script({})
        # is empty, and run_privileged treats an empty script as success, so
        # without this path the app reports "proxy off" to a user whose Mac is
        # still pointed at a listener that has gone.
        off = sysproxy._disable_script(["Wi-Fi", "USB 10/100"])
        for fragment in ("-setautoproxystate Wi-Fi off",
                         "-setautoproxystate 'USB 10/100' off"):
            if fragment not in off:
                raise AssertionError("missing %r in:\n%s" % (fragment, off))
    check("system-proxy restore script", restore)

    # 6b. networksetup reports "no PAC URL" as the literal string "(null)".
    #     Stored verbatim it is truthy, and the restore then writes
    #     `-setautoproxyurl <svc> '(null)'` into the user's System Settings for
    #     good. Observed on a real journal before it was fixed.
    def null_pac_url():
        from macos import sysproxy
        script = sysproxy._restore_script({
            "Wi-Fi": {"auto": {"url": "(null)", "enabled": False},
                      "bypass": []}})
        if "setautoproxyurl" in script:
            raise AssertionError("(null) was written back as a URL:\n%s" % script)
        if "-setautoproxystate Wi-Fi off" not in script:
            raise AssertionError("the PAC was not switched off:\n%s" % script)
        # Our own leftover URL must never be recorded as the user's setting:
        # networksetup cannot unset a PAC URL, so one survives every clean
        # restore and would otherwise be laundered into the journal next time.
        ours = "http://127.0.0.1:8080/%s" % sysproxy.PAC_FILENAME
        if sysproxy._clean_pac_url(ours) != "":
            raise AssertionError("our own PAC URL was kept: %s" % ours)
        theirs = "http://proxy.example.com/company.pac"
        if sysproxy._clean_pac_url(theirs) != theirs:
            raise AssertionError("a real PAC URL was discarded: %s" % theirs)
        # The proxy must serve the path sysproxy filters on, or that filter
        # silently stops matching.
        from config import MODE_ALL
        import dnsq
        from macos.proxy import DesyncProxy
        px = DesyncProxy(dnsq.DohResolver(), log=lambda m: None)
        px.port = 8080
        if px.pac_url() != ours:
            raise AssertionError("pac_url %r does not match PAC_FILENAME"
                                 % px.pac_url())
    check("no (null) PAC URL is restored", null_pac_url)

    # 6c. A pre-environment-variable journal must still be readable: it is the
    #     only record of what the user's proxy settings were before us, and
    #     upgrading them into a state that cannot be undone is unacceptable.
    def legacy_journal():
        from macos import sysproxy
        legacy = {"Wi-Fi": {"auto": {"url": "", "enabled": False}}}
        services, env = sysproxy._split_journal(legacy)
        if services != legacy or env != {}:
            raise AssertionError("legacy journal misread: %r / %r" % (services, env))
        current = {"services": legacy, "env": {"HTTPS_PROXY": "http://x"}}
        services, env = sysproxy._split_journal(current)
        if services != legacy or env != {"HTTPS_PROXY": "http://x"}:
            raise AssertionError("current journal misread: %r / %r" % (services, env))
        if sysproxy._split_journal(None) != ({}, {}):
            raise AssertionError("a missing journal must read as empty")
    check("journal layouts", legacy_journal)

    # 6c2. Starting over a journal left by a killed run must keep what it says
    #      about known services and only add new ones: by then the live settings
    #      are our own, and recording those would lose the user's for good.
    def stale_journal():
        from macos import sysproxy as sp
        mine = {"auto": {"url": "http://corp/p.pac", "enabled": True}}
        store = {"services": {"Wi-Fi": mine}, "env": {"HTTP_PROXY": "http://x"}}
        written = []
        saved = {n: getattr(sp, n) for n in (
            "_read_journal", "_write_journal", "list_services", "read_state",
            "run_privileged", "apply_env")}
        try:
            sp._read_journal = lambda: store
            sp._write_journal = written.append
            sp.list_services = lambda: ["Wi-Fi", "USB"]
            sp.read_state = lambda s: {"new": s}
            sp.run_privileged = lambda *a: (True, "")
            sp.apply_env = lambda *a: None
            if not sp.SystemProxy(log=lambda m: None).apply("http://127.0.0.1:1/p"):
                raise AssertionError("apply failed")
            # Cancelling the prompt must be the end of it: no second dialog.
            prompts = []
            sp.run_privileged = lambda *a: (prompts.append(1), (False, "cancelled"))[1]
            proxy = sp.SystemProxy(log=lambda m: None)
            if proxy.apply("http://127.0.0.1:1/p") or not proxy.revert():
                raise AssertionError("a cancelled start was not left alone")
            if len(prompts) != 1:
                raise AssertionError("%d prompts for one Cancel" % len(prompts))
            del written[1:]
        finally:
            for name, value in saved.items():
                setattr(sp, name, value)
        if written != [{"services": {"Wi-Fi": mine, "USB": {"new": "USB"}},
                        "env": {"HTTP_PROXY": "http://x"}}]:
            raise AssertionError("journal became %r" % (written,))
    check("stale journal is kept", stale_journal)

    # 6d. Every variable published to the session must have a matching restore,
    #     or a run that ends leaves software pointed at a listener that is gone.
    def env_vars_symmetric():
        from macos import sysproxy
        published = set(sysproxy._ENV_PROXY_VARS) | set(sysproxy._ENV_NO_PROXY_VARS)
        if published != set(sysproxy._ENV_VARS):
            raise AssertionError("restore does not cover every published var")
        for name in ("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy"):
            if name not in sysproxy._ENV_PROXY_VARS:
                raise AssertionError("%s is not published; reqwest/curl need it"
                                     % name)
    check("environment proxy symmetry", env_vars_symmetric)

    # 7. State must land in the user's Library, never under /var/root.
    def state():
        import os
        from config import STATE_DIR
        if "/var/root" in STATE_DIR:
            raise AssertionError("state dir escaped to root: %s" % STATE_DIR)
        if sys.platform == "darwin" and "Library/Application Support" not in STATE_DIR:
            raise AssertionError("unexpected state dir: %s" % STATE_DIR)
        if not os.path.isdir(STATE_DIR):
            raise AssertionError("state dir was not created: %s" % STATE_DIR)
    check("state directory", state)

    # 8. A server that refuses the reshaped handshake -- by an alert, by closing
    #    or by a reset -- must get the app's own bytes next, and be left alone
    #    from then on. An alert once passed for an answer, and tax-office and
    #    bank sites did not open.
    def refused_handshake():
        import socket
        import ssl
        import threading
        from macos.proxy import DesyncProxy
        incoming, outgoing = ssl.MemoryBIO(), ssl.MemoryBIO()
        tls = ssl.create_default_context().wrap_bio(
            incoming, outgoing, server_hostname="bank.example")
        try:
            tls.do_handshake()
        except ssl.SSLWantReadError:
            pass
        hello = outgoing.read()
        for refusal in ("alert", "close", "reset"):
            srv = socket.create_server(("127.0.0.1", 0))
            seen = []

            def serve():
                while True:
                    try:
                        c, _ = srv.accept()
                    except OSError:
                        return
                    data = c.recv(65536)
                    seen.append(data)
                    if data == hello:
                        c.sendall(b"\x16\x03\x03\x00\x01\x02")
                    elif refusal == "alert":
                        c.sendall(b"\x15\x03\x03\x00\x02\x02\x2f")
                    elif refusal == "reset":
                        c.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER,
                                     struct.pack("ii", 1, 0))
                    c.close()

            threading.Thread(target=serve, daemon=True).start()
            resolver = type("R", (), {
                "resolve_all": lambda self, h, d=None: ["127.0.0.1"]})()
            px = DesyncProxy(resolver, scope=lambda n: True, log=lambda m: None)
            port = srv.getsockname()[1]
            for expected in (2, 1):
                del seen[:]
                up, reply = px._open_upstream(
                    "bank.example", port, hello,
                    "none" if px._on_fallback_list("bank.example") else "tlsrec")
                if up is not None:
                    up.close()
                if reply[:1] != b"\x16" or len(seen) != expected:
                    raise AssertionError("%s: reply %r after %d connections"
                                         % (refusal, reply[:7], len(seen)))
            srv.close()
    check("refused handshake is retried untouched", refused_handshake)

    # 9. The listener is an open proxy to whoever reaches it: this Mac only.
    #    Noise on it must cost that one connection, never the listener.
    def listener():
        import random
        import socket
        from config import MODE_ALL
        from macos.proxy import DesyncProxy
        resolver = type("R", (), {"resolve_all": lambda self, h, d=None: []})()
        px = DesyncProxy(resolver, settings_snapshot=lambda: (MODE_ALL, set()),
                         log=lambda m: None)
        px.start()
        try:
            if px._server.getsockname()[0] != "127.0.0.1":
                raise AssertionError("listening on %r" % (px._server.getsockname(),))
            rnd = random.Random(1)
            for start in (b"", b"\x05", b"\x05\x01\x00\x05\x01\x00\x03",
                          b"GET ", b"CONNECT :", b"POST http://"):
                for _ in range(20):
                    with socket.create_connection(("127.0.0.1", px.port), 3) as s:
                        s.sendall(start + rnd.randbytes(rnd.randrange(60)) + b"\r\n\r\n")
            with socket.create_connection(("127.0.0.1", px.port), 3) as s:
                s.sendall(b"GET /p.pac HTTP/1.1\r\n\r\n")
                if b"200 OK" not in s.recv(64):
                    raise AssertionError("no answer after noise")
        finally:
            px.stop()
    check("listener is local and survives noise", listener)

    # 9a. The live log says what happened to each connection, changing the method
    #     asks for no password, and new sites reach the browsers.
    def log_and_method():
        import config
        from macos import engine as mod
        e = mod.BypassEngine(log_callback=lambda m: None)
        px = mod.DesyncProxy(e._resolver, settings_snapshot=e._snapshot,
                             log=lambda m: None, on_event=e._on_event)
        answers = {"open.example": b"\x16\x03\x03", "dead.example": b""}
        real, load = mod.autotune_mac.desync.connect_desynced, mod.load_settings
        domains, own = mod.get_all_domains, ["a.example"]

        class Sock:
            def __init__(self, host): self.host = host
            def settimeout(self, s): pass
            def recv(self, n): return answers[self.host]
            def close(self): pass
        settings = {"mode": config.MODE_SELECTIVE}
        published = []
        try:
            mod.autotune_mac.desync.connect_desynced = lambda host, *a, **k: Sock(host)
            mod.load_settings = lambda: dict(settings)
            mod.get_all_domains = lambda s=None: list(own)
            px._open_upstream("open.example", 443, b"\x16", "tlsrec")
            px._open_upstream("open.example", 443, b"\x16", "none")
            px._open_upstream("dead.example", 443, b"\x16", "tlsrec")
            got = [(h, a) for _, h, a in e.events]
            if got != [("open.example", "bypass"), ("open.example", "pass"),
                       ("dead.example", "fail")]:
                raise AssertionError("log says %r" % (got,))
            e._proxy = px
            e._sysproxy = type("P", (), {"active": True, "apply":
                               lambda self, *a: published.append(a) or True})()
            e._settings = dict(settings)
            e._publish(px)
            mod.choose_method(settings, "disorder")
            e.reload_settings()
            if len(published) != 1 or not e._retune.is_set():
                raise AssertionError("a new method published the PAC again")
            e._apply_strategy()
            if e.method != "disorder" or e.events[-1][1:] != ("disorder", "method"):
                raise AssertionError("method is %r" % e.method)
            own.append("b.example")
            e.reload_settings()
            if len(published) != 2:
                raise AssertionError("a new site never reached the browsers")
            mod.choose_method(settings, "")
            if mod.chosen_method(settings):
                raise AssertionError("automatic did not stick")
        finally:
            mod.autotune_mac.desync.connect_desynced = real
            mod.load_settings, mod.get_all_domains = load, domains
        names = config.site_names(" https://www.Roblox.com/home?x=1, wattpad.com;\n"
                                  "roblox.com  a.b:443 localhost . ")
        if names != ["roblox.com", "wattpad.com", "a.b"]:
            raise AssertionError("names read as %r" % names)
    check("log, method and own sites", log_and_method)

    # 9b. Off means off: what was opened while on must not outlive it, and the
    #     cut must not wait for the password prompt behind the restore.
    def off_cuts():
        import socket
        import threading
        from config import MODE_ALL
        from macos.engine import BypassEngine
        from macos.proxy import DesyncProxy
        resolver = type("R", (), {"resolve_all": lambda self, h, d=None: ["127.0.0.1"]})()
        with socket.create_server(("127.0.0.1", 0)) as far:
            far.settimeout(5)
            px = DesyncProxy(resolver, settings_snapshot=lambda: (MODE_ALL, set()),
                             log=lambda m: None)
            px.start()
            app = socket.create_connection(("127.0.0.1", px.port), 5)
            app.sendall(b"CONNECT 127.0.0.1:%d HTTP/1.1\r\n\r\n" % far.getsockname()[1])
            app.recv(99)
            app.sendall(b"hello")
            site = far.accept()[0]
            site.settimeout(5)
            site.sendall(site.recv(9))
            if app.recv(9) != b"hello":
                raise AssertionError("the connection never worked")

            def ended(sock):
                try:
                    return sock.recv(9) == b""
                except ConnectionError:
                    return True
            at_prompt = []
            engine = BypassEngine(log_callback=lambda m: None)
            engine._proxy = px
            engine._sysproxy = type("S", (), {"revert": lambda self: at_prompt.append(
                (ended(app), ended(site))) or True})()
            engine._cleanup()
            if at_prompt != [(True, True)]:
                raise AssertionError("still open at the password prompt: %r" % at_prompt)
            app.close()
            site.close()
        for th in threading.enumerate():
            if getattr(th, "_target", None) == px._serve:
                th.join(3)
        if px._open:
            raise AssertionError("%d sockets left behind" % len(px._open))
    check("off cuts open connections", off_cuts)

    # 10. Text that reaches a root shell or the PAC must stay text.
    def quoting():
        import shlex
        import subprocess
        from config import MODE_ALL
        from macos import sysproxy
        from macos.proxy import DesyncProxy
        evil = 'Wi-Fi"; echo pwned; \'$(id)\' `id` \\" & "x'
        script = sysproxy._admin_applescript("printf %s " + shlex.quote(evil), 'a "b"')
        script = script.split(" with prompt ")[0]      # the same text, without root
        got = subprocess.run(["osascript", "-e", script], capture_output=True,
                             text=True, timeout=20)
        if got.stdout.rstrip("\n") != evil:
            raise AssertionError("became %r %s" % (got.stdout, got.stderr))
        px = DesyncProxy(type("R", (), {})(), log=lambda m: None,
                         settings_snapshot=lambda: (MODE_ALL + "-not", {'a") + evil("'}))
        if '"a\\") + evil(\\""' not in px.pac_script():
            raise AssertionError("a domain broke out of its string in the PAC")
    check("quoting", quoting)

    # 11. Answers and handshakes come from the network: garbage may be refused,
    #     but only in the ways the callers expect.
    def hostile_input():
        import random
        import dnsq
        import sni
        from macos import desync
        rnd = random.Random(1)
        query = dnsq.wire_query("discord.com")
        answer = (query[:6] + b"\0\1" + query[8:] +
                  b"\xc0\x0c\0\1\0\1\0\0\0\x3c\0\4\1\2\3\4")
        for _ in range(20000):
            b = bytearray(rnd.choice((query, answer, b"\x16\x03\x01\0\x40" + bytes(64))))
            for _ in range(rnd.randrange(6)):
                b[rnd.randrange(len(b))] = rnd.randrange(256)
            b = bytes(b[:rnd.randrange(len(b) + 1)])
            sni.extract_sni(b)
            desync.reframe_tls_records(b, rnd.randrange(80))
            try:
                dnsq.parse_answers(b)
            except (ValueError, IndexError, struct.error):
                pass
    check("hostile input", hostile_input)

    if failures:
        log("\nFAILED: %s" % ", ".join(failures))
        return 1
    log("\nall selftest checks passed")
    return 0


if __name__ == "__main__":
    sys.exit(run())
