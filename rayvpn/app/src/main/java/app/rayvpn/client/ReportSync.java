package app.rayvpn.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.HandlerThread;
import android.telephony.TelephonyManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;

/**
 * Crowd ranking report (see the API guide): TCP-pings every config in the background,
 * POSTs the results to the ranking service and GETs the shared "best" list back, so
 * {@link ServerSelector} can order candidates by the server rank first and the user's
 * own ping second, skipping configs that measured -1 in the last round.
 *
 * <p>Threading: one {@link HandlerThread} owns everything. A round never overlaps
 * another — the next timer is only armed after a round finishes (10 minutes plus a
 * little random jitter) and kicks arriving mid-round coalesce into a single follow-up.
 * {@link #start(Context)} is idempotent, so opening the app again never creates a
 * second scheduler. Nothing here runs on the main thread.
 *
 * <p>Only SHA-256 hashes leave the device: raw uuids, share links and server addresses
 * are never sent or logged. When the ranking host is unreachable the round keeps its
 * local results (and the previous ranking) and simply tries again next time; if the
 * tunnel is already up the same requests are retried from inside it. Configs on UDP
 * transports (hysteria / mKCP / raw) cannot be TCP-probed, so they are neither
 * reported nor filtered out.
 */
public final class ReportSync {

    static final String API =
            "https://script.google.com/macros/s/AKfycbxRoXHvFnX0ICoKZjcMp7_qc_awamh6wMHVR74dQV8-4QbmsywyL5_se89QugKpU0Ut/exec";

    private static final long INTERVAL_MS = 10L * 60 * 1000;
    private static final long JITTER_MS = 60L * 1000;
    private static final int TCP_THREADS = 32;
    private static final int TCP_TIMEOUT_MS = 3000;
    private static final int PING_CAP_MS = 60000;
    private static final int MAX_RESULTS = 500;
    private static final int MAX_HOPS = 5;
    private static final int CONNECT_MS = 10000;
    private static final int READ_MS = 15000;
    private static final int BODY_CAP = 64 * 1024;

    private static final String PREFS = "rayvpn_report";
    private static final String KEY_USER = "user";
    private static final String KEY_NET = "net";
    private static final String KEY_RANK = "rank";
    private static final String KEY_DEAD = "dead";

    private static volatile boolean started;
    private static Context app;
    private static SharedPreferences prefs;
    private static String userId = "";
    private static HandlerThread worker;
    private static Handler workerHandler;
    /** Worker-thread only: a round is running / a kick arrived during it / timer armed. */
    private static boolean inFlight;
    private static boolean pending;
    private static boolean nextArmed;
    private static volatile String net = "unknown";

    /** hash -> position in the shared "best" list; replaced atomically, never mutated. */
    private static volatile Map<String, Integer> rank = Collections.emptyMap();
    /** hashes that measured -1 in the last round; replaced atomically. */
    private static volatile Set<String> dead = Collections.emptySet();

    private ReportSync() {}

    // ── lifecycle ──────────────────────────────────────────────────────────

    /** Idempotent: the first call owns the single scheduler, later calls just no-op. */
    public static void start(Context context) {
        if (started) return;
        started = true;
        app = context.getApplicationContext();
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        userId = prefs.getString(KEY_USER, "");
        if (userId == null || userId.isEmpty()) {
            userId = newUser();
            prefs.edit().putString(KEY_USER, userId).apply();
        }
        net = prefs.getString(KEY_NET, "unknown");
        loadSnapshot();
        worker = new HandlerThread("rayvpn-report");
        worker.start();
        workerHandler = new Handler(worker.getLooper());
        registerNetworkWatch();
        workerHandler.post(kickRunnable);   // first round, off the main thread
    }

    /** Runs a round soon. Safe from any thread; kicks during a round coalesce. */
    public static void kick() {
        if (!started) return;
        workerHandler.post(kickRunnable);
    }

    private static final Runnable kickRunnable = new Runnable() {
        @Override public void run() {
            if (inFlight) {
                pending = true;
                return;
            }
            runRounds();
        }
    };

    private static final Runnable timed = new Runnable() {
        @Override public void run() {
            nextArmed = false;
            if (inFlight) {
                pending = true;
                return;
            }
            runRounds();
        }
    };

    /** Runs rounds on the worker thread until no kick is pending, then arms the timer. */
    private static void runRounds() {
        do {
            inFlight = true;
            try {
                round();
            } catch (Throwable ignored) {
            }
            inFlight = false;
        } while (takePending());
        armNext();
    }

    private static boolean takePending() {
        boolean p = pending;
        pending = false;
        return p;
    }

    private static void armNext() {
        if (nextArmed) return;
        nextArmed = true;
        long delay = INTERVAL_MS + (long) (Math.random() * JITTER_MS);
        workerHandler.postDelayed(timed, delay);
    }

    // ── one round ──────────────────────────────────────────────────────────

    /** هنگام اتصال/اتصال‌درحال‌انجام هیچ پینگی نمی‌گیریم (نه شروع، نه نشر نتیجه). */
    private static boolean busyState() {
        String s = VpnTunnelService.state;
        return VpnTunnelService.STATE_CONNECTING.equals(s)
                || VpnTunnelService.STATE_CONNECTED.equals(s);
    }

    private static void round() {
        if (busyState()) return;   // کاربر وصل است: نه جارو، نه گزارش
        ConfigStore store = new ConfigStore(app);
        store.load();
        List<Profile> profiles = store.profiles;
        if (profiles == null || profiles.isEmpty()) return;

        String currentNet;
        try {
            ConnectivityManager cm = connectivity();
            currentNet = cm == null ? net : detectNet(cm);
        } catch (Throwable t) {
            currentNet = net;
        }
        net = currentNet;
        prefs.edit().putString(KEY_NET, currentNet).apply();

        Map<String, Integer> pings = sweep(profiles);
        if (pings.isEmpty()) return;   // nothing reportable (all UDP / no credentials)
        if (busyState()) return;       // وسط جارو وصل شد؛ نتایج نیمه‌کاره را نشر نده

        publishLocal(pings);           // local results stand even if the network fails
        postResults(currentNet, pings);
        fetchRank(currentNet);
    }

    /** TCP sweep: ~32 in flight, 3 s each, sockets protected from our own tunnel. */
    private static Map<String, Integer> sweep(final List<Profile> profiles) {
        final Map<String, Integer> out = new HashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(
                Math.min(TCP_THREADS, Math.max(1, profiles.size())), new ThreadFactory() {
                    @Override public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "rayvpn-report-ping");
                        t.setDaemon(true);
                        return t;
                    }
                });
        try {
            CompletionService<int[]> done = new ExecutorCompletionService<>(pool);
            int submitted = 0;
            for (int i = 0; i < profiles.size(); i++) {
                final Profile p = profiles.get(i);
                if (isUdpTransport(p)) continue;    // no TCP probe possible: skip, keep in circuit
                final int idx = i;
                submitted++;
                done.submit(new Callable<int[]>() {
                    @Override public int[] call() {
                        return new int[]{idx, tcpPing(p)};
                    }
                });
            }
            for (int i = 0; i < submitted; i++) {
                Future<int[]> future = done.take();
                int[] r;
                try {
                    r = future.get();
                } catch (Exception e) {
                    continue;
                }
                Profile p = profiles.get(r[0]);
                String hash = p.reportHash();
                if (hash.isEmpty()) continue;        // no credential to hash: nothing to report
                Integer prev = out.get(hash);
                if (prev == null || r[1] < prev) out.put(hash, r[1]);  // duplicates: keep the best
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    private static int tcpPing(Profile p) {
        if (p.address == null || p.address.isEmpty() || p.port <= 0) return -1;
        Socket s = new Socket();
        try {
            VpnTunnelService.protectSocket(s);      // never measure through our own tunnel
            long t0 = System.nanoTime();
            s.connect(new InetSocketAddress(p.address, p.port), TCP_TIMEOUT_MS);
            long ms = (System.nanoTime() - t0) / 1000000L;
            if (ms < 1) ms = 1;
            return (int) Math.min(ms, PING_CAP_MS);
        } catch (Throwable e) {
            return -1;
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** Transports a TCP handshake cannot reach: kept out of the report entirely. */
    static boolean isUdpTransport(Profile p) {
        if (p == null) return false;
        if ("hysteria".equalsIgnoreCase(p.protocol)) return true;
        if ("raw".equalsIgnoreCase(p.protocol)) return true;
        if ("kcp".equalsIgnoreCase(p.network)) return true;
        return "hysteria".equalsIgnoreCase(p.network);
    }

    /** Swaps the local snapshot (dead set) so the selector sees this round's results. */
    private static void publishLocal(Map<String, Integer> pings) {
        try {
            JSONArray deadArr = new JSONArray();
            for (Map.Entry<String, Integer> e : pings.entrySet()) {
                if (e.getValue() < 0) deadArr.put(e.getKey());
            }
            prefs.edit().putString(KEY_DEAD, deadArr.toString()).apply();
            Set<String> set = new HashSet<>();
            for (int i = 0; i < deadArr.length(); i++) set.add(deadArr.optString(i));
            dead = set;
        } catch (Throwable ignored) {
        }
    }

    // ── talking to the ranking service ─────────────────────────────────────

    private static void postResults(String currentNet, Map<String, Integer> pings) {
        try {
            List<JSONObject> rows = new ArrayList<>(pings.size());
            for (Map.Entry<String, Integer> e : pings.entrySet()) {
                JSONObject row = new JSONObject();
                row.put("c", e.getKey());
                row.put("p", e.getValue());
                rows.add(row);
            }
            for (int off = 0; off < rows.size(); off += MAX_RESULTS) {
                JSONArray chunk = new JSONArray();
                int end = Math.min(off + MAX_RESULTS, rows.size());
                for (int i = off; i < end; i++) chunk.put(rows.get(i));
                JSONObject body = new JSONObject();
                body.put("user", userId);
                body.put("net", currentNet);
                body.put("results", chunk);
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                if (postOnce(data)) continue;
                String[] socks = VpnTunnelService.tunnelSocks();
                if (socks == null || !postThroughTunnel(socks, data)) return;  // keep local, retry next round
            }
        } catch (Throwable ignored) {
        }
    }

    private static void fetchRank(String currentNet) {
        try {
            String url = API + "?net=" + URLEncoder.encode(currentNet, "UTF-8");
            String text = http("GET", url, null, null);
            if (text == null || text.isEmpty()) {
                String[] socks = VpnTunnelService.tunnelSocks();
                if (socks != null) text = getThroughTunnel(socks, url);
            }
            if (text == null || text.isEmpty()) return;   // keep the previous ranking
            JSONObject o = new JSONObject(text);
            if (!o.optBoolean("ok")) return;
            JSONArray best = o.optJSONArray("best");
            if (best == null) return;
            Map<String, Integer> map = new LinkedHashMap<>();
            for (int i = 0; i < best.length() && i < 50; i++) {
                String h = best.optString(i);
                if (h != null && h.length() == 64) map.put(h.toLowerCase(Locale.US), map.size());
            }
            JSONArray order = new JSONArray();
            for (String h : map.keySet()) order.put(h);
            prefs.edit().putString(KEY_RANK, order.toString()).apply();
            rank = map;
        } catch (Throwable ignored) {
        }
    }

    private static boolean postOnce(byte[] data) {
        return isOk(http("POST", API, data, "application/json; charset=utf-8"));
    }

    private static boolean postThroughTunnel(String[] socks, byte[] data) {
        try {
            return isOk(socksHttp("POST", socks, API, data, "application/json; charset=utf-8"));
        } catch (Throwable e) {
            return false;
        }
    }

    private static String getThroughTunnel(String[] socks, String url) {
        try {
            return socksHttp("GET", socks, url, null, null);
        } catch (Throwable e) {
            return null;
        }
    }

    private static boolean isOk(String text) {
        if (text == null || text.isEmpty()) return false;
        try {
            return new JSONObject(text).optBoolean("ok");
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * One request with manual redirects: 301/302/303 continue as GET without the body,
     * 307/308 keep method and body (the same rules OkHttp follows by default, which is
     * what the Apps Script endpoint expects). Returns the body, or null on any failure.
     */
    private static String http(String method, String url, byte[] body, String contentType) {
        try {
            for (int hop = 0; hop <= MAX_HOPS; hop++) {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_MS);
                conn.setReadTimeout(READ_MS);
                conn.setRequestMethod(method);
                conn.setRequestProperty("User-Agent", "RayVPN");
                conn.setRequestProperty("Accept", "application/json, */*");
                if (body != null && "POST".equals(method)) {
                    conn.setDoOutput(true);
                    if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
                    conn.setFixedLengthStreamingMode(body.length);
                    OutputStream out = conn.getOutputStream();
                    out.write(body);
                    out.close();
                }
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) return null;
                    url = new URL(new URL(url), loc).toString();
                    if (code != 307 && code != 308) {
                        method = "GET";
                        body = null;
                        contentType = null;
                    }
                    continue;
                }
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String text = in == null ? "" : readAll(in);
                conn.disconnect();
                return code >= 200 && code < 300 ? text : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Same redirect rules as {@link #http}, but every hop goes through the tunnel's SOCKS. */
    private static String socksHttp(String method, String[] socks, String url, byte[] body,
                                    String contentType) throws Exception {
        int port = Integer.parseInt(socks[0]);
        String user = socks[1];
        String pass = socks[2];
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            URL u = new URL(url);
            boolean tls = "https".equalsIgnoreCase(u.getProtocol());
            String host = u.getHost();
            int targetPort = u.getPort() > 0 ? u.getPort() : (tls ? 443 : 80);
            String path = u.getFile();
            if (path.isEmpty()) path = "/";
            SocksHttp.Result r;
            if ("POST".equals(method)) {
                r = SocksHttp.post(tls, host, targetPort, path,
                        body == null ? new byte[0] : body, contentType,
                        port, user, pass, BODY_CAP, READ_MS);
            } else {
                r = SocksHttp.get(tls, host, targetPort, path, port, user, pass, BODY_CAP, READ_MS);
            }
            int code = r.status;
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                if (r.location.isEmpty()) return null;
                url = new URL(u, r.location).toString();
                if (code != 307 && code != 308) {
                    method = "GET";
                    body = null;
                    contentType = null;
                }
                continue;
            }
            if (code >= 200 && code < 300) return new String(r.body, StandardCharsets.UTF_8);
            return null;
        }
        return null;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    // ── snapshot for the selector ──────────────────────────────────────────

    /** Rank position from the shared list (0 = best), or MAX_VALUE when unknown. */
    static int rankPos(Profile p) {
        String h = p == null ? "" : p.reportHash();
        if (h.isEmpty()) return Integer.MAX_VALUE;
        Integer i = rank.get(h);
        return i == null ? Integer.MAX_VALUE : i;
    }

    /** True when the last round measured this config as unreachable (-1). */
    static boolean isDead(Profile p) {
        String h = p == null ? "" : p.reportHash();
        return !h.isEmpty() && dead.contains(h);
    }

    private static void loadSnapshot() {
        try {
            String raw = prefs.getString(KEY_RANK, "");
            if (raw != null && !raw.isEmpty()) {
                JSONArray arr = new JSONArray(raw);
                Map<String, Integer> map = new LinkedHashMap<>();
                for (int i = 0; i < arr.length(); i++) {
                    String h = arr.optString(i);
                    if (h != null && !h.isEmpty()) map.put(h, map.size());
                }
                rank = map;
            }
            raw = prefs.getString(KEY_DEAD, "");
            if (raw != null && !raw.isEmpty()) {
                JSONArray arr = new JSONArray(raw);
                Set<String> set = new HashSet<>();
                for (int i = 0; i < arr.length(); i++) set.add(arr.optString(i));
                dead = set;
            }
        } catch (Throwable ignored) {
        }
    }

    // ── network type ───────────────────────────────────────────────────────

    /**
     * Watches the default network: a real change (wifi -> mobile etc.) refreshes {@code net}
     * and kicks one fresh round. Fires once on registration too, but the baseline set in
     * {@link #start} keeps that from double-running the first round.
     */
    private static void registerNetworkWatch() {
        try {
            ConnectivityManager cm = connectivity();
            if (cm == null) return;
            net = detectNet(cm);
            prefs.edit().putString(KEY_NET, net).apply();
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    netChanged();
                }

                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    netChanged();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void netChanged() {
        try {
            ConnectivityManager cm = connectivity();
            String now = cm == null ? "unknown" : detectNet(cm);
            if (now.equals(net)) return;
            net = now;
            prefs.edit().putString(KEY_NET, now).apply();
            kick();
        } catch (Throwable ignored) {
        }
    }

    private static ConnectivityManager connectivity() {
        return (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    private static String detectNet(ConnectivityManager cm) {
        try {
            Network n = cm.getActiveNetwork();
            NetworkCapabilities caps = n == null ? null : cm.getNetworkCapabilities(n);
            if (caps == null) return "unknown";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return carrier();
            return "unknown";
        } catch (Throwable e) {
            return "unknown";
        }
    }

    private static String carrier() {
        try {
            TelephonyManager tm = (TelephonyManager) app.getSystemService(Context.TELEPHONY_SERVICE);
            String raw = tm == null ? "" : tm.getNetworkOperatorName();
            if (raw == null || raw.isEmpty()) raw = tm == null ? "" : tm.getSimOperatorName();
            return sanitizeNet(raw);
        } catch (Throwable e) {
            return "unknown";
        }
    }

    /**
     * Lowercase [a-z0-9_-], max 20, must start with a letter (what the API accepts);
     * the well-known carriers get the short names the service uses.
     */
    static String sanitizeNet(String raw) {
        if (raw == null) return "unknown";
        String s = raw.trim().toLowerCase(Locale.US).replaceAll("[^a-z0-9_-]", "");
        if (s.contains("irancell") || s.contains("mtn")) return "irancell";
        if (s.contains("mci") || s.contains("hamrah")) return "mci";
        if (s.isEmpty() || !Character.isLetter(s.charAt(0))) return "unknown";
        return s.length() > 20 ? s.substring(0, 20) : s;
    }

    /** Fresh random id, install-scoped: "u-" + 32 lowercase hex. Never device-derived. */
    private static String newUser() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder("u-");
        for (byte value : b) {
            sb.append(Character.forDigit((value >> 4) & 0xF, 16))
              .append(Character.forDigit(value & 0xF, 16));
        }
        return sb.toString();
    }
}
