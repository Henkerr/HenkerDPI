"""Everything a Lite release (Mac, Android, iPhone) has to pass, in one command.

    .venv/bin/python tools/release_check.py             # before every release
    .venv/bin/python tools/release_check.py --offline   # no network, no devices, no builds: CI

Run it with the environment that builds Lite for the Mac. RELEASING.md lists what only a
person with a phone can check. Exit code: 0 all passed, 1 something failed, 2 nothing
failed but something could not be run. Not run is not passed.
"""
import glob
import ipaddress
import json
import os
import plistlib
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
os.chdir(ROOT)
OFFLINE = "--offline" in sys.argv
TMP = tempfile.mkdtemp(prefix="henkerdpi-check-")
SDK = os.environ.get("ANDROID_HOME") or os.path.expanduser("~/Library/Android/sdk")
APK = "android/app/build/outputs/apk/release/app-release.apk"
APP = "dist/HenkerDPI Lite.app"
PACKAGE = "com.henkerr.henkerdpi.lite"
A = "{http://schemas.android.com/apk/res/android}"

# Widening any of these is a decision about the people who install the app. Make it here,
# on purpose, not by accident somewhere else.
PERMISSIONS = {"INTERNET", "ACCESS_NETWORK_STATE", "CHANGE_NETWORK_STATE", "FOREGROUND_SERVICE",
               "FOREGROUND_SERVICE_SYSTEM_EXEMPTED", "POST_NOTIFICATIONS"}
ENTITLEMENTS = {"com.apple.developer.networking.networkextension": ["packet-tunnel-provider"]}
HOSTS = {
    "1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9", "149.112.112.112",     # DNS over HTTPS
    "cloudflare-dns.com", "dns.google", "dns.quad9.net",
    "api.github.com", "github.com",                                             # the updater
    "go.microsoft.com", "developer.microsoft.com", "schemas.microsoft.com",     # WebView2, Windows
}
# What would switch off certificate checks, open a door or run text as code.
FORBIDDEN = {
    r"CERT_NONE|check_hostname\s*=\s*False|verify\s*=\s*False|_create_unverified": "certificate checks off",
    r"TrustManager|HostnameVerifier|serverTrust|NSAllowsArbitraryLoads|usesCleartextTraffic": "own trust rules",
    r"shell\s*=\s*True|os\.system\(|\beval\(|\bexec\(|pickle\.load": "text run as code",
    r"bind\(\(\s*[\"'](0\.0\.0\.0)?[\"']": "listening beyond this device",
    r"WebContentsDebuggingEnabled\(true|debuggable\s*=\s*true": "debugging left on",
}
SECRETS = (r"-----BEGIN [A-Z ]*PRIVATE KEY|AKIA[0-9A-Z]{16}|gh[pousr]_[A-Za-z0-9]{36}|github_pat_\w{20}"
           r"|AIza[\w-]{35}|xox[baprs]-\w{10}|sk-[A-Za-z0-9_-]{24}|eyJ[\w-]{20,}\.eyJ")
# Flaws no version fixes yet, each with the reason it cannot reach us. Delete a line once a fix is out.
ACCEPTED_FLAWS = {"CVE-2026-137940": "Pillow's ImageMath; we only open our own icon"}
KEY_FILES = (".jks", ".keystore", ".p12", ".p8", ".pem", ".key", ".mobileprovision", "Local.xcconfig")


class NotRun(Exception):
    """The machine lacks what the check needs."""


def sh(*cmd, timeout=600, ok=(0,), **kw):
    r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=timeout, **kw)
    if r.returncode not in ok:
        raise AssertionError("%s: exit %d\n%s" % (os.path.basename(cmd[0]), r.returncode, r.stdout[-3000:]))
    return r.stdout


def need(path, what):
    if not path or not os.path.exists(path):
        raise NotRun(what)
    return path


def files():
    """Everything that is, or would be, committed."""
    return [f for f in sh("git", "ls-files", "-co", "--exclude-standard").splitlines() if os.path.isfile(f)]


def shipped():
    """(name, text) of the source that ends up inside an app."""
    for f in files():
        if f.endswith((".py", ".kt", ".swift", ".js", ".html", ".xml", ".plist", ".kts")) and not re.match(
                r"tools/|docs/|test_|ios/Tests/|android/(livetest|app/src/test)/|macos/selftest", f):
            with open(f, encoding="utf-8") as h:
                yield f, h.read()


# ---- read from the source

def android_manifest():
    root = ET.parse("android/app/src/main/AndroidManifest.xml").getroot()
    asked = {p.get(A + "name").rsplit(".", 1)[1] for p in root.iter("uses-permission")}
    assert asked == PERMISSIONS, "permissions changed: %s" % sorted(asked ^ PERMISSIONS)
    app = root.find("application")
    assert app.get(A + "allowBackup") == "false", "backups are on"
    parts = {c.get(A + "name"): c for tag in ("activity", "service", "receiver", "provider") for c in app.iter(tag)}
    is_open = [n for n, c in parts.items() if c.get(A + "exported") != "false"]
    assert is_open == [".MainActivity"], "other apps can reach %s" % is_open
    assert parts[".BypassService"].get(A + "permission") == "android.permission.BIND_VPN_SERVICE"
    return "%d permissions, only the main screen is reachable" % len(asked)


def iphone_rights():
    need(shutil.which("xcodegen"), "no xcodegen")
    sh("xcodegen", "-q", cwd="ios")                             # writes the files read below
    for f in ("ios/App/App.entitlements", "ios/Tunnel/Tunnel.entitlements"):
        with open(f, "rb") as h:
            assert plistlib.load(h) == ENTITLEMENTS, "%s asks for something else" % f
    for f in ("ios/App/Info.plist", "ios/Tunnel/Info.plist"):
        with open(f, "rb") as h:
            keys = plistlib.load(h)
        odd = [k for k in keys if k.endswith("UsageDescription") or k in ("NSAppTransportSecurity", "UIBackgroundModes")]
        assert not odd, "%s: %s" % (f, odd)
    return "packet tunnel only"


def risky_code():
    hits = ["%s:%d %s" % (f, text[:m.start()].count("\n") + 1, why)
            for f, text in shipped() for p, why in FORBIDDEN.items() for m in re.finditer(p, text)]
    assert not hits, "\n".join(hits)
    return "none"


def contacted_hosts():
    seen = {}
    for f, text in shipped():
        # ui/ holds made-up addresses for its preview; the window has no sockets of its own.
        bare = [] if f.startswith("ui/") else re.findall(r"[\"']((?:\d{1,3}\.){3}\d{1,3})[\"']", text)
        for host in re.findall(r"https?://([\w.-]+\.\w+)", text) + bare:
            try:
                if not ipaddress.ip_address(host).is_global:
                    continue
            except ValueError:
                if host == "schemas.android.com" or host == "www.apple.com" and f.endswith(".plist"):
                    continue                                    # names of file formats, not servers
            seen.setdefault(host, f)
    new = {h: f for h, f in seen.items() if h not in HOSTS}
    assert not new, "not on the list: %s" % new
    return ", ".join(sorted(seen))


def secrets():
    bad = [f for f in files() if f.endswith(KEY_FILES)]
    for f in files():
        with open(f, encoding="utf-8", errors="ignore") as h:
            bad += ["%s:%d" % (f, n) for n, line in enumerate(h, 1) if re.search(SECRETS, line)]
    commit = ""
    for line in sh("git", "log", "--all", "-p", "--no-color", "--format=commit %h", errors="ignore").splitlines():
        if line.startswith("commit "):
            commit = line
        elif line.startswith("+") and re.search(SECRETS, line):
            bad.append("in history, " + commit)
    assert not bad, "\n".join(bad)                              # where, never what
    return "none in the files or the history"


def versions():
    with open("config.py") as f:
        want = re.search(r'^APP_VERSION = "(.+)"', f.read(), re.M)[1]
    with open("ios/Config.xcconfig") as f:
        text = f.read()
    got = re.search(r"^MARKETING_VERSION = (.+)", text, re.M)[1]
    assert got == want, "iPhone says %s, config.py says %s" % (got, want)
    return "%s, iPhone build %s" % (want, re.search(r"^CURRENT_PROJECT_VERSION = (.+)", text, re.M)[1])


def site_groups():
    """The phones carry their own copy of the desktop's categories."""
    with open("mobile/sites.json") as f:
        have = json.load(f)
    want = json.loads(sh(sys.executable, "-c", "import config, json; print(json.dumps("
                         "{k: v['domains'] for k, v in config.CATEGORIES.items()}))"))
    assert have == want, "mobile/sites.json is not what config.py says"
    return "%d groups, %d names" % (len(have), sum(map(len, have.values())))


# ---- suites without a network

def mac_suite():
    return "%d checks" % sh(sys.executable, "app.py", "--selftest").count("  ok ")


def android_suite():
    need(SDK, "no Android SDK")
    began = time.time()
    sh("./gradlew", "--console=plain", "testDebugUnitTest", "assembleRelease", cwd="android",
       env={**os.environ, "ANDROID_HOME": SDK})
    n = 0
    for f in glob.glob("android/app/build/test-results/testDebugUnitTest/*.xml"):
        r = ET.parse(f).getroot()
        assert r.get("failures") == r.get("errors") == r.get("skipped") == "0", f
        n += int(r.get("tests"))
    assert n and os.path.getmtime(APK) <= time.time(), "no tests ran"
    return "%d tests, APK built, %d s" % (n, time.time() - began)


def iphone_suite():
    need(shutil.which("swiftc"), "no Swift")
    sh("swiftc", "-O", *glob.glob("ios/Core/*.swift"), *glob.glob("ios/Tests/*.swift"), "-o", TMP + "/core")
    return sh(TMP + "/core", "offline").strip().replace("\n", ", ")


# ---- the packages people will install

def newer_than(build, *sources):
    late = [f for f in files() if f.startswith(sources) and os.path.getmtime(f) > os.path.getmtime(build)]
    assert not late, "%s is older than %s: build it again" % (build, late[0])


def mac_package():
    dmg = (glob.glob("dist/HenkerDPI-Lite-macOS-*.dmg") or [None])[0]
    need(dmg, "no DMG in dist/")
    code = tuple(f for f in files() if f.endswith(".py") and not f.startswith(("tools/", "test_")))
    newer_than(dmg, "ui/", "HenkerDPI-Lite-macos.spec", "requirements-macos-lite.txt", *code)
    where = TMP + "/dmg"
    sh("hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint", where, dmg)
    try:
        app = where + "/HenkerDPI Lite.app"
        sh("codesign", "--verify", "--deep", "--strict", app)
        n = sh(app + "/Contents/MacOS/HenkerDPI-Lite", "--selftest").count("  ok ")
    finally:
        sh("hdiutil", "detach", where)
    return "%s: signature intact, %d checks from inside it" % (os.path.basename(dmg), n)


def android_package():
    apk = need("dist/HenkerDPI-Lite-android.apk", "no APK in dist/")
    newer_than(apk, "android/app/", "android/build.gradle.kts", "config.py")
    tools = need((sorted(glob.glob(SDK + "/build-tools/*")) or [None])[-1], "no Android build tools")
    info = sh(tools + "/aapt2", "dump", "badging", apk)
    assert "application-debuggable" not in info, "debuggable"
    asked = {p.rsplit(".", 1)[1] for p in re.findall(r"uses-permission: name='([^']+)'", info)}
    assert asked == PERMISSIONS, "permissions: %s" % sorted(asked ^ PERMISSIONS)
    signer = sh(tools + "/apksigner", "verify", "--print-certs", apk)
    assert "CN=Android Debug" not in signer, (
        "signed with this machine's debug key. Fine on your own phone; published, nobody could "
        "ever update it from another machine. Set HENKERDPI_KEYSTORE* (README) and build again.")
    return re.search(r"certificate DN: (.+)", signer)[1]


def iphone_package():
    need("ios/HenkerDPILite.xcodeproj", "no xcodegen")
    sh("xcodebuild", "-project", "ios/HenkerDPILite.xcodeproj", "-scheme", "HenkerDPILite", "-configuration",
       "Release", "-destination", "generic/platform=iOS", "-derivedDataPath", TMP + "/ios",
       "CODE_SIGNING_ALLOWED=NO", "build")
    return "builds for a real device"


# ---- with a network

def known_flaws():
    need(shutil.which("uvx"), "no uvx for pip-audit")
    where = next(p for p in sys.path if p.endswith("site-packages"))
    out = sh("uvx", "pip-audit", "--progress-spinner", "off", "--path", where,
             *["--ignore-vuln=" + flaw for flaw in ACCEPTED_FLAWS], ok=(0, 1))
    bad = sorted({" ".join(line.split()[:2]) for line in out.splitlines() if re.search(r"PYSEC-|GHSA-|CVE-", line)})
    assert not bad, "update: " + ", ".join(bad)
    assert "No known vulnerabilities" in out, out[-600:]
    return "none in the packages the Mac app carries, apart from %s" % ACCEPTED_FLAWS


def live_lines(out):
    bad = [line for line in out.splitlines() if line.startswith("FAIL")]
    n = sum(line.startswith("ok ") for line in out.splitlines())
    assert not bad and n, "\n".join(bad) or out[-2000:]
    return "%d checks" % n


def mac_live():
    return live_lines(sh(sys.executable, "tools/live_mac.py", ok=(0, 1)))


def iphone_live():
    """The engine on this Mac, the traffic of a Linux container."""
    core = need(TMP + "/core", "the iPhone core did not build")
    out = sh(core)                                              # DNS, tuner and certificates
    if "NOT TESTED" in out:
        raise NotRun(out.strip())
    try:
        sh("docker", "info", timeout=20)
    except (OSError, AssertionError, subprocess.TimeoutExpired):
        raise NotRun("Docker is not running")
    with socket.create_server(("127.0.0.1", 0)) as s:
        port = str(s.getsockname()[1])
    engine = subprocess.Popen([core, "serve", port], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        time.sleep(1)
        out = sh("docker", "run", "--rm", "--cap-add", "NET_ADMIN", "--device", "/dev/net/tun",
                 "-v", ROOT + "/ios/Tests:/t:ro", "-v", ROOT + "/tools:/tools:ro", "python:3-alpine", "sh", "-c",
                 "apk add -q curl && python3 /t/client.py " + port, ok=range(256))
        said = engine.communicate(timeout=20)[0]                # it ends when the container hangs up
        assert engine.returncode == 0, "the engine crashed\n" + said[-2000:]
        result = live_lines(out)
        reshaped, memory = map(int, re.search(r"reshaped (\d+) handshakes, peak memory (\d+) MB", said).groups())
        assert memory < 50, "%d MB: iOS ends a tunnel at 50" % memory
        if not reshaped:
            raise NotRun(result + ", but this line blocks none of the sites, so the technique was never needed")
        return "%s, %d handshakes reshaped, %d MB" % (result, reshaped, memory)
    finally:
        engine.kill()


def android_live():
    """On an emulator it installs and starts the app itself; on a phone, switch it on first."""
    adb = need(SDK + "/platform-tools/adb", "no adb")
    phones = re.findall(r"^(\S+)\tdevice$", sh(adb, "devices"), re.M)
    if len(phones) != 1:
        raise NotRun("needs exactly one phone or emulator, found %d" % len(phones))
    adb = [adb, "-s", phones[0]]

    def on(cmd, **kw):
        return sh(*adb, "shell", cmd, **kw)

    def tunnel():
        return "ni{VPN CONNECTED" in on("dumpsys connectivity")

    emulator = phones[0].startswith("emulator-")
    if emulator:
        sh(*adb, "root")
        sh(*adb, "wait-for-device")
        sh(*adb, "install", "-r", APK)
        on("appops set %s ACTIVATE_VPN allow; am start-foreground-service -n %s/.BypassService" % (PACKAGE, PACKAGE))
        time.sleep(8)
    if not tunnel():
        assert not emulator, "the tunnel did not start"
        raise NotRun("switch the app on in the phone first")
    there = on("sha256sum $(pm path %s | cut -d: -f2)" % PACKAGE).split()[0]
    assert there == sh("shasum", "-a", "256", APK).split()[0], "the phone runs another build"

    java = (os.environ["JAVA_HOME"] + "/bin/") if os.environ.get("JAVA_HOME") else ""
    tools = sorted(glob.glob(SDK + "/build-tools/*"))[-1]
    sh(java + "javac", "--release", "11", "-d", TMP + "/live", "android/livetest/Live.java")
    sh(tools + "/d8", "--lib", sorted(glob.glob(SDK + "/platforms/*/android.jar"))[-1], "--min-api", "26",
       "--output", TMP + "/live.jar", *glob.glob(TMP + "/live/*.class"))
    sh(*adb, "push", TMP + "/live.jar", "/data/local/tmp/live.jar")
    run = "CLASSPATH=/data/local/tmp/live.jar app_process / Live "
    with open("tools/release_sites.txt") as f:
        sites = [":".join(line.split()) for line in f if line.strip() and line[0] != "#"]
    try:
        before = on("pidof " + PACKAGE)
        result = live_lines(on(run + " ".join(sites), ok=(0, 1)))
        if emulator:
            for step in ("svc wifi disable", "svc wifi enable"):
                on(step + "; sleep 8")
                live_lines(on(run + sites[0], ok=(0, 1)))
            result += ", also after Wi-Fi went off and on"
        assert tunnel() and on("pidof " + PACKAGE) == before, "the app stopped during the test"
    finally:
        on("rm -f /data/local/tmp/live.jar")
    return result


STAGES = [                                     # what is in one stage runs side by side
    [("Android permissions and doors", android_manifest), ("iPhone rights", iphone_rights),
     ("risky code", risky_code), ("servers contacted", contacted_hosts), ("secrets", secrets),
     ("versions agree", versions), ("site groups agree", site_groups), ("Mac suite", mac_suite), ("Android suite", android_suite),
     ("iPhone suite", iphone_suite)],
    [("Mac package", mac_package), ("Android package", android_package), ("iPhone package", iphone_package),
     ("known flaws in packages", known_flaws)],
    [("Mac, live", mac_live), ("iPhone engine, live", iphone_live), ("Android, live", android_live)],
]


def run(item):
    name, fn = item
    try:
        return "ok", name, fn()
    except NotRun as e:
        return "NOT RUN", name, str(e)
    except Exception as e:
        return "FAIL", name, str(e) or type(e).__name__


def main():
    results = []
    try:
        for stage in STAGES[:1] if OFFLINE else STAGES:
            with ThreadPoolExecutor(len(stage)) as pool:
                for r in pool.map(run, stage):
                    results.append(r[0])
                    print("%-8s %-30s %s" % (r[0], r[1], r[2].replace("\n", "\n" + " " * 40)), flush=True)
    finally:
        shutil.rmtree(TMP, ignore_errors=True)
    failed, missing = results.count("FAIL"), results.count("NOT RUN")
    print("\n%d passed, %d failed, %d not run." % (results.count("ok"), failed, missing), end=" ")
    if OFFLINE:
        print("Offline part only: a release needs the full run.")
    elif failed or missing:
        print("Not ready to release.")
    else:
        print("Now the part by hand: RELEASING.md.")
    return 1 if failed else 2 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
