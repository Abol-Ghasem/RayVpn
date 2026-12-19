package app.rayvpn.client;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * بخش «سرورها»: ردیف فقط آیکون کشور + نام کشور (بولد) + پینگ؛ بدون هیچ اسم
 * کانفیگ. پینگ با دکمهٔ دستی و با پینگ واقعی تونل ({@link ServerSelector#delayOnce}
 * روی thread پس‌زمینه، سریال و زیر قفل هسته) گرفته می‌شود — هیچ پینگ خودکاری نیست،
 * به‌خصوص هنگام اتصال. رنگ پینگ: سبز ≤۱۵۰، زرد ≤۳۰۰، قرمز بیشتر یا ناموفق.
 */
final class ServersPanel {

    interface Listener {
        void onServerTap(Profile profile);
    }

    private static final long UNMEASURED = -2L;
    private static final long KEY_UNMEASURED = 1_000_000L;
    private static final long KEY_FAILED = 1_000_001L;
    private static final long GREEN_MS = 150;
    private static final long YELLOW_MS = 300;

    private static final class Row {
        Profile profile;
        View view;
        TextView country;
        TextView ping;
        ImageView flag;
        long pingMs = UNMEASURED;
    }

    private final Context context;
    private final Listener listener;
    private final LinearLayout list;
    private final TextView pingPill;
    private final TextView empty;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Row> rows = new ArrayList<>();

    private String signature = "";
    private boolean persian;
    private int pass;
    private boolean pinging;
    private boolean destroyed;
    private ViewTreeObserver.OnPreDrawListener reorderListener;

    ServersPanel(Context context, LinearLayout list, TextView pingPill, TextView empty,
                 Listener listener) {
        this.context = context;
        this.list = list;
        this.pingPill = pingPill;
        this.empty = empty;
        this.listener = listener;
    }

    // ── data ────────────────────────────────────────────────────────────────

    /** اگر فهرست سرورهای سالم عوض شد ردیف‌ها را از نو می‌سازد. */
    void refresh(List<Profile> alive, boolean persian) {
        if (destroyed) return;
        this.persian = persian;
        StringBuilder sig = new StringBuilder();
        for (Profile p : alive) sig.append(p.id).append(';');
        String next = sig.toString();
        if (!next.equals(signature)) {
            signature = next;
            rebuild(alive);
        } else {
            updateEmpty();
            applyCountries();   // مثلاً کشور تازه‌یادگرفته‌شده از اتصال
            GeoStore.ensure(context, hostsOf(), new Runnable() {
                @Override public void run() { applyCountries(); }
            });
        }
    }

    private List<String> hostsOf() {
        List<String> hosts = new ArrayList<>();
        for (Row row : rows) {
            String a = row.profile.address;
            if (a != null && !a.isEmpty() && !hosts.contains(a)) hosts.add(a);
        }
        return hosts;
    }

    boolean hasRows() {
        return !rows.isEmpty();
    }

    private void rebuild(List<Profile> alive) {
        pass++;          // پینگ در حال اجرا روی ردیف‌های قدیمی را باطل می‌کند
        pinging = false;
        setPingingUi(false);
        rows.clear();
        list.removeAllViews();
        List<String> hosts = new ArrayList<>();
        for (final Profile p : alive) {
            Row row = new Row();
            row.profile = p;
            row.view = buildRow(row);
            rows.add(row);
            list.addView(row.view);
            if (p.address != null && !p.address.isEmpty() && !hosts.contains(p.address)) {
                hosts.add(p.address);
            }
        }
        updateEmpty();
        GeoStore.ensure(context, hosts, new Runnable() {
            @Override public void run() { applyCountries(); }
        });
    }

    private View buildRow(final Row row) {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setBackgroundResource(R.drawable.bg_card);
        int pad = Ui.dpi(context, 13);
        view.setPadding(pad, Ui.dpi(context, 11), pad, Ui.dpi(context, 11));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dpi(context, 6);
        view.setLayoutParams(lp);

        ImageView flag = new ImageView(context);
        flag.setScaleType(ImageView.ScaleType.FIT_CENTER);
        flag.setImageResource(R.drawable.ic_globe);
        LinearLayout.LayoutParams flagLp = new LinearLayout.LayoutParams(
                Ui.dpi(context, 26), Ui.dpi(context, 20));
        flagLp.setMarginEnd(Ui.dpi(context, 11));
        view.addView(flag, flagLp);
        row.flag = flag;

        TextView country = new TextView(context);
        country.setTextSize(14.5f);
        country.setTypeface(Ui.weight(context, Ui.W_SEMIBOLD), Typeface.NORMAL);
        country.setTextColor(Ui.color(context, R.attr.rayText));
        country.setSingleLine(true);
        country.setEllipsize(android.text.TextUtils.TruncateAt.END);
        country.setText(R.string.country_unknown);
        LinearLayout.LayoutParams countryLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        view.addView(country, countryLp);
        row.country = country;

        TextView ping = new TextView(context);
        ping.setTextSize(12.5f);
        ping.setTypeface(Ui.weight(context, Ui.W_MEDIUM), Typeface.NORMAL);
        ping.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams pingLp = new LinearLayout.LayoutParams(
                Ui.dpi(context, 66), ViewGroup.LayoutParams.WRAP_CONTENT);
        pingLp.setMarginStart(Ui.dpi(context, 8));
        view.addView(ping, pingLp);
        row.ping = ping;
        setPingText(row);

        Ui.pressable(view);
        view.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Ui.bounce(v);
                listener.onServerTap(row.profile);
            }
        });
        return view;
    }

    private void applyCountries() {
        if (destroyed) return;
        boolean fa = persian;
        for (Row row : rows) {
            String host = row.profile.address == null ? "" : row.profile.address;
            // کشور یادگرفته‌شده از اتصال واقعی، دقیق‌تر از هر دیتابیس IP است (بخصوص
            // برای دامنه‌های پشت CDN که IP لبهٔ آمریکا می‌دهد).
            String cc = GeoStore.learnedCode(context, row.profile.id);
            if (cc.isEmpty()) cc = GeoStore.code(context, host);
            int res = 0;
            if (!cc.isEmpty()) {
                String name = "flag_" + cc.toLowerCase(java.util.Locale.US).replace('-', '_');
                res = context.getResources().getIdentifier(name, "drawable",
                        context.getPackageName());
            }
            row.flag.setImageResource(res != 0 ? res : R.drawable.ic_globe);
            String text = GeoStore.countryForCode(context, cc, fa);
            if (text == null || text.isEmpty()) {
                text = cc.isEmpty() ? context.getString(R.string.country_unknown) : cc;
            }
            row.country.setText(text);
        }
    }

    private void updateEmpty() {
        empty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
    }

    // ── ping pass (only manual) ─────────────────────────────────────────────

    /** یک نوبت پینگ سریال روی همهٔ ردیف‌ها؛ هر نتیجه به‌محض رسیدن اعمال می‌شود. */
    void startPing() {
        if (destroyed || pinging || rows.isEmpty()) return;
        pinging = true;
        final int token = ++pass;
        setPingingUi(true);
        final List<Row> snapshot = new ArrayList<>(rows);
        new Thread(new Runnable() {
            @Override public void run() {
                for (Row row : snapshot) {
                    if (token != pass || destroyed) return;
                    long ms = ServerSelector.delayOnce(row.profile);
                    if (token != pass || destroyed) return;
                    final long value = ms;
                    final Row target = row;
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (token != pass || destroyed) return;
                            target.pingMs = value;
                            setPingText(target);
                            reorder();
                        }
                    });
                }
                main.post(new Runnable() {
                    @Override public void run() {
                        if (token != pass || destroyed) return;
                        pinging = false;
                        setPingingUi(false);
                    }
                });
            }
        }, "rayvpn-listping").start();
    }

    private void setPingingUi(boolean on) {
        if (pingPill == null) return;
        pingPill.setText(on ? R.string.ping_running : R.string.ping_action);
        pingPill.setAlpha(on ? 0.6f : 1f);
    }

    private void setPingText(Row row) {
        long ms = row.pingMs;
        String text;
        int color;
        if (ms >= 0) {
            text = Ui.num(ms, persian) + " " + context.getString(R.string.unit_ms);
            color = Ui.color(context, ms <= GREEN_MS ? R.attr.rayAccent
                    : ms <= YELLOW_MS ? R.attr.rayWarn : R.attr.rayDanger);
        } else if (ms == -1) {
            text = context.getString(R.string.ping_no_answer);
            color = Ui.color(context, R.attr.rayDanger);
        } else {
            text = "…";
            color = Ui.color(context, R.attr.rayTextDim);
        }
        if (!text.contentEquals(row.ping.getText())) row.ping.setText(text);
        if (row.ping.getCurrentTextColor() != color) row.ping.setTextColor(color);
    }

    // ── ordering ────────────────────────────────────────────────────────────

    private static long sortKey(Row row) {
        long ms = row.pingMs;
        if (ms >= 0) return ms;
        if (ms == -1) return KEY_FAILED;
        return KEY_UNMEASURED;
    }

    /** اندازه‌گیری‌شده‌ها جلو (کمتر اول)، بعد اندازه‌نشده‌ها، ته لیست ناموفق‌ها. */
    private void reorder() {
        if (destroyed || rows.size() < 2) return;
        final List<Row> sorted = new ArrayList<>(rows);
        Collections.sort(sorted, new Comparator<Row>() {
            @Override public int compare(Row a, Row b) {
                return Long.compare(sortKey(a), sortKey(b));
            }
        });
        boolean same = true;
        for (int i = 0; i < sorted.size(); i++) {
            if (sorted.get(i) != rows.get(i)) {
                same = false;
                break;
            }
        }
        if (same) return;

        final Map<Row, Integer> oldTops = new HashMap<>();
        for (Row row : rows) {
            oldTops.put(row, row.view.getTop() + (int) row.view.getTranslationY());
        }
        rows.clear();
        rows.addAll(sorted);
        list.removeAllViews();
        for (Row row : rows) list.addView(row.view);

        if (reorderListener != null) {
            list.getViewTreeObserver().removeOnPreDrawListener(reorderListener);
        }
        reorderListener = new ViewTreeObserver.OnPreDrawListener() {
            private boolean applied;
            @Override public boolean onPreDraw() {
                if (applied) return true;
                applied = true;
                for (Row row : rows) {
                    Integer was = oldTops.get(row);
                    int now = row.view.getTop();
                    if (was == null || was == now) continue;
                    row.view.animate().cancel();
                    row.view.setTranslationY(was - now);
                    row.view.animate().translationY(0f)
                            .setDuration(340).setInterpolator(Ui.EASE).start();
                }
                list.getViewTreeObserver().removeOnPreDrawListener(this);
                reorderListener = null;
                return true;
            }
        };
        list.getViewTreeObserver().addOnPreDrawListener(reorderListener);
        list.requestLayout();
    }

    // ── lifecycle ───────────────────────────────────────────────────────────

    void destroy() {
        destroyed = true;
        pass++;
        if (reorderListener != null) {
            list.getViewTreeObserver().removeOnPreDrawListener(reorderListener);
            reorderListener = null;
        }
        for (Row row : rows) row.view.animate().cancel();
        main.removeCallbacksAndMessages(null);
    }
}
