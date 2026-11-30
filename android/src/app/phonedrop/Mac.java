package app.phonedrop;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.HttpURLConnection;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Finding the Mac on the local network and talking to its PhoneDrop server. */
final class Mac {
    static final int DEFAULT_PORT = 8765;
    static final String SERVICE = "_phonedrop._tcp";

    /** A PhoneDrop server that answered. */
    static final class Found {
        final String base, name;
        final boolean paired;
        Found(String base, String name, boolean paired) { this.base = base; this.name = name; this.paired = paired; }
    }

    // ---------- saved pairing ----------
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("phonedrop", Context.MODE_PRIVATE); }
    static String token(Context c) { return prefs(c).getString("token", null); }
    static void forget(Context c) { prefs(c).edit().remove("token").apply(); }
    static void remember(Context c, String base) { prefs(c).edit().putString("base", base).apply(); }
    static void pairWith(Context c, String token, String name, String base) {
        prefs(c).edit().putString("token", token).putString("name", name).putString("base", base).apply();
    }

    // ---------- discovery ----------
    /**
     * Looks for the Mac three ways at once: the last address that worked, Bonjour, and a quick
     * scan of the local Wi-Fi / hotspot subnet. Blocking — call off the main thread.
     */
    static Found find(Context c, int timeoutMs) {
        final String token = token(c);
        String last = prefs(c).getString("base", null);
        if (last != null) {
            Found f = ping(last, token, 700);
            if (f != null) return f;
        }

        final AtomicReference<Found> result = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        final ExecutorService pool = Executors.newFixedThreadPool(48);

        // 1) Bonjour — the Mac announces itself as _phonedrop._tcp
        final NsdManager nsd = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
        WifiManager wifi = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = wifi != null ? wifi.createMulticastLock("phonedrop") : null;
        if (lock != null) { lock.setReferenceCounted(false); lock.acquire(); }
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo s) {
                if (!s.getServiceType().contains(SERVICE)) return;
                try {
                    nsd.resolveService(s, new NsdManager.ResolveListener() {
                        @Override public void onServiceResolved(final NsdServiceInfo si) {
                            final String base = base(si.getHost(), si.getPort());
                            pool.execute(() -> offer(base, token, result, done));
                        }
                        @Override public void onResolveFailed(NsdServiceInfo si, int err) { }
                    });
                } catch (RuntimeException ignored) { }
            }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceLost(NsdServiceInfo s) { }
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
        };
        boolean discovering = false;
        try {
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener);
            discovering = true;
        } catch (RuntimeException ignored) { }

        // 2) Subnet scan — covers hotspots and networks where Bonjour is blocked
        for (String prefix : localPrefixes()) {
            for (int i = 1; i < 255; i++) {
                final String base = "http://" + prefix + i + ":" + DEFAULT_PORT;
                pool.execute(() -> { if (result.get() == null) offer(base, token, result, done); });
            }
        }

        try { done.await(timeoutMs, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        if (discovering) { try { nsd.stopServiceDiscovery(listener); } catch (RuntimeException ignored) { } }
        if (lock != null) lock.release();
        pool.shutdownNow();

        Found f = result.get();
        if (f != null) remember(c, f.base);
        return f;
    }

    private static void offer(String base, String token, AtomicReference<Found> result, CountDownLatch done) {
        Found f = ping(base, token, 450);
        if (f != null && result.compareAndSet(null, f)) done.countDown();
    }

    private static String base(InetAddress host, int port) {
        String h = host.getHostAddress();
        if (host instanceof Inet6Address) {
            int pct = h.indexOf('%');
            if (pct >= 0) h = h.substring(0, pct);
            h = "[" + h + "]";
        }
        return "http://" + h + ":" + port;
    }

    /** "192.168.1." style prefixes of this phone's Wi-Fi / hotspot networks. */
    private static List<String> localPrefixes() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String n = ni.getName();
                if (!ni.isUp() || ni.isLoopback() || n.startsWith("rmnet") || n.startsWith("ccmni")
                        || n.startsWith("tun") || n.startsWith("dummy") || n.startsWith("v4-")) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    String p = ip.substring(0, ip.lastIndexOf('.') + 1);
                    if (!out.contains(p)) out.add(p);
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    // ---------- API ----------
    /** Checks that base is a PhoneDrop server; null if not. */
    static Found ping(String base, String token, int timeoutMs) {
        try {
            HttpURLConnection h = open(base + "/api/ping", token, timeoutMs);
            if (h.getResponseCode() != 200) return null;
            JSONObject j = new JSONObject(read(h.getInputStream()));
            if (!"phonedrop".equals(j.optString("app"))) return null;
            return new Found(base, j.optString("name", "your Mac"), j.optBoolean("paired"));
        } catch (Exception e) {
            return null;
        }
    }

    /** Trades the 6-digit code for the access key. Returns null on a wrong code. */
    static String pair(Context c, String base, String code) throws IOException {
        HttpURLConnection h = open(base + "/api/pair", null, 5000);
        h.setRequestMethod("POST");
        h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "application/json");
        try {
            writeAll(h.getOutputStream(), new JSONObject().put("code", code).toString().getBytes("UTF-8"));
            if (h.getResponseCode() != 200) return null;
            JSONObject j = new JSONObject(read(h.getInputStream()));
            String token = j.getString("token");
            pairWith(c, token, j.optString("name", "your Mac"), base);
            return token;
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
    }

    static void sendText(String base, String token, String text) throws IOException {
        HttpURLConnection h = open(base + "/api/text", token, 8000);
        h.setRequestMethod("POST");
        h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "application/json");
        try {
            writeAll(h.getOutputStream(), new JSONObject().put("text", text).toString().getBytes("UTF-8"));
        } catch (org.json.JSONException e) {
            throw new IOException(e);
        }
        if (h.getResponseCode() != 200) throw new IOException("Mac said " + h.getResponseCode());
    }

    static void sendFile(Context c, String base, String token, Uri uri) throws IOException {
        String name = "file";
        long size = -1;
        try (Cursor cur = c.getContentResolver().query(uri, null, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                int ni = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = cur.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !cur.isNull(ni)) name = cur.getString(ni);
                if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si);
            }
        } catch (RuntimeException ignored) { }
        if (name.equals("file") && uri.getLastPathSegment() != null) name = uri.getLastPathSegment();

        File temp = null;
        InputStream in;
        if (size < 0) {  // the server needs the length up front: copy to a temp file first
            temp = File.createTempFile("send", null, c.getCacheDir());
            try (InputStream src = c.getContentResolver().openInputStream(uri);
                 OutputStream dst = new FileOutputStream(temp)) {
                copy(src, dst);
            }
            size = temp.length();
            in = new FileInputStream(temp);
        } else {
            in = c.getContentResolver().openInputStream(uri);
        }
        try {
            HttpURLConnection h = open(base + "/api/upload?name=" + URLEncoder.encode(name, "UTF-8").replace("+", "%20"),
                    token, 15000);
            h.setRequestMethod("PUT");
            h.setDoOutput(true);
            h.setFixedLengthStreamingMode(size);
            h.setRequestProperty("Content-Type", "application/octet-stream");
            try (OutputStream out = h.getOutputStream()) { copy(in, out); }
            if (h.getResponseCode() != 200) throw new IOException("Mac said " + h.getResponseCode());
        } finally {
            in.close();
            if (temp != null) temp.delete();
        }
    }

    // ---------- plumbing ----------
    private static HttpURLConnection open(String url, String token, int timeoutMs) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(timeoutMs);
        h.setReadTimeout(Math.max(timeoutMs, 5000));
        if (token != null) h.setRequestProperty("X-PhoneDrop-Token", token);
        return h;
    }

    private static void writeAll(OutputStream out, byte[] data) throws IOException {
        try { out.write(data); } finally { out.close(); }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try { copy(in, b); } finally { in.close(); }
        return b.toString("UTF-8");
    }
}
