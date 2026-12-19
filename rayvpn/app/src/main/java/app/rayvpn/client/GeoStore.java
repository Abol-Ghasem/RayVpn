package app.rayvpn.client;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * نگاشت نشانی سرور به کد و نام کشور از ip-api.com (دسته‌ای، بدون https تا
 * نیاز به گواهی نداشته باشد)؛ در حافظهٔ محلی کش می‌شود تا هر نشانی فقط یک بار
 * پرسیده شود. فقط خود نشانی به سرویس می‌رود — بدون شناسهٔ کاربر یا دستگاه.
 */
final class GeoStore {

    private static final String PREFS = "rayvpn_geo";
    private static final String KEY = "all";
    /** profileId -> کد کشور واقعیِ خروجی، هنگامی که کاربر به آن سرور وصل شد. */
    private static final String KEY_LEARNED = "learned";
    private static final String BATCH_URL =
            "http://ip-api.com/batch?fields=status,country,countryCode,query";
    private static final int CHUNK = 100;
    private static final int TIMEOUT_MS = 8000;
    /** حد فاصل دو تلاش برای یک نشانی ناشناخته. */
    private static final long RETRY_MS = 60L * 1000;

    private static final Object LOCK = new Object();
    /** نشانی -> [cc, نام انگلیسی]. */
    private static final Map<String, String[]> CACHE = new HashMap<>();
    /** profileId -> cc (یادگیری از اتصال واقعی). */
    private static final Map<String, String> LEARNED = new HashMap<>();
    /** آخرین تلاش برای هر نشانی (فقط در حافظهٔ اجرا). */
    private static final Map<String, Long> attempted = new HashMap<>();
    private static boolean loaded;

    private GeoStore() {}

    private static void ensureLoaded(Context context) {
        synchronized (LOCK) {
            if (loaded) return;
            try {
                SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                JSONObject all = new JSONObject(sp.getString(KEY, "{}"));
                java.util.Iterator<String> keys = all.keys();
                while (keys.hasNext()) {
                    String ip = keys.next();
                    JSONArray pair = all.optJSONArray(ip);
                    if (pair != null && pair.length() >= 2) {
                        CACHE.put(ip, new String[]{pair.optString(0, ""), pair.optString(1, "")});
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                JSONObject learned = new JSONObject(sp.getString(KEY_LEARNED, "{}"));
                java.util.Iterator<String> lids = learned.keys();
                while (lids.hasNext()) {
                    String id = lids.next();
                    String cc = learned.optString(id, "");
                    if (cc != null && !cc.isEmpty()) LEARNED.put(id, cc);
                }
            } catch (Throwable ignored) {
            }
            loaded = true;
        }
    }

    /** کشور واقعیِ یک سرور را از اتصال قبلی یاد می‌گیرد (دقیق‌تر از هر دیتابیس IP). */
    static void learn(Context context, String profileId, String cc) {
        if (profileId == null || profileId.isEmpty() || cc == null || cc.isEmpty()) return;
        ensureLoaded(context);
        synchronized (LOCK) {
            LEARNED.put(profileId, cc);
            try {
                JSONObject all = new JSONObject();
                for (Map.Entry<String, String> e : LEARNED.entrySet()) all.put(e.getKey(), e.getValue());
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_LEARNED, all.toString()).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    static String learnedCode(Context context, String profileId) {
        if (profileId == null || profileId.isEmpty()) return "";
        ensureLoaded(context);
        synchronized (LOCK) {
            String cc = LEARNED.get(profileId);
            return cc == null ? "" : cc;
        }
    }

    /** کد ISO کشور (مثل «DE») یا رشتهٔ خالی وقتی ناشناخته است. */
    static String code(Context context, String host) {
        ensureLoaded(context);
        if (host == null || host.isEmpty()) return "";
        synchronized (LOCK) {
            String[] entry = CACHE.get(host);
            return entry == null || entry[0].isEmpty() ? "" : entry[0];
        }
    }

    /**
     * نام کشور برای نمایش: در حالت فارسی اگر ترجمهٔ رایج داشته باشد همان،
     * وگرنه نام انگلیسی ذخیره‌شده؛ اگر هیچ‌کدام نبود رشتهٔ خالی.
     */
    static String country(Context context, String host, boolean persian) {
        String cc = code(context, host);
        if (persian && !cc.isEmpty()) {
            String fa = FA_NAMES.get(cc);
            if (fa != null) return fa;
        }
        if (host == null || host.isEmpty()) return "";
        synchronized (LOCK) {
            String[] entry = CACHE.get(host);
            if (entry != null && entry[1] != null && !entry[1].isEmpty()) return entry[1];
            return cc;
        }
    }

    /** نام نمایشی برای یک کد کشور: فارسی، بعد انگلیسی، وگرنه خودِ کد. */
    static String countryForCode(Context context, String cc, boolean persian) {
        if (cc == null || cc.isEmpty()) return "";
        if (persian) {
            String fa = FA_NAMES.get(cc);
            if (fa != null) return fa;
        }
        String en = EN_NAMES.get(cc);
        if (en != null) return en;
        return cc;
    }

    /**
     * نشانی‌هایی را که هنوز نام کشورشان را نداریم می‌پرسد و بعد {@code onReady} را
     * روی thread اصلی اجرا می‌کند. تلاش برای هر نشانی حداکثر هر ۵ دقیقه یک بار تکرار
     * می‌شود تا هر بار رندر درخواست جدید نسازد.
     */
    static void ensure(final Context context, final List<String> hosts, final Runnable onReady) {
        ensureLoaded(context);
        final List<String> missing = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            for (String host : hosts) {
                if (host == null || host.isEmpty()) continue;
                if (CACHE.containsKey(host)) continue;
                Long last = attempted.get(host);
                if (last != null && now - last < RETRY_MS) continue;
                attempted.put(host, now);
                if (!missing.contains(host)) missing.add(host);
            }
            if (missing.isEmpty()) {
                if (onReady != null) new Handler(Looper.getMainLooper()).post(onReady);
                return;
            }
        }
        final Context app = context.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    lookup(app, missing);
                } finally {
                    if (onReady != null) {
                        new Handler(Looper.getMainLooper()).post(onReady);
                    }
                }
            }
        }, "rayvpn-geo").start();
    }

    /** ابتدا ip-api (دسته‌ای، بدون DNS محلی — سریع) و بعد منابع HTTPS برای جاهای خالی. */
    private static void lookup(Context context, List<String> hosts) {
        List<String> sent = new ArrayList<>(hosts);
        for (int i = 0; i < sent.size(); i += CHUNK) {
            batchIpApi(context, sent.subList(i, Math.min(i + CHUNK, sent.size())));
        }
        final List<String> left = new ArrayList<>();
        synchronized (LOCK) {
            for (String h : sent) {
                if (!CACHE.containsKey(h)) left.add(h);
            }
        }
        if (!left.isEmpty()) httpsFallback(context, left);
    }

    private static String resolve(String host) {
        if (host == null || host.isEmpty()) return null;
        try {
            return java.net.InetAddress.getByName(host).getHostAddress();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void batchIpApi(Context context, List<String> hosts) {
        HttpURLConnection conn = null;
        try {
            JSONArray body = new JSONArray();
            for (String host : hosts) {
                JSONObject item = new JSONObject();
                item.put("ip", host);
                body.put(item);
            }
            conn = (HttpURLConnection) new URL(BATCH_URL).openConnection();
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setDoOutput(true);
            OutputStream out = conn.getOutputStream();
            out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
            if (conn.getResponseCode() != 200) return;
            JSONArray results = new JSONArray(readAll(conn));
            java.util.Set<String> sent = new java.util.HashSet<>(hosts);
            java.util.List<JSONObject> rows = new ArrayList<>();
            for (int i = 0; i < results.length(); i++) {
                JSONObject r = results.optJSONObject(i);
                if (r != null) rows.add(r);
            }
            synchronized (LOCK) {
                boolean any = false;
                // ۱) تطابق با query (همان ورودیِ فرستاده‌شده)
                for (JSONObject r : rows) {
                    if (!"success".equals(r.optString("status", ""))) continue;
                    String q = r.optString("query", "");
                    if (q.isEmpty() || !sent.contains(q)) continue;
                    CACHE.put(q, new String[]{r.optString("countryCode", ""),
                            r.optString("country", "")});
                    any = true;
                }
                // ۲) پاسخ‌های هم‌تعدادی که query نخوانده بودند: با ترتیب اتصال
                if (rows.size() == hosts.size()) {
                    for (int i = 0; i < hosts.size(); i++) {
                        String h = hosts.get(i);
                        if (CACHE.containsKey(h)) continue;
                        JSONObject r = rows.get(i);
                        if (!"success".equals(r.optString("status", ""))) continue;
                        CACHE.put(h, new String[]{r.optString("countryCode", ""),
                                r.optString("country", "")});
                        any = true;
                    }
                }
                if (any) persist(context);
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** جاهای خالی را با resolve محلی + ipwho.is و بعد ipapi.co (هر دو HTTPS) با ۶ نخ. */
    private static void httpsFallback(Context context, final List<String> hosts) {
        final java.util.concurrent.ConcurrentLinkedQueue<String> queue =
                new java.util.concurrent.ConcurrentLinkedQueue<>(hosts);
        Thread[] workers = new Thread[6];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new Thread(new Runnable() {
                @Override public void run() {
                    String host;
                    while ((host = queue.poll()) != null) {
                        synchronized (LOCK) {
                            if (CACHE.containsKey(host)) continue;
                        }
                        String ip = resolve(host);
                        if (ip == null || ip.isEmpty()) continue;
                        String[] found = ipwho(ip);
                        if (found == null) found = ipapi(ip);
                        if (found == null) continue;
                        synchronized (LOCK) {
                            CACHE.put(host, found);
                            persist(context);
                        }
                    }
                }
            }, "rayvpn-geo-https");
            workers[i].start();
        }
        for (Thread t : workers) {
            try {
                t.join();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String[] ipwho(String ip) {
        String text = httpGet("https://ipwho.is/" + ip);
        if (text == null) return null;
        try {
            JSONObject o = new JSONObject(text);
            if (!o.optBoolean("success", false)) return null;
            String cc = o.optString("country_code", "");
            String name = o.optString("country", "");
            return cc.isEmpty() ? null : new String[]{cc, name};
        } catch (Throwable t) {
            return null;
        }
    }

    private static String[] ipapi(String ip) {
        String text = httpGet("https://ipapi.co/" + ip + "/json/");
        if (text == null) return null;
        try {
            JSONObject o = new JSONObject(text);
            if (o.optBoolean("error", false)) return null;
            String cc = o.optString("country_code", "");
            String name = o.optString("country", "");
            return cc.isEmpty() ? null : new String[]{cc, name};
        } catch (Throwable t) {
            return null;
        }
    }

    private static String httpGet(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("User-Agent", "RayVPN");
            if (conn.getResponseCode() != 200) return null;
            return readAll(conn);
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void persist(Context context) {
        try {
            JSONObject all = new JSONObject();
            for (Map.Entry<String, String[]> e : CACHE.entrySet()) {
                JSONArray pair = new JSONArray();
                pair.put(e.getValue()[0]);
                pair.put(e.getValue()[1]);
                all.put(e.getKey(), pair);
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY, all.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static String readAll(HttpURLConnection conn) throws Exception {
        java.io.InputStream in = conn.getInputStream();
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] tmp = new byte[4096];
        int n;
        while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
        in.close();
        return buf.toString("UTF-8");
    }

    /** نام رایج کشورها به فارسی (برای بقیه، نام انگلیسی از سرویس نمایش داده می‌شود). */
    private static final Map<String, String> FA_NAMES = new HashMap<>();
    static {
        FA_NAMES.put("NL", "هلند");
        FA_NAMES.put("DE", "آلمان");
        FA_NAMES.put("FR", "فرانسه");
        FA_NAMES.put("GB", "بریتانیا");
        FA_NAMES.put("US", "آمریکا");
        FA_NAMES.put("TR", "ترکیه");
        FA_NAMES.put("AE", "امارات");
        FA_NAMES.put("SE", "سوئد");
        FA_NAMES.put("NO", "نروژ");
        FA_NAMES.put("FI", "فنلاند");
        FA_NAMES.put("DK", "دانمارک");
        FA_NAMES.put("CH", "سوئیس");
        FA_NAMES.put("AT", "اتریش");
        FA_NAMES.put("BE", "بلژیک");
        FA_NAMES.put("IT", "ایتالیا");
        FA_NAMES.put("ES", "اسپانیا");
        FA_NAMES.put("PT", "پرتغال");
        FA_NAMES.put("PL", "لهستان");
        FA_NAMES.put("CZ", "جمهوری چک");
        FA_NAMES.put("RO", "رومانی");
        FA_NAMES.put("BG", "بلغارستان");
        FA_NAMES.put("GR", "یونان");
        FA_NAMES.put("HU", "مجارستان");
        FA_NAMES.put("UA", "اوکراین");
        FA_NAMES.put("RU", "روسیه");
        FA_NAMES.put("CA", "کانادا");
        FA_NAMES.put("AU", "استرالیا");
        FA_NAMES.put("NZ", "نیوزیلند");
        FA_NAMES.put("JP", "ژاپن");
        FA_NAMES.put("KR", "کره جنوبی");
        FA_NAMES.put("SG", "سنگاپور");
        FA_NAMES.put("HK", "هنگ کنگ");
        FA_NAMES.put("TW", "تایوان");
        FA_NAMES.put("MY", "مالزی");
        FA_NAMES.put("IN", "هند");
        FA_NAMES.put("ID", "اندونزی");
        FA_NAMES.put("TH", "تایلند");
        FA_NAMES.put("PH", "فیلیپین");
        FA_NAMES.put("VN", "ویتنام");
        FA_NAMES.put("EG", "مصر");
        FA_NAMES.put("SA", "عربستان سعودی");
        FA_NAMES.put("QA", "قطر");
        FA_NAMES.put("KW", "کویت");
        FA_NAMES.put("BH", "بحرین");
        FA_NAMES.put("OM", "عمان");
        FA_NAMES.put("JO", "اردن");
        FA_NAMES.put("IL", "اسرائیل");
        FA_NAMES.put("KE", "کنیا");
        FA_NAMES.put("NG", "نیجریه");
        FA_NAMES.put("ZA", "آفریقای جنوبی");
        FA_NAMES.put("MA", "مراکش");
        FA_NAMES.put("DZ", "الجزایر");
        FA_NAMES.put("TN", "تونس");
        FA_NAMES.put("CY", "قبرس");
        FA_NAMES.put("MT", "مالت");
        FA_NAMES.put("IS", "ایسلند");
        FA_NAMES.put("IE", "ایرلند");
        FA_NAMES.put("LU", "لوکزامبورگ");
        FA_NAMES.put("SK", "اسلواکی");
        FA_NAMES.put("SI", "اسلوونی");
        FA_NAMES.put("HR", "کرواسی");
        FA_NAMES.put("RS", "صربستان");
        FA_NAMES.put("LT", "لیتوانی");
        FA_NAMES.put("LV", "لتونی");
        FA_NAMES.put("EE", "استونی");
        FA_NAMES.put("BY", "بلاروس");
        FA_NAMES.put("MD", "مولداوی");
        FA_NAMES.put("GE", "گرجستان");
        FA_NAMES.put("AM", "ارمنستان");
        FA_NAMES.put("AZ", "آذربایجان");
        FA_NAMES.put("KZ", "قزاقستان");
        FA_NAMES.put("UZ", "ازبکستان");
        FA_NAMES.put("PK", "پاکستان");
        FA_NAMES.put("BD", "بنگلادش");
        FA_NAMES.put("LK", "سری‌لانکا");
        FA_NAMES.put("NP", "نپال");
        FA_NAMES.put("MN", "مغولستان");
        FA_NAMES.put("PE", "پرو");
        FA_NAMES.put("CL", "شیلی");
        FA_NAMES.put("AR", "آرژانتین");
        FA_NAMES.put("BR", "برزیل");
        FA_NAMES.put("MX", "مکزیک");
        FA_NAMES.put("CO", "کلمبیا");
        FA_NAMES.put("VE", "ونزوئلا");
        FA_NAMES.put("EC", "اکوادور");
        FA_NAMES.put("UY", "اروگوئه");
        FA_NAMES.put("PY", "پاراگوئه");
        FA_NAMES.put("BO", "بولیوی");
        FA_NAMES.put("CR", "کاستاریکا");
        FA_NAMES.put("PA", "پاناما");
        FA_NAMES.put("GT", "گواتمالا");
        FA_NAMES.put("HN", "هندوراس");
        FA_NAMES.put("SV", "السالوادور");
        FA_NAMES.put("NI", "نیکاراگوئه");
        FA_NAMES.put("DO", "دومینیکن");
        FA_NAMES.put("JM", "جامائیکا");
        FA_NAMES.put("TT", "ترینیداد و توباگو");
        FA_NAMES.put("HT", "هائیتی");
        FA_NAMES.put("MG", "ماداگاسکار");
        FA_NAMES.put("MU", "موریس");
        FA_NAMES.put("SC", "سیشل");
        FA_NAMES.put("FJ", "فیجی");
        FA_NAMES.put("LA", "لائوس");
        FA_NAMES.put("KH", "کامبوج");
        FA_NAMES.put("MM", "میانمار");
    }

    /** نام انگلیسی رایج کشورها (وقتی ترجمهٔ فارسی نداریم یا کشور از اتصال یاد گرفته شده). */
    private static final Map<String, String> EN_NAMES = new HashMap<>();
    static {
        EN_NAMES.put("US", "United States");
        EN_NAMES.put("DE", "Germany");
        EN_NAMES.put("NL", "Netherlands");
        EN_NAMES.put("FR", "France");
        EN_NAMES.put("GB", "United Kingdom");
        EN_NAMES.put("TR", "Turkey");
        EN_NAMES.put("AE", "United Arab Emirates");
        EN_NAMES.put("SE", "Sweden");
        EN_NAMES.put("NO", "Norway");
        EN_NAMES.put("FI", "Finland");
        EN_NAMES.put("DK", "Denmark");
        EN_NAMES.put("CH", "Switzerland");
        EN_NAMES.put("AT", "Austria");
        EN_NAMES.put("BE", "Belgium");
        EN_NAMES.put("IT", "Italy");
        EN_NAMES.put("ES", "Spain");
        EN_NAMES.put("PT", "Portugal");
        EN_NAMES.put("PL", "Poland");
        EN_NAMES.put("CZ", "Czechia");
        EN_NAMES.put("RO", "Romania");
        EN_NAMES.put("BG", "Bulgaria");
        EN_NAMES.put("GR", "Greece");
        EN_NAMES.put("HU", "Hungary");
        EN_NAMES.put("UA", "Ukraine");
        EN_NAMES.put("RU", "Russia");
        EN_NAMES.put("CA", "Canada");
        EN_NAMES.put("AU", "Australia");
        EN_NAMES.put("NZ", "New Zealand");
        EN_NAMES.put("JP", "Japan");
        EN_NAMES.put("KR", "South Korea");
        EN_NAMES.put("SG", "Singapore");
        EN_NAMES.put("HK", "Hong Kong");
        EN_NAMES.put("TW", "Taiwan");
        EN_NAMES.put("MY", "Malaysia");
        EN_NAMES.put("IN", "India");
        EN_NAMES.put("ID", "Indonesia");
        EN_NAMES.put("TH", "Thailand");
        EN_NAMES.put("PH", "Philippines");
        EN_NAMES.put("VN", "Vietnam");
        EN_NAMES.put("EG", "Egypt");
        EN_NAMES.put("SA", "Saudi Arabia");
        EN_NAMES.put("QA", "Qatar");
        EN_NAMES.put("KW", "Kuwait");
        EN_NAMES.put("BH", "Bahrain");
        EN_NAMES.put("OM", "Oman");
        EN_NAMES.put("JO", "Jordan");
        EN_NAMES.put("IL", "Israel");
        EN_NAMES.put("KE", "Kenya");
        EN_NAMES.put("NG", "Nigeria");
        EN_NAMES.put("ZA", "South Africa");
        EN_NAMES.put("MA", "Morocco");
        EN_NAMES.put("DZ", "Algeria");
        EN_NAMES.put("TN", "Tunisia");
        EN_NAMES.put("CY", "Cyprus");
        EN_NAMES.put("MT", "Malta");
        EN_NAMES.put("IS", "Iceland");
        EN_NAMES.put("IE", "Ireland");
        EN_NAMES.put("LU", "Luxembourg");
        EN_NAMES.put("SK", "Slovakia");
        EN_NAMES.put("SI", "Slovenia");
        EN_NAMES.put("HR", "Croatia");
        EN_NAMES.put("RS", "Serbia");
        EN_NAMES.put("LT", "Lithuania");
        EN_NAMES.put("LV", "Latvia");
        EN_NAMES.put("EE", "Estonia");
        EN_NAMES.put("BY", "Belarus");
        EN_NAMES.put("MD", "Moldova");
        EN_NAMES.put("GE", "Georgia");
        EN_NAMES.put("AM", "Armenia");
        EN_NAMES.put("AZ", "Azerbaijan");
        EN_NAMES.put("KZ", "Kazakhstan");
        EN_NAMES.put("UZ", "Uzbekistan");
        EN_NAMES.put("PK", "Pakistan");
        EN_NAMES.put("BD", "Bangladesh");
        EN_NAMES.put("LK", "Sri Lanka");
        EN_NAMES.put("NP", "Nepal");
        EN_NAMES.put("MN", "Mongolia");
        EN_NAMES.put("PE", "Peru");
        EN_NAMES.put("CL", "Chile");
        EN_NAMES.put("AR", "Argentina");
        EN_NAMES.put("BR", "Brazil");
        EN_NAMES.put("MX", "Mexico");
        EN_NAMES.put("CO", "Colombia");
        EN_NAMES.put("VE", "Venezuela");
        EN_NAMES.put("EC", "Ecuador");
        EN_NAMES.put("UY", "Uruguay");
        EN_NAMES.put("PY", "Paraguay");
        EN_NAMES.put("BO", "Bolivia");
        EN_NAMES.put("CR", "Costa Rica");
        EN_NAMES.put("PA", "Panama");
        EN_NAMES.put("GT", "Guatemala");
        EN_NAMES.put("HN", "Honduras");
        EN_NAMES.put("SV", "El Salvador");
        EN_NAMES.put("NI", "Nicaragua");
        EN_NAMES.put("DO", "Dominican Republic");
        EN_NAMES.put("JM", "Jamaica");
        EN_NAMES.put("TT", "Trinidad and Tobago");
        EN_NAMES.put("HT", "Haiti");
        EN_NAMES.put("MG", "Madagascar");
        EN_NAMES.put("MU", "Mauritius");
        EN_NAMES.put("SC", "Seychelles");
        EN_NAMES.put("FJ", "Fiji");
        EN_NAMES.put("LA", "Laos");
        EN_NAMES.put("KH", "Cambodia");
        EN_NAMES.put("MM", "Myanmar");
        EN_NAMES.put("AF", "Afghanistan");
        EN_NAMES.put("IQ", "Iraq");
        EN_NAMES.put("IR", "Iran");
        EN_NAMES.put("SY", "Syria");
        EN_NAMES.put("LB", "Lebanon");
        EN_NAMES.put("PS", "Palestine");
        EN_NAMES.put("YE", "Yemen");
        EN_NAMES.put("SD", "Sudan");
        EN_NAMES.put("LY", "Libya");
        EN_NAMES.put("ZW", "Zimbabwe");
        EN_NAMES.put("ZM", "Zambia");
        EN_NAMES.put("TZ", "Tanzania");
        EN_NAMES.put("UG", "Uganda");
        EN_NAMES.put("ET", "Ethiopia");
        EN_NAMES.put("GH", "Ghana");
        EN_NAMES.put("CI", "Ivory Coast");
        EN_NAMES.put("SN", "Senegal");
        EN_NAMES.put("CM", "Cameroon");
        EN_NAMES.put("RW", "Rwanda");
        EN_NAMES.put("QA", "Qatar");
    }
}
