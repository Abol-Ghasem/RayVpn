package app.rayvpn.client;

import android.animation.ObjectAnimator;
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
 * بخش «سرورها»: لیست کانفیگ‌های سالم (TCP پینگِ ثبت‌شده ≠ -1) با پرچم و نام
 * کشور، پینگ واقعی تونل ({@link ServerSelector#delayOnce} روی thread پس‌زمینه،
 * سریال و زیر همان قفل هسته) و اتصال فوری با لمس ردیف.
 *
 * <p>ترتیب‌بندی: اندازه‌گیری‌شده‌ها صعودی، اندازه‌نشده‌ها وسط، ناموفق‌ها ته لیست؛
 * جابه‌جایی با انیمیشن نرم. پینگ خودکار هنگام ورود و ورود به این بخش (اگر از
 * ۶۰ ثانیه گذشته باشد)؛ دکمهٔ پینگ همیشه دستی را اجرا می‌کند.
 */
final class ServersPanel {

    interface Listener {
        void onServerTap(Profile profile);
    }

    private static final long UNMEASURED = -2L;
    private static final long STALE_MS = 60_000L;
    private static final long KEY_UNMEASURED = 1_000_000L;
    private static final long KEY_FAILED = 1_000_001L;

    private static final class Row {
        Profile profile;
        View view;
        TextView name;
        TextView country;
        TextView ping;
        ImageView flag;
        long pingMs = UNMEASURED;
    }

    private final Context context;
    private final Listener listener;
    private final LinearLayout list;
    private final View pingBtn;
    private final TextView empty;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Row> rows = new ArrayList<>();

    private String signature = "";
    private boolean persian;
    private int pass;
    private boolean pinging;
    private long lastPassAt;
    private boolean destroyed;
    private ObjectAnimator spin;
    private ViewTreeObserver.OnPreDrawListener reorderListener;

    ServersPanel(Context context, LinearLayout list, View pingBtn, TextView empty,
                 Listener listener) {
        this.context = context;
        this.list = list;
        this.pingBtn = pingBtn;
        this.empty = empty;
        this.listener = listener;
        pingBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Ui.bounce(v);
                startPing();
            }
        });
    }

    // ── data ────────────────────────────────────────────────────────────────

    /** اگر فهرست سرورهای سالم عوض شد ردیف‌ها را از نو می‌سازد؛ وگرنه فقط وضعیت را نگه می‌دارد. */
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
        }
    }

    private void rebuild(List<Profile> alive) {
        pass++; // پینگ در حال اجرا روی ردیف‌های قدیمی را باطل می‌کند
        pinging = false;
        setSpinning(false);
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
        view.setPadding(pad, Ui.dpi(context, 10), pad, Ui.dpi(context, 10));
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

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        column.setLayoutParams(colLp);

        TextView name = new TextView(context);
        name.setTextSize(14.5f);
        name.setTypeface(Ui.weight(context, Ui.W_SEMIBOLD), Typeface.NORMAL);
        name.setTextColor(Ui.color(context, R.attr.rayText));
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        column.addView(name);
        row.name = name;

        TextView country = new TextView(context);
        country.setTextSize(11.5f);
        country.setTypeface(Ui.weight(context, Ui.W_REGULAR), Typeface.NORMAL);
        country.setTextColor(Ui.color(context, R.attr.rayMuted));
        country.setSingleLine(true);
        country.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams countryLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        countryLp.topMargin = Ui.dpi(context, 1);
        column.addView(country, countryLp);
        row.country = country;

        view.addView(column);

        TextView ping = new TextView(context);
        ping.setTextSize(12.5f);
        ping.setTypeface(Ui.weight(context, Ui.W_MEDIUM), Typeface.NORMAL);
        ping.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pingLp = new LinearLayout.LayoutParams(
                Ui.dpi(context, 64), ViewGroup.LayoutParams.WRAP_CONTENT);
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
        applyName(row);
        return view;
    }

    private void applyName(Row row) {
        String label = row.profile.name;
        if (label == null || label.isEmpty()) label = row.profile.id;
        row.name.setText(label);
    }

    private void applyCountries() {
        if (destroyed) return;
        boolean fa = persian;
        for (Row row : rows) {
            String host = row.profile.address == null ? "" : row.profile.address;
            String cc = GeoStore.code(context, host);
            int res = 0;
            if (!cc.isEmpty()) {
                String name = "flag_" + cc.toLowerCase(java.util.Locale.US).replace('-', '_');
                res = context.getResources().getIdentifier(name, "drawable",
                        context.getPackageName());
            }
            row.flag.setImageResource(res != 0 ? res : R.drawable.ic_globe);
            String text = GeoStore.country(context, host, fa);
            if (text == null || text.isEmpty()) {
                row.country.setText(cc.isEmpty() ? "" : cc);
            } else {
                row.country.setText(text);
            }
        }
    }

    private void updateEmpty() {
        boolean none = rows.isEmpty();
        empty.setVisibility(none ? View.VISIBLE : View.GONE);
        pingBtn.setEnabled(!none);
        pingBtn.setAlpha(none ? 0.4f : 1f);
    }

    // ── ping pass ───────────────────────────────────────────────────────────

    /** پینگ خودکار اگر آخرین بار بیش از ۶۰ ثانیه پیش بوده (یا هرگز نبوده). */
    void autoPingIfStale() {
        if (destroyed || pinging || rows.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (lastPassAt == 0 || now - lastPassAt > STALE_MS) startPing();
    }

    /** یک نوبت پینگ سریال روی همهٔ ردیف‌ها؛ هر نتیجه به‌محض رسیدن اعمال می‌شود. */
    void startPing() {
        if (destroyed || pinging || rows.isEmpty()) return;
        pinging = true;
        final int token = ++pass;
        setSpinning(true);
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
                        lastPassAt = System.currentTimeMillis();
                        setSpinning(false);
                    }
                });
            }
        }, "rayvpn-listping").start();
    }

    private void setPingText(Row row) {
        long ms = row.pingMs;
        String text;
        int color;
        if (ms >= 0) {
            text = Ui.num(ms, persian) + " " + context.getString(R.string.unit_ms);
            color = Ui.color(context, R.attr.rayText);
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

    private void setSpinning(boolean on) {
        if (on) {
            if (spin != null) return;
            spin = ObjectAnimator.ofFloat(pingBtn, "rotation", 0f, 360f);
            spin.setDuration(900);
            spin.setRepeatCount(ObjectAnimator.INFINITE);
            spin.setRepeatMode(ObjectAnimator.RESTART);
            spin.start();
        } else if (spin != null) {
            spin.cancel();
            spin = null;
            pingBtn.setRotation(0f);
        }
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

        // مکان بصری فعلی (بالا + جابه‌جایی انیمیشن در حال اجرا) را نگه می‌داریم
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
        setSpinning(false);
        if (reorderListener != null) {
            list.getViewTreeObserver().removeOnPreDrawListener(reorderListener);
            reorderListener = null;
        }
        for (Row row : rows) row.view.animate().cancel();
        main.removeCallbacksAndMessages(null);
    }
}
