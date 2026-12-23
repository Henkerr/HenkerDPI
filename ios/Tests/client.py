"""Routes a Linux container's traffic through the iOS engine running on the Mac.

    /tmp/core serve 47700 &
    docker run --rm --cap-add NET_ADMIN --device /dev/net/tun -v "$PWD/ios/Tests:/t" -v "$PWD/tools:/tools" \
        python:3-alpine sh -c 'apk add -q curl && python3 /t/client.py 47700'
"""
import fcntl, os, socket, ssl, struct, subprocess, sys, threading, time

relay = socket.create_connection(("host.docker.internal", int(sys.argv[1])))
relay.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
tun = os.open("/dev/net/tun", os.O_RDWR)
fcntl.ioctl(tun, 0x400454CA, struct.pack("16sH22x", b"tun0", 0x1001))      # TUN, no header


def sh(cmd):
    return subprocess.run(cmd, shell=True, capture_output=True, text=True).stdout.strip()


gateway = relay.getpeername()[0]
via = sh("ip route show default").split("via ")[1].split()[0]
sh("ip route add %s via %s; ip addr add 198.18.0.2/30 dev tun0; ip link set tun0 up mtu 4064;"
   "ip route replace default dev tun0" % (gateway, via))
open("/etc/resolv.conf", "w").write("nameserver 198.18.0.1\n")


def up():
    while True:
        p = os.read(tun, 65535)
        if p[0] >> 4 == 4:
            relay.sendall(struct.pack("!H", len(p)) + p)


def down():
    f = relay.makefile("rb", 1 << 20)
    while True:
        h = f.read(2)
        if len(h) < 2:
            return
        os.write(tun, f.read(struct.unpack("!H", h)[0]))


for fn in (up, down):
    threading.Thread(target=fn, daemon=True).start()

failed = 0


def check(name, cmd, want):
    global failed
    began = time.time()
    got = sh(cmd)
    ok = want(got)
    failed += not ok
    print("%-5s %-20s %5.1fs %s" % ("ok" if ok else "FAIL", name, time.time() - began, got[:90]), flush=True)


CURL = "curl -s -o /dev/null -m 25 -w '%{http_code} %{size_download} %{speed_download} %{errormsg}' "
DOWN = "https://speed.cloudflare.com/__down?bytes="
sites = [l.split() for l in open("/tools/release_sites.txt") if l.strip() and l[0] != "#"]


def site(kind, host):
    """Three of five: some of these sites drop a connection now and then without us, too."""
    global failed
    good = bad = 0
    while good < 3 and bad < 3:
        got = sh(CURL.replace("%{http_code}", "%{http_code} %{exitcode}") + "https://%s/" % host)
        if kind == "badcert" and got.split()[1] == "60":
            print("ok    %-28s refused: wrong certificate" % host, flush=True)
            return
        good, bad = (good + 1, bad) if got.split()[1] == "0" else (good, bad + 1)
    ok = good == 3 and kind != "badcert"
    failed += not ok
    print("%-5s %-28s %d of %d %s" % ("ok" if ok else "FAIL", host, good, good + bad, got[:90]), flush=True)


threads = [threading.Thread(target=site, args=s) for s in sites]
for t in threads:
    t.start()
for t in threads:
    t.join()
with ssl.create_default_context().wrap_socket(socket.create_connection(("www.cloudflare.com", 443), 9),
                                              server_hostname="www.cloudflare.com") as s:
    failed += s.version() != "TLSv1.3"
    print("%-5s %-28s %s" % ("ok" if s.version() == "TLSv1.3" else "FAIL", "TLS version kept", s.version()))
check("plain http", CURL + "http://example.com/", lambda r: r.startswith("200"))
check("download 20 MB", CURL + DOWN + "20000000", lambda r: r.startswith("200 20000000"))
check("upload 5 MB", "head -c 5000000 /dev/zero | " + CURL + "-H 'Expect:' --data-binary @- https://speed.cloudflare.com/__up",
      lambda r: r.startswith("200"))
check("40 parallel", "for i in $(seq 40); do (%s) & done; wait" % (CURL + "'%s300000'; echo" % DOWN).replace("'%{", "'%{"),
      lambda r: r.count("200 300000") == 40)
check("slow reader", "curl -s -m 25 --limit-rate 400k '%s2000000' | wc -c" % DOWN, lambda r: r == "2000000")


def stun():
    """A call's first packet still gets its answer with the decoys in front of it."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(4)
    s.sendto(bytes.fromhex("000100002112a442") + b"abcdefghijkl", (socket.gethostbyname("stun.cloudflare.com"), 3478))
    try:
        return s.recv(2000)[:2].hex()
    except OSError as e:
        return type(e).__name__


got = stun()
failed += got != "0101"
print("%-5s %-20s        %s" % ("ok" if got == "0101" else "FAIL", "call (STUN)", got))


def private_dns():
    """No resolver lives at this address, so an answer proves the question never left as plain DNS."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(5)
    q = b"\0\7\1\0\0\1\0\0\0\0\0\0\7discord\3com\0\0\1\0\1"
    for n in range(1, len(q)):                 # queries cut short: they must not stop the tunnel
        s.sendto(q[:n], ("192.0.2.53", 53))
    s.sendto(q, ("192.0.2.53", 53))
    try:
        return s.recv(2000)[:2] == q[:2]
    except OSError:
        return False


got = private_dns()
failed += not got
print("%-5s %-20s" % ("ok" if got else "FAIL", "DNS stays encrypted"))


def udp(port, payload, connect=False):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(4)
    s.connect((socket.gethostbyname("time.cloudflare.com"), port))
    s.send(payload)
    try:
        return "%d bytes" % len(s.recv(2000))
    except OSError as e:
        return type(e).__name__


for name, port, want in (("udp (NTP)", 123, "48 bytes"), ("quic refused", 443, "ConnectionRefusedError")):
    got = udp(port, b"\x1b" + bytes(47))
    failed += got != want
    print("%-5s %-20s        %s" % ("ok" if got == want else "FAIL", name, got))
sys.exit(bool(failed))
