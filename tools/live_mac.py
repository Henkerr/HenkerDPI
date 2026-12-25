"""The Mac proxy against real sites, without touching this Mac's network settings.

Part of tools/release_check.py; the list is tools/release_sites.txt.
"""
import http.client
import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)

from config import MODE_ALL                    # noqa: E402
from dnsq import DohResolver                   # noqa: E402
from macos.proxy import DesyncProxy            # noqa: E402

proxy = DesyncProxy(DohResolver(), settings_snapshot=lambda: (MODE_ALL, set()),
                    technique=lambda: "tlsrec", log=lambda m: None)
proxy.start()


def curl(url, *more):
    """curl's exit code (60: the certificate was refused) and what it reported."""
    r = subprocess.run(["curl", "-s", "-o", "/dev/null", "-m", "40", "-x",
                        "http://127.0.0.1:%d" % proxy.port, "-w",
                        "%{http_code} %{size_download} %{errormsg}", *more, url],
                       capture_output=True, text=True)
    return r.returncode, r.stdout


def site(line):
    """Three of five: some of these sites drop a connection now and then without us, too."""
    kind, host = line
    good = bad = 0
    while good < 3 and bad < 3:
        code, got = curl("https://%s/" % host)
        if kind == "badcert" and code == 60:
            return True, host, "refused: wrong certificate"
        good, bad = (good + 1, bad) if code == 0 else (good, bad + 1)
    return good == 3 and kind != "badcert", host, "%d of %d %s" % (good, good + bad, got)


def tls_version():
    c = http.client.HTTPSConnection("127.0.0.1", proxy.port, timeout=20)
    c.set_tunnel("www.cloudflare.com", 443)
    c.connect()
    return c.sock.version()


def load(name, want, *args):
    code, got = curl(*args)
    return code == 0 and got.startswith(want), name, got


with open(os.path.join(ROOT, "tools", "release_sites.txt")) as f:
    sites = [line.split() for line in f if line.strip() and line[0] != "#"]
down = "https://speed.cloudflare.com/__down?bytes="
with ThreadPoolExecutor(len(sites)) as pool:
    results = list(pool.map(site, sites))
with ThreadPoolExecutor(40) as pool:
    many = list(pool.map(lambda _: curl(down + "300000")[1][:10], range(40)))
version = tls_version()
results += [
    (version == "TLSv1.3", "TLS version kept", version),
    load("download 20 MB", "200 20000000", down + "20000000"),
    load("upload 200 KB", "200", "https://speed.cloudflare.com/__up", "--data-binary", "x" * 200000),
    (many.count("200 300000") == 40, "40 at once", "%d complete" % many.count("200 300000")),
]
for ok, name, detail in results:
    print("%-5s %-28s %s" % ("ok" if ok else "FAIL", name, detail))
proxy.stop()
sys.exit(not all(r[0] for r in results))
