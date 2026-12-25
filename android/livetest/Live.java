import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/**
 * Tries real traffic on a phone or emulator where the app is switched on. It runs as the
 * shell user, whose traffic goes through the tunnel; the app's own would not.
 * tools/release_check.py builds and starts it with the lines of tools/release_sites.txt.
 */
public class Live {
    static int failed;

    static void check(String name, boolean ok, String detail) {
        if (!ok) failed++;
        System.out.printf("%-5s %-28s %s%n", ok ? "ok" : "FAIL", name, detail);
    }

    static SSLSession open(String host) throws Exception {
        try (SSLSocket s = (SSLSocket) SSLSocketFactory.getDefault().createSocket()) {
            s.connect(new InetSocketAddress(host, 443), 8000);
            s.setSoTimeout(12000);
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            p.setServerNames(Collections.singletonList(new SNIHostName(host)));
            s.setSSLParameters(p);
            s.startHandshake();
            return s.getSession();
        }
    }

    /** Three of five: some of these sites drop a connection now and then without us, too. */
    static String site(String kind, String host) {
        int good = 0, bad = 0;
        String last = "";
        while (good < 3 && bad < 3) try {
            last = open(host).getProtocol();
            good++;
        } catch (Exception e) {
            last = e.toString();
            if (kind.equals("badcert")) {
                boolean certificate = false;
                for (Throwable t = e; t != null; t = t.getCause())
                    certificate |= t instanceof java.security.cert.CertificateException || t instanceof SSLPeerUnverifiedException;
                if (certificate) return "ok\trefused: wrong certificate";
            }
            bad++;
        }
        if (kind.equals("badcert")) return "FAIL\t" + (good > 0 ? "ACCEPTED a wrong certificate" : "not tested: " + last);
        return (good == 3 ? "ok\t" : "FAIL\t") + good + " of " + (good + bad) + " " + last;
    }

    static byte[] ask(String server, int port, byte[] data) throws Exception {
        try (DatagramSocket s = new DatagramSocket()) {
            s.setSoTimeout(5000);
            s.connect(InetAddress.getByName(server), port);
            s.send(new DatagramPacket(data, data.length));
            DatagramPacket p = new DatagramPacket(new byte[2000], 2000);
            s.receive(p);
            return Arrays.copyOf(p.getData(), p.getLength());
        }
    }

    static String http(String url, int upload) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(40000);
        if (upload > 0) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(upload);
            try (OutputStream o = c.getOutputStream()) { o.write(new byte[upload]); }
        }
        int code = c.getResponseCode();
        long n = 0;
        try (InputStream in = c.getInputStream()) {
            byte[] b = new byte[65536];
            for (int k; (k = in.read(b)) > 0; ) n += k;
        }
        return code + " " + n;
    }

    public static void main(String[] sites) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(40);
        List<Future<String>> results = new ArrayList<>();
        for (String s : sites) results.add(pool.submit(() -> site(s.split(":")[0], s.split(":")[1])));
        for (int i = 0; i < sites.length; i++) {
            String[] r = results.get(i).get().split("\t");
            check(sites[i].replace(":", " "), r[0].equals("ok"), r[1]);
        }
        if (sites.length == 1) System.exit(failed == 0 ? 0 : 1);     // only asked whether it still works
        String tls = open("www.cloudflare.com").getProtocol();
        check("TLS version kept", tls.equals("TLSv1.3"), tls);

        // No resolver lives at this address, so an answer proves the question never left as plain DNS.
        byte[] query = {0, 7, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 7, 'd', 'i', 's', 'c', 'o', 'r', 'd', 3, 'c', 'o', 'm', 0, 0, 1, 0, 1};
        try { check("DNS stays encrypted", ask("192.0.2.53", 53, query)[1] == 7, "answered inside the tunnel"); }
        catch (Exception e) { check("DNS stays encrypted", false, e.toString()); }
        // A query cut short once stopped the app. Whatever happens to it, the next one needs an answer.
        for (int n = 1; n < query.length; n++) try (DatagramSocket s = new DatagramSocket()) {
            s.send(new DatagramPacket(query, n, InetAddress.getByName("192.0.2.53"), 53));
        }
        Thread.sleep(1500);
        try { check("survives broken DNS queries", ask("192.0.2.53", 53, query)[1] == 7, "still answering"); }
        catch (Exception e) { check("survives broken DNS queries", false, e.toString()); }

        byte[] stun = {0, 1, 0, 0, 0x21, 0x12, (byte) 0xa4, 0x42, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        try { check("call (STUN)", ask("stun.cloudflare.com", 3478, stun)[0] == 1, "answered"); }
        catch (Exception e) { check("call (STUN)", false, e.toString()); }
        try { ask("www.google.com", 443, new byte[48]); check("QUIC refused", false, "answered"); }
        catch (PortUnreachableException e) { check("QUIC refused", true, "at once"); }
        catch (Exception e) { check("QUIC refused", false, e.toString()); }

        String down = "https://speed.cloudflare.com/__down?bytes=";
        String[][] load = {{"download 20 MB", down + 20000000, "0", "200 20000000"}, {"upload 2 MB", "https://speed.cloudflare.com/__up", "2000000", "200"}};
        for (String[] l : load) {
            long t = System.nanoTime();
            String r;
            try { r = http(l[1], Integer.parseInt(l[2])); } catch (Exception e) { r = e.toString(); }
            check(l[0], r.startsWith(l[3]), r + " in " + (System.nanoTime() - t) / 1000000 + " ms");
        }
        List<Future<String>> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) many.add(pool.submit(() -> http(down + 300000, 0)));
        int good = 0;
        for (Future<String> f : many) try { if (f.get().equals("200 300000")) good++; } catch (ExecutionException e) { }
        check("40 at once", good == 40, good + " complete");
        System.exit(failed == 0 ? 0 : 1);
    }
}
