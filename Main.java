package com.turnip.switcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Turnip Switcher - root companion UI.
 *
 * Everything that touches the system goes through a root shell and is RUNTIME ONLY:
 *   - /data/local/tmp/turnip/  holds the custom driver + config.txt (read by TurnipModule)
 *   - no boot scripts, no module overlays, no global bind mounts
 */
public class Main extends Activity {

    // ------------------------------------------------------------------ constants
    static final String DIR = "/data/local/tmp/turnip";
    static final String CFG = DIR + "/config.txt";
    static final String ALLOWLIST = "/data/adb/ksu/.allowlist";
    static final String SELF_PKG = "com.turnip.switcher";
    /** regex (for grep -E) that matches module/overlay mounts in /proc/<pid>/mountinfo */
    static final String MOD_GREP = "' KSU |/data/adb/modules|magisk'";
    static final int REQ_PICK = 4711;

    static final int BG = 0xFFF5F6F8, CARD = 0xFFFFFFFF, LINE = 0xFFE5E7EB;
    static final int TXT = 0xFF111827, MUTED = 0xFF6B7280;
    static final int ACC = 0xFF2563EB, GRN = 0xFF16A34A, AMB = 0xFFD97706, RED = 0xFFDC2626, GRY = 0xFF9CA3AF;

    // ------------------------------------------------------------------ models
    static final class Row { String pkg; String label; ApplicationInfo ai; boolean system; }
    static final class Prof { boolean allowSu; boolean umount; }
    static final class Run { int pid; int mods; boolean isolated; }
    static final class Res { int code = -1; byte[] raw = new byte[0]; String out = ""; String err = ""; }
    static final class Probe {
        int pid; boolean custom, stock; String customIno = ""; int mods = -1, init = -1;
        List<String> lines = new ArrayList<>();
    }

    // ------------------------------------------------------------------ state
    final ExecutorService bg = Executors.newFixedThreadPool(3);
    final ExecutorService iconEx = Executors.newFixedThreadPool(2);
    final Handler ui = new Handler(Looper.getMainLooper());
    final LruCache<String, Drawable> icons = new LruCache<>(300);

    SharedPreferences prefs;
    volatile boolean rootGranted;
    final Set<String> selected = new LinkedHashSet<>();
    volatile Map<String, Prof> profiles = new HashMap<>();
    volatile Set<String> vectorScope;               // null = unknown
    volatile Map<String, Run> running = new HashMap<>();
    final List<Row> all = new ArrayList<>();
    final List<Row> shown = new ArrayList<>();
    String query = "";
    boolean onlySelected, showSystem;

    // status strings (written on bg threads, rendered on UI thread)
    volatile String sKsu = "", sZyg = "", sVec = "", sHook = "", sSel = "";
    volatile int lKsu, lZyg, lVec, lHook;

    // views
    TextView chipRoot, tvRoot, tvKsu, tvZyg, tvVec, tvHook, tvDrv, tvDrvSub, tvWarn;
    Button btnRoot;
    CheckBox cbForce;
    EditText etSearch;
    ListView listView;
    AppAdapter adapter;

    // ================================================================== lifecycle
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("turnip", MODE_PRIVATE);
        selected.addAll(prefs.getStringSet("selected", new HashSet<String>()));

        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        buildUi();
        loadApps();
        renderDriver();
        refreshAll();   // first thing it does is "su" -> KernelSU-Next shows its grant prompt
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (adapter != null) refreshAll();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bg.shutdown();
        iconEx.shutdown();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            installDriver(data.getData());
        }
    }

    // ================================================================== UI construction
    void buildUi() {
        LinearLayout root = col();
        root.setBackgroundColor(BG);
        root.setPadding(dp(16), dp(14), dp(16), 0);

        // ---- title row + root chip
        LinearLayout title = row();
        LinearLayout tcol = col();
        tcol.addView(text("Turnip Switcher", 22, TXT, true));
        tcol.addView(text("Per-app custom Vulkan driver \u00B7 runtime only", 12, MUTED, false));
        title.addView(tcol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        chipRoot = badge("ROOT \u2026", GRY);
        chipRoot.setTextSize(11);
        chipRoot.setPadding(dp(10), dp(4), dp(10), dp(4));
        title.addView(chipRoot);
        root.addView(title);

        // ---- dashboard card
        LinearLayout dash = card();
        tvRoot = statusLine(); tvKsu = statusLine(); tvZyg = statusLine(); tvVec = statusLine(); tvHook = statusLine();
        dash.addView(tvRoot); dash.addView(tvKsu); dash.addView(tvZyg); dash.addView(tvVec); dash.addView(tvHook);
        LinearLayout dbtn = row();
        btnRoot = btn("Request root", true);
        btnRoot.setOnClickListener(v -> { toast("Asking KernelSU-Next for root\u2026"); refreshAll(); });
        Button bRefresh = btn("Refresh", false);
        bRefresh.setOnClickListener(v -> refreshAll());
        Button bLog = btn("Hook log", false);
        bLog.setOnClickListener(v -> showHookLog());
        dbtn.addView(btnRoot, mlp(-2, -2, 0, dp(8), dp(8), 0));
        dbtn.addView(bRefresh, mlp(-2, -2, 0, dp(8), dp(8), 0));
        dbtn.addView(bLog, mlp(-2, -2, 0, dp(8), 0, 0));
        dash.addView(dbtn);
        root.addView(dash, mlp(-1, -2, 0, dp(12), 0, 0));

        // ---- driver card
        LinearLayout drv = card();
        drv.addView(text("Custom driver", 12, MUTED, true));
        tvDrv = text("", 15, TXT, true);
        tvDrv.setPadding(0, dp(2), 0, 0);
        drv.addView(tvDrv);
        tvDrvSub = text("", 12, MUTED, false);
        drv.addView(tvDrvSub);
        tvWarn = text("", 12, RED, false);
        tvWarn.setPadding(0, dp(4), 0, 0);
        drv.addView(tvWarn);
        LinearLayout dr = row();
        Button bPick = btn("Pick driver (.zip / .so)", true);
        bPick.setOnClickListener(v -> pickDriver());
        Button bRemove = btn("Remove", false);
        bRemove.setOnClickListener(v -> confirmRemove());
        Button bCheck = btn("Check selected apps", false);
        bCheck.setOnClickListener(v -> checkAllSelected());
        dr.addView(bPick, mlp(-2, -2, 0, dp(8), dp(8), 0));
        dr.addView(bRemove, mlp(-2, -2, 0, dp(8), dp(8), 0));
        dr.addView(bCheck, mlp(-2, -2, 0, dp(8), 0, 0));
        drv.addView(dr);
        cbForce = new CheckBox(this);
        cbForce.setText("Ignore driver compatibility check (unsafe: target app may abort)");
        cbForce.setTextSize(12);
        cbForce.setTextColor(MUTED);
        cbForce.setChecked(prefs.getBoolean("ignoreCompat", false));
        cbForce.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("ignoreCompat", on).apply();
            renderDriver();
            applyConfigAsync(false);
        });
        drv.addView(cbForce);
        root.addView(drv, mlp(-1, -2, 0, dp(10), 0, 0));

        // ---- search + filters
        etSearch = new EditText(this);
        etSearch.setHint("Search apps by name or package ID");
        etSearch.setSingleLine(true);
        etSearch.setTextSize(14);
        etSearch.setTextColor(TXT);
        etSearch.setHintTextColor(GRY);
        etSearch.setBackground(rr(CARD, LINE, 12));
        etSearch.setPadding(dp(14), dp(10), dp(14), dp(10));
        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int d) { }
            @Override public void onTextChanged(CharSequence s, int a, int c, int d) { }
            @Override public void afterTextChanged(Editable e) { query = e.toString(); applyFilter(); }
        });
        root.addView(etSearch, mlp(-1, -2, 0, dp(12), 0, 0));

        LinearLayout filters = row();
        CheckBox cbSel = new CheckBox(this);
        cbSel.setText("Selected only");
        cbSel.setTextSize(13);
        cbSel.setTextColor(MUTED);
        cbSel.setOnCheckedChangeListener((v, on) -> { onlySelected = on; applyFilter(); });
        CheckBox cbSys = new CheckBox(this);
        cbSys.setText("Show system apps");
        cbSys.setTextSize(13);
        cbSys.setTextColor(MUTED);
        cbSys.setOnCheckedChangeListener((v, on) -> { showSystem = on; applyFilter(); });
        filters.addView(cbSel, mlp(-2, -2, 0, 0, dp(16), 0));
        filters.addView(cbSys);
        root.addView(filters);

        // ---- list
        listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        listView.setClipToPadding(false);
        listView.setPadding(0, dp(4), 0, dp(16));
        adapter = new AppAdapter();
        listView.setAdapter(adapter);
        root.addView(listView, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
    }

    // ---- tiny view helpers
    int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    GradientDrawable rr(int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    LinearLayout col() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout card() {
        LinearLayout c = col();
        c.setBackground(rr(CARD, LINE, 14));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        return c;
    }

    LinearLayout.LayoutParams mlp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    TextView statusLine() {
        TextView t = text("", 13, TXT, false);
        t.setPadding(0, dp(3), 0, dp(3));
        return t;
    }

    void setStatus(TextView tv, int level, String s) {
        int c = level == 1 ? GRN : level == 2 ? AMB : level == 3 ? RED : GRY;
        SpannableStringBuilder sb = new SpannableStringBuilder("\u25CF  ");
        sb.setSpan(new ForegroundColorSpan(c), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(s);
        tv.setText(sb);
    }

    TextView badge(String s, int color) {
        TextView t = text(s, 9.5f, color, true);
        t.setPadding(dp(6), dp(2), dp(6), dp(2));
        t.setBackground(rr((color & 0x00FFFFFF) | 0x1F000000, 0, 8));
        t.setSingleLine(true);
        return t;
    }

    Button btn(String s, boolean primary) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(s);
        b.setTextSize(13);
        b.setTextColor(primary ? Color.WHITE : TXT);
        b.setBackground(primary ? rr(ACC, 0, 10) : rr(0xFFF3F4F6, LINE, 10));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        b.setStateListAnimator(null);
        return b;
    }

    void toast(final String s) {
        ui.post(() -> Toast.makeText(Main.this, s, Toast.LENGTH_SHORT).show());
    }

    void showText(final String title, final String body) {
        ui.post(() -> {
            TextView tv = new TextView(Main.this);
            tv.setText(body);
            tv.setTextSize(11.5f);
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setTextColor(TXT);
            tv.setTextIsSelectable(true);
            tv.setPadding(dp(20), dp(8), dp(20), dp(8));
            ScrollView sv = new ScrollView(Main.this);
            sv.addView(tv);
            new AlertDialog.Builder(Main.this, android.R.style.Theme_Material_Light_Dialog_Alert)
                    .setTitle(title).setView(sv).setPositiveButton("Close", null).show();
        });
    }

    // ================================================================== app list
    void loadApps() {
        bg.execute(() -> {
            PackageManager pm = getPackageManager();
            List<Row> tmp = new ArrayList<>();
            for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
                if (SELF_PKG.equals(ai.packageName)) continue;
                Row r = new Row();
                r.pkg = ai.packageName;
                r.ai = ai;
                r.system = (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
                CharSequence l = pm.getApplicationLabel(ai);
                r.label = l == null ? ai.packageName : l.toString();
                tmp.add(r);
            }
            Collections.sort(tmp, (a, b2) -> a.label.compareToIgnoreCase(b2.label));
            ui.post(() -> {
                all.clear();
                all.addAll(tmp);
                applyFilter();
            });
        });
    }

    void applyFilter() {
        String q = query.trim().toLowerCase(Locale.ROOT);
        shown.clear();
        for (Row r : all) {
            boolean sel = selected.contains(r.pkg);
            if (onlySelected && !sel) continue;
            if (!showSystem && r.system && !sel) continue;
            if (!q.isEmpty() && !r.label.toLowerCase(Locale.ROOT).contains(q) && !r.pkg.toLowerCase(Locale.ROOT).contains(q)) continue;
            shown.add(r);
        }
        adapter.notifyDataSetChanged();
    }

    void toggle(Row r, boolean on) {
        if (on) selected.add(r.pkg); else selected.remove(r.pkg);
        prefs.edit().putStringSet("selected", new HashSet<>(selected)).apply();
        applyConfigAsync(true);
        if (onlySelected && !on) applyFilter(); else adapter.notifyDataSetChanged();
    }

    class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            VH h;
            if (cv == null) { h = new VH(); cv = h.build(); cv.setTag(h); }
            else h = (VH) cv.getTag();
            h.bind(shown.get(pos));
            return cv;
        }
    }

    class VH {
        LinearLayout inner;
        ImageView icon;
        TextView name, pkg;
        LinearLayout badges;
        Switch sw;

        View build() {
            LinearLayout outer = col();
            outer.setPadding(0, 0, 0, dp(8));
            inner = row();
            inner.setBackground(rr(CARD, LINE, 14));
            inner.setPadding(dp(12), dp(10), dp(12), dp(10));

            icon = new ImageView(this_());
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            inner.addView(icon, mlp(dp(44), dp(44), 0, 0, dp(12), 0));

            LinearLayout c = col();
            name = text("", 16, TXT, true);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            pkg = text("", 12, MUTED, false);
            pkg.setSingleLine(true);
            pkg.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            badges = row();
            c.addView(name);
            c.addView(pkg);
            c.addView(badges, mlp(-2, -2, 0, dp(4), 0, 0));
            inner.addView(c, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            sw = new Switch(this_());
            inner.addView(sw, mlp(-2, -2, dp(8), 0, 0, 0));
            outer.addView(inner);
            return outer;
        }

        void bind(final Row r) {
            name.setText(r.label);
            pkg.setText(r.pkg);
            icon.setTag(r.pkg);
            Drawable d = icons.get(r.pkg);
            if (d != null) icon.setImageDrawable(d);
            else { icon.setImageDrawable(null); loadIcon(r, icon); }

            sw.setOnCheckedChangeListener(null);
            sw.setChecked(selected.contains(r.pkg));
            sw.setOnCheckedChangeListener((v, on) -> toggle(r, on));
            inner.setOnClickListener(v -> showActions(r));

            badges.removeAllViews();
            boolean sel = selected.contains(r.pkg);
            Prof p = profiles.get(r.pkg);
            if (p != null) {
                if (p.allowSu) addBadge("ROOT", GRN);
                else if (p.umount) addBadge("UMOUNT", AMB);
                else addBadge("MODULES VISIBLE", ACC);
            } else if (sel) {
                addBadge("DEFAULT PROFILE", GRY);
            }
            if (sel) {
                Set<String> sc = vectorScope;
                if (sc != null) {
                    boolean in = sc.contains(r.pkg);
                    addBadge(in ? "IN VECTOR SCOPE" : "NOT IN VECTOR SCOPE", in ? GRN : RED);
                }
                Run ru = running.get(r.pkg);
                if (ru != null) {
                    addBadge("PID " + ru.pid, GRY);
                    addBadge(ru.isolated ? "ISOLATED NS" : "NS OPEN", ru.isolated ? AMB : GRN);
                }
            }
        }

        void addBadge(String s, int color) {
            badges.addView(badge(s, color), mlp(-2, -2, 0, 0, dp(6), 0));
        }

        Main this_() { return Main.this; }
    }

    void loadIcon(final Row r, final ImageView iv) {
        iconEx.execute(() -> {
            Drawable d = null;
            try { d = getPackageManager().getApplicationIcon(r.ai); } catch (Throwable ignored) { }
            final Drawable fd = d;
            if (fd != null) icons.put(r.pkg, fd);
            ui.post(() -> { if (fd != null && r.pkg.equals(iv.getTag())) iv.setImageDrawable(fd); });
        });
    }

    // ================================================================== root shell
    static Thread pump(final InputStream in, final ByteArrayOutputStream sink) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try { int n; while ((n = in.read(buf)) > 0) { synchronized (sink) { sink.write(buf, 0, n); } } }
            catch (IOException ignored) { }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Runs a script in a root shell (script is fed through stdin, so no quoting problems). */
    static Res su(String script, int timeoutSec) {
        Res r = new Res();
        Process p = null;
        try {
            p = new ProcessBuilder("su").start();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            ByteArrayOutputStream be = new ByteArrayOutputStream();
            Thread to = pump(p.getInputStream(), bo);
            Thread te = pump(p.getErrorStream(), be);
            OutputStream os = p.getOutputStream();
            os.write((script + "\nexit $?\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); r.code = -2; }
            else r.code = p.exitValue();
            to.join(1500);
            te.join(1500);
            synchronized (bo) { r.raw = bo.toByteArray(); }
            r.out = new String(r.raw, StandardCharsets.UTF_8);
            synchronized (be) { r.err = new String(be.toByteArray(), StandardCharsets.UTF_8); }
        } catch (Throwable t) {
            r.code = -1;
            r.err = String.valueOf(t);
        } finally {
            if (p != null) p.destroy();
        }
        return r;
    }

    static String q(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

    static String getprop(String k) {
        try {
            Process p = new ProcessBuilder("getprop", k).redirectErrorStream(true).start();
            String s = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8).trim();
            p.waitFor();
            return s;
        } catch (Throwable t) { return ""; }
    }

    static String relabel() {
        return "chcon -R u:object_r:same_process_hal_file:s0 " + DIR + " 2>/dev/null"
                + " || chcon -R u:object_r:system_file:s0 " + DIR + " 2>/dev/null";
    }

    void checkRoot() {
        Res r = su("id", 90);   // first call blocks while KernelSU-Next shows its grant dialog
        rootGranted = r.out.contains("uid=0");
    }

    // ================================================================== refresh / diagnostics
    void refreshAll() {
        setStatus(tvRoot, 0, "Root (su)  \u00B7  checking\u2026");
        bg.execute(() -> {
            checkRoot();
            ui.post(this::renderRoot);
            if (rootGranted) {
                try { loadStack(); } catch (Throwable t) { sKsu = "stack probe failed: " + t; lKsu = 3; }
                try { loadProfiles(); } catch (Throwable ignored) { }
                try { loadVectorScope(); } catch (Throwable ignored) { }
                try { refreshRunning(); } catch (Throwable ignored) { }
                try { loadHookSummary(); } catch (Throwable ignored) { }
            }
            ui.post(() -> { renderAll(); adapter.notifyDataSetChanged(); });
        });
    }

    void renderRoot() {
        if (rootGranted) {
            setStatus(tvRoot, 1, "Root (su)  \u00B7  Granted");
            chipRoot.setText("ROOT GRANTED");
            chipRoot.setTextColor(GRN);
            chipRoot.setBackground(rr(0x1F16A34A, 0, 10));
            btnRoot.setVisibility(View.GONE);
        } else {
            setStatus(tvRoot, 3, "Root (su)  \u00B7  Denied / unavailable. Enable in KernelSU-Next \u203A Superuser");
            chipRoot.setText("ROOT DENIED");
            chipRoot.setTextColor(RED);
            chipRoot.setBackground(rr(0x1FDC2626, 0, 10));
            btnRoot.setVisibility(View.VISIBLE);
        }
    }

    void renderAll() {
        renderRoot();
        if (rootGranted) {
            setStatus(tvKsu, lKsu, sKsu);
            setStatus(tvZyg, lZyg, sZyg);
            setStatus(tvVec, lVec, sVec);
            setStatus(tvHook, lHook, sHook);
        } else {
            setStatus(tvKsu, 0, "KernelSU-Next  \u00B7  needs root to probe");
            setStatus(tvZyg, 0, "Zygisk Next  \u00B7  needs root to probe");
            setStatus(tvVec, 0, "Vector (API 102)  \u00B7  needs root to probe");
            setStatus(tvHook, 0, "Hook activity  \u00B7  needs root to read logcat");
        }
        renderDriver();
    }

    void renderDriver() {
        String lib = prefs.getString("lib", null);
        if (lib == null) {
            tvDrv.setText("No driver installed");
            tvDrvSub.setText("Stock Qualcomm driver is in use everywhere.");
            tvWarn.setText("");
        } else {
            tvDrv.setText(prefs.getString("drvName", lib));
            tvDrvSub.setText(DIR + "/" + lib + "   \u00B7   " + prefs.getString("drvInfo", "")
                    + (sSel.isEmpty() ? "" : "   \u00B7   SELinux " + sSel));
            boolean compat = prefs.getBoolean("compat", true);
            String note = prefs.getString("compatNote", "");
            if (!compat && !prefs.getBoolean("ignoreCompat", false)) {
                tvWarn.setTextColor(RED);
                tvWarn.setText("Mode A disabled for safety: " + note);
            } else if (!compat) {
                tvWarn.setTextColor(AMB);
                tvWarn.setText("Compat check ignored: " + note);
            } else if (!note.isEmpty()) {
                tvWarn.setTextColor(AMB);
                tvWarn.setText(note);
            } else {
                tvWarn.setTextColor(GRN);
                tvWarn.setText("Compatible with the updatable-driver namespace");
            }
        }
    }

    /** KernelSU / Zygisk Next / Vector / metamodule detection from /data/adb/modules. */
    void loadStack() {
        Res r = su(
                "echo \"KSUD=$(/data/adb/ksud -V 2>&1 | head -n1)\"\n"
                + "echo \"KERNEL=$(uname -r)\"\n"
                + "echo \"SELINUX=$(getenforce)\"\n"
                + "for d in /data/adb/modules/*/; do\n"
                + "  [ -f \"$d/module.prop\" ] || continue\n"
                + "  echo \"@@MOD $(basename $d)\"\n"
                + "  cat \"$d/module.prop\"; echo\n"
                + "  [ -e \"$d/disable\" ] && echo 'x_disabled=1'\n"
                + "  [ -e \"$d/remove\" ] && echo 'x_remove=1'\n"
                + "done\n"
                + "true", 40);

        String ksud = "", kernel = "";
        List<Map<String, String>> mods = new ArrayList<>();
        Map<String, String> cur = null;
        for (String ln : r.out.split("\n")) {
            ln = ln.trim();
            if (ln.startsWith("KSUD=")) ksud = ln.substring(5);
            else if (ln.startsWith("KERNEL=")) kernel = ln.substring(7);
            else if (ln.startsWith("SELINUX=")) sSel = ln.substring(8);
            else if (ln.startsWith("@@MOD ")) { cur = new HashMap<>(); cur.put("dir", ln.substring(6)); mods.add(cur); }
            else if (cur != null && ln.contains("=")) {
                int i = ln.indexOf('=');
                cur.put(ln.substring(0, i).trim(), ln.substring(i + 1).trim());
            }
        }

        // --- KernelSU-Next
        boolean ksuOk = ksud.toLowerCase(Locale.ROOT).contains("ksud");
        String meta = "";
        for (Map<String, String> m : mods) {
            String n = m.getOrDefault("name", "");
            if (n.toLowerCase(Locale.ROOT).contains("metamodule") || n.toLowerCase(Locale.ROOT).contains("overlayfs")) {
                meta = "  \u00B7  metamodule: " + n + " " + m.getOrDefault("version", "");
            }
        }
        sKsu = "KernelSU-Next  \u00B7  " + (ksudHasText(ksud) ? ksud : "ksud n/a")
                + "  \u00B7  kernel " + kernel + "  \u00B7  Superuser: granted" + meta;
        lKsu = ksuOk ? 1 : 2;

        // --- Zygisk Next
        Map<String, String> z = null, v = null;
        for (Map<String, String> m : mods) {
            String id = m.getOrDefault("id", m.getOrDefault("dir", "")).toLowerCase(Locale.ROOT);
            String n = m.getOrDefault("name", "").toLowerCase(Locale.ROOT);
            String a = m.getOrDefault("author", "").toLowerCase(Locale.ROOT);
            if (z == null && (id.equals("zygisksu") || n.contains("zygisk next") || n.contains("zygisknext"))) z = m;
            if (v == null && (n.startsWith("vector") || id.contains("vector") || id.contains("lsposed") || a.contains("jingmatrix"))) v = m;
        }
        if (z == null) { sZyg = "Zygisk Next  \u00B7  module not found in /data/adb/modules"; lZyg = 3; }
        else {
            boolean off = z.containsKey("x_disabled") || z.containsKey("x_remove");
            sZyg = "Zygisk Next  \u00B7  " + z.getOrDefault("version", "?") + "  \u00B7  " + (off ? "DISABLED / pending removal" : "enabled");
            lZyg = off ? 3 : 1;
        }
        if (v == null) { sVec = "Vector  \u00B7  module not found in /data/adb/modules"; lVec = 3; }
        else {
            boolean off = v.containsKey("x_disabled") || v.containsKey("x_remove");
            sVec = "Vector  \u00B7  " + v.getOrDefault("version", "?") + "  \u00B7  " + (off ? "DISABLED / pending removal" : "enabled")
                    + "  \u00B7  libxposed API 102 module";
            lVec = off ? 3 : 1;
        }
    }

    static boolean ksudHasText(String s) { return !s.isEmpty() && !s.contains("inaccessible") && !s.contains("No such"); }

    /** Best-effort parse of KernelSU's persistent app-profile list. */
    void loadProfiles() {
        Res r = su("cat " + ALLOWLIST + " 2>/dev/null", 20);
        profiles = parseAllowlist(r.raw);
    }

    static boolean validKey(String k) { return !k.isEmpty() && k.matches("[A-Za-z0-9_.:\\-]+"); }

    static String cstr(byte[] b, int off, int max) {
        int end = off;
        while (end < b.length && end < off + max && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    /**
     * File layout (KernelSU kernel/allowlist.c): u32 magic, u32 version, then N x struct app_profile.
     * struct size differs slightly between builds, so the stride is detected by validating the
     * package-name field of every entry.  allow_su sits at +264, umount_modules at +337.
     */
    static Map<String, Prof> parseAllowlist(byte[] b) {
        Map<String, Prof> m = new HashMap<>();
        if (b == null || b.length < 8 + 300) return m;
        int[] strides = {584, 592, 600, 576, 608, 568, 560, 616, 624, 640};
        for (int stride : strides) {
            if ((b.length - 8) % stride != 0) continue;
            int n = (b.length - 8) / stride;
            boolean ok = n > 0;
            for (int i = 0; i < n && ok; i++) ok = validKey(cstr(b, 8 + i * stride + 4, 256));
            if (!ok) continue;
            for (int i = 0; i < n; i++) {
                int base = 8 + i * stride;
                Prof p = new Prof();
                p.allowSu = b[base + 264] != 0;
                p.umount = b[base + 337] != 0;
                m.put(cstr(b, base + 4, 256), p);
            }
            return m;
        }
        return m;   // unknown layout -> badges just stay hidden
    }

    /** Reads which apps are ticked for our module in Vector's config DB (read-only copy). */
    void loadVectorScope() {
        File dir = new File(getCacheDir(), "vcfg");
        dir.mkdirs();
        int uid = android.os.Process.myUid();
        String d = q(dir.getAbsolutePath());
        Res r = su(
                "DB=$(ls /data/adb/lspd/config/modules_config.db /data/adb/vector/config/modules_config.db 2>/dev/null | head -n1)\n"
                + "[ -z \"$DB\" ] && DB=$(find /data/adb -maxdepth 4 -name modules_config.db 2>/dev/null | head -n1)\n"
                + "[ -z \"$DB\" ] && { echo NODB; exit 0; }\n"
                + "rm -f " + d + "/vcfg.db*\n"
                + "cp \"$DB\" " + d + "/vcfg.db\n"
                + "cp \"$DB-wal\" " + d + "/vcfg.db-wal 2>/dev/null\n"
                + "cp \"$DB-shm\" " + d + "/vcfg.db-shm 2>/dev/null\n"
                + "chown " + uid + ":" + uid + " " + d + "/vcfg.db*\n"
                + "chmod 660 " + d + "/vcfg.db*\n"
                + "restorecon " + d + "/vcfg.db* 2>/dev/null\n"
                + "echo OK", 30);
        if (!r.out.contains("OK")) { vectorScope = null; return; }
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(new File(dir, "vcfg.db").getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            c = db.rawQuery("SELECT m.enabled FROM modules m WHERE m.module_pkg_name = ?", new String[]{SELF_PKG});
            boolean found = c.moveToFirst();
            boolean enabled = found && c.getInt(0) != 0;
            c.close();
            Set<String> s = new HashSet<>();
            if (found) {
                c = db.rawQuery("SELECT s.app_pkg_name FROM scope s JOIN modules m ON s.mid = m.mid WHERE m.module_pkg_name = ?",
                        new String[]{SELF_PKG});
                while (c.moveToNext()) s.add(c.getString(0));
            }
            vectorScope = s;
            String base = sVec;
            if (!found) { sVec = base + "  \u00B7  Turnip Switcher NOT activated (Vector \u203A Modules)"; lVec = 2; }
            else if (!enabled) { sVec = base + "  \u00B7  Turnip Switcher module disabled"; lVec = 2; }
            else sVec = base + "  \u00B7  module enabled, " + s.size() + " app(s) in scope";
        } catch (Throwable t) {
            vectorScope = null;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) { }
            if (db != null) try { db.close(); } catch (Throwable ignored) { }
        }
    }

    /** pid + whether KernelSU module mounts are visible inside each selected app's mount namespace. */
    void refreshRunning() {
        Map<String, Run> m = new HashMap<>();
        if (selected.isEmpty()) { running = m; return; }
        StringBuilder s = new StringBuilder();
        s.append("echo INIT=$(grep -c -E ").append(MOD_GREP).append(" /proc/1/mountinfo)\n");
        for (String p : selected) {
            s.append("P=$(pidof ").append(p).append(" | cut -d' ' -f1)\n");
            s.append("if [ -n \"$P\" ]; then echo \"RUN ").append(p)
                    .append(" $P $(grep -c -E ").append(MOD_GREP).append(" /proc/$P/mountinfo)\"; fi\n");
        }
        s.append("true");
        Res r = su(s.toString(), 40);
        int init = 0;
        for (String ln : r.out.split("\n")) {
            ln = ln.trim();
            if (ln.startsWith("INIT=")) init = parseInt(ln.substring(5));
            else if (ln.startsWith("RUN ")) {
                String[] f = ln.split(" ");
                if (f.length >= 4) {
                    Run ru = new Run();
                    ru.pid = parseInt(f[2]);
                    ru.mods = parseInt(f[3]);
                    m.put(f[1], ru);
                }
            }
        }
        for (Run ru : m.values()) ru.isolated = init > 0 && ru.mods == 0;
        running = m;
    }

    static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return -1; }
    }

    void loadHookSummary() {
        Res r = su("logcat -d -v time -s TurnipHook:V 2>/dev/null | tail -n 120", 25);
        String last = null;
        int armed = 0;
        for (String ln : r.out.split("\n")) {
            if (ln.contains("armed:")) { last = ln; armed++; }
        }
        if (last != null) {
            sHook = "Hook activity  \u00B7  " + armed + " arm event(s) in logcat, last: " + shorten(last, 110);
            lHook = 1;
        } else if (r.out.contains("module loaded")) {
            sHook = "Hook activity  \u00B7  module loaded in a scoped app, nothing armed yet (see Hook log)";
            lHook = 2;
        } else {
            sHook = "Hook activity  \u00B7  none yet \u2014 tick apps in Vector scope, then launch one";
            lHook = 0;
        }
    }

    static String shorten(String s, int n) { s = s.trim(); return s.length() <= n ? s : s.substring(0, n - 1) + "\u2026"; }

    void showHookLog() {
        bg.execute(() -> {
            Res r = su("logcat -d -v time -s TurnipHook:V 2>/dev/null | tail -n 150", 25);
            showText("TurnipHook log", r.out.trim().isEmpty() ? "(no TurnipHook lines in logcat yet)" : r.out);
        });
    }

    // ================================================================== config + driver management
    void applyConfigAsync(final boolean toastResult) {
        bg.execute(() -> {
            String err = writeConfig();
            if (toastResult) toast(err == null ? "Config updated (" + selected.size() + " app(s))" : "Saved locally. " + err);
        });
    }

    /** Writes /data/local/tmp/turnip/config.txt (read by TurnipModule inside the target apps). */
    String writeConfig() {
        if (!rootGranted) return "Root not granted yet.";
        String lib = prefs.getString("lib", null);
        if (lib == null) return "No driver installed yet.";
        boolean compat = prefs.getBoolean("compat", true) || prefs.getBoolean("ignoreCompat", false);
        StringBuilder sb = new StringBuilder();
        sb.append("version=1\nlib=").append(lib).append("\ncompat=").append(compat ? 1 : 0).append('\n');
        for (String p : selected) sb.append("pkg=").append(p).append('\n');
        try {
            File f = new File(getCacheDir(), "config.txt");
            try (OutputStream os = new FileOutputStream(f)) { os.write(sb.toString().getBytes(StandardCharsets.UTF_8)); }
            Res r = su("mkdir -p " + DIR + "\ncp -f " + q(f.getAbsolutePath()) + " " + CFG
                    + "\nchmod 755 " + DIR + "\nchmod 644 " + CFG + "\n" + relabel(), 25);
            return r.code == 0 ? null : "Could not write config: " + r.err;
        } catch (IOException e) {
            return String.valueOf(e);
        }
    }

    void pickDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_PICK); }
        catch (ActivityNotFoundException e) { toast("No file picker available"); }
    }

    static String displayName(android.content.ContentResolver cr, Uri u) {
        try (Cursor c = cr.query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return c.getString(i);
            }
        } catch (Throwable ignored) { }
        return "driver";
    }

    void installDriver(final Uri uri) {
        toast("Installing driver\u2026");
        bg.execute(() -> {
            try {
                if (!rootGranted) checkRoot();
                if (!rootGranted) throw new IOException("Root is required to write " + DIR);

                File work = new File(getCacheDir(), "drv");
                deleteRec(work);
                work.mkdirs();
                File raw = new File(work, "picked.bin");
                try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(raw)) {
                    if (in == null) throw new IOException("Cannot open the picked file");
                    copy(in, out);
                }
                byte[] head = new byte[4];
                try (InputStream in = new FileInputStream(raw)) { if (in.read(head) < 4) throw new IOException("File too small"); }

                File so, metaFile = null;
                JSONObject meta = null;
                if (head[0] == 'P' && head[1] == 'K') {
                    File x = new File(work, "x");
                    x.mkdirs();
                    unzipFlat(raw, x);
                    metaFile = new File(x, "meta.json");
                    String libName = null;
                    if (metaFile.isFile()) {
                        meta = new JSONObject(new String(readAll(new FileInputStream(metaFile)), StandardCharsets.UTF_8));
                        libName = meta.optString("libraryName", null);
                    } else metaFile = null;
                    so = null;
                    if (libName != null && new File(x, libName).isFile()) so = new File(x, libName);
                    else {
                        File[] fs = x.listFiles((dd, n) -> n.endsWith(".so"));
                        if (fs != null && fs.length > 0) so = fs[0];
                    }
                    if (so == null) throw new IOException("No .so found inside the zip");
                } else if (head[0] == 0x7f && head[1] == 'E') {
                    so = raw;
                } else {
                    throw new IOException("Unsupported file: need an AdrenoTools .zip or an arm64 .so");
                }

                // ---- compatibility check against what the updatable-driver namespace can see
                List<String> needed = elfNeeded(so);           // throws if not arm64 ELF
                Set<String> allowed = loadAllowedLibs();
                List<String> bad = new ArrayList<>();
                if (!allowed.isEmpty()) for (String n : needed) if (!allowed.contains(n)) bad.add(n);
                boolean compat = bad.isEmpty();
                String note = compat
                        ? (allowed.isEmpty() ? "Could not read the namespace library lists; compatibility unverified." : "")
                        : "driver links against " + bad + " which the driver namespace cannot see";

                // ---- install (root, runtime only)
                String vk = getprop("ro.hardware.vulkan");
                if (vk.isEmpty()) vk = "adreno";
                String target = "vulkan." + vk + ".so";
                StringBuilder sc = new StringBuilder();
                sc.append("set -e\nmkdir -p ").append(DIR).append('\n');
                sc.append("rm -f ").append(DIR).append("/*.so ").append(DIR).append("/meta.json\n");
                sc.append("cp -f ").append(q(so.getAbsolutePath())).append(' ').append(DIR).append('/').append(target).append('\n');
                if (metaFile != null) sc.append("cp -f ").append(q(metaFile.getAbsolutePath())).append(' ').append(DIR).append("/meta.json\n");
                sc.append("chmod 755 ").append(DIR).append("\nchmod 644 ").append(DIR).append("/*\n");
                sc.append(relabel()).append("\nls -lZ ").append(DIR).append('\n');
                Res r = su(sc.toString(), 90);
                if (r.code != 0) throw new IOException("Root install failed:\n" + r.err + r.out);

                String name = meta != null ? meta.optString("name", so.getName()) : so.getName();
                String ver = meta != null ? meta.optString("driverVersion", "") : "";
                String desc = meta != null ? meta.optString("description", "") : "";
                prefs.edit().putString("lib", target)
                        .putString("drvName", name)
                        .putString("drvInfo", (ver.isEmpty() ? "" : "v" + ver + "  \u00B7  ") + (so.length() / 1024) + " KiB")
                        .putBoolean("compat", compat)
                        .putString("compatNote", note).apply();

                String err = writeConfig();
                final String report = "Installed " + name + (ver.isEmpty() ? "" : " " + ver) + "\n"
                        + (desc.isEmpty() ? "" : desc + "\n") + "\nFile: " + DIR + "/" + target
                        + "\nNEEDED: " + needed + "\nCompat: " + (compat ? "OK" : "NOT OK \u2014 " + note)
                        + "\nConfig: " + (err == null ? "written (" + selected.size() + " app(s))" : err)
                        + "\n\n" + r.out;
                ui.post(this::renderDriver);
                showText("Driver installed", report);
            } catch (Throwable t) {
                showText("Driver install failed", String.valueOf(t));
            }
        });
    }

    void confirmRemove() {
        if (prefs.getString("lib", null) == null) { toast("Nothing to remove"); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle("Remove custom driver?")
                .setMessage("Deletes " + DIR + ". Apps go back to the stock driver on their next launch. Your app selection is kept.")
                .setPositiveButton("Remove", (d, w) -> bg.execute(() -> {
                    if (!rootGranted) checkRoot();
                    Res r = su("rm -rf " + DIR, 20);
                    prefs.edit().remove("lib").remove("drvName").remove("drvInfo").remove("compat").remove("compatNote").apply();
                    ui.post(this::renderDriver);
                    toast(r.code == 0 ? "Driver removed" : "Failed: " + r.err);
                }))
                .setNegativeButton("Cancel", null).show();
    }

    boolean requireDriver() {
        if (prefs.getString("lib", null) == null) { toast("Install a driver first"); return false; }
        if (!rootGranted) { toast("Root not granted"); return false; }
        return true;
    }

    // ---- driver file helpers
    Set<String> loadAllowedLibs() {
        Res r = su("cat /apex/com.android.vndk.v*/etc/llndk.libraries.*.txt /apex/com.android.vndk.v*/etc/vndksp.libraries.*.txt "
                + "/system/etc/llndk.libraries.txt /system/etc/vndksp.libraries.txt 2>/dev/null", 20);
        Set<String> s = new HashSet<>();
        for (String ln : r.out.split("\n")) {
            ln = ln.trim();
            if (ln.isEmpty() || ln.startsWith("#")) continue;
            s.add(ln);
        }
        if (!s.isEmpty()) { s.add("libc.so"); s.add("libm.so"); s.add("libdl.so"); }
        return s;
    }

    static List<String> elfNeeded(File f) throws IOException {
        byte[] b = readAll(new FileInputStream(f));
        if (b.length < 64 || b[0] != 0x7f || b[1] != 'E' || b[2] != 'L' || b[3] != 'F') throw new IOException("Not an ELF file");
        if (b[4] != 2) throw new IOException("Not a 64-bit ELF (an arm64 driver is required)");
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        int machine = bb.getShort(18) & 0xffff;
        if (machine != 183) throw new IOException("Not an aarch64 ELF (e_machine=" + machine + ")");
        long phoff = bb.getLong(32);
        int phentsize = bb.getShort(54) & 0xffff;
        int phnum = bb.getShort(56) & 0xffff;
        long dynOff = -1, dynSize = 0;
        List<long[]> loads = new ArrayList<>();
        for (int i = 0; i < phnum; i++) {
            int o = (int) (phoff + (long) i * phentsize);
            int type = bb.getInt(o);
            long off = bb.getLong(o + 8), vaddr = bb.getLong(o + 16), filesz = bb.getLong(o + 32);
            if (type == 1) loads.add(new long[]{off, vaddr, filesz});
            else if (type == 2) { dynOff = off; dynSize = filesz; }
        }
        List<String> names = new ArrayList<>();
        if (dynOff < 0) return names;
        long strtab = 0;
        List<Long> needed = new ArrayList<>();
        for (long p = dynOff; p + 16 <= dynOff + dynSize; p += 16) {
            long tag = bb.getLong((int) p), val = bb.getLong((int) p + 8);
            if (tag == 0) break;
            if (tag == 1) needed.add(val);
            else if (tag == 5) strtab = val;
        }
        long strOff = -1;
        for (long[] l : loads) if (strtab >= l[1] && strtab < l[1] + l[2]) { strOff = l[0] + (strtab - l[1]); break; }
        if (strOff < 0) return names;
        for (long n : needed) names.add(cstr(b, (int) (strOff + n), 256));
        return names;
    }

    static void unzipFlat(File zip, File outDir) throws IOException {
        long total = 0;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String n = new File(e.getName()).getName();     // flatten: also defeats zip-slip
                if (n.isEmpty() || n.startsWith(".")) continue;
                try (OutputStream os = new FileOutputStream(new File(outDir, n))) { total += copy(zis, os); }
                if (total > 400L * 1024 * 1024) throw new IOException("Zip is unreasonably large");
            }
        }
    }

    static long copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
        return total;
    }

    static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.max(32, i.available()));
            copy(i, bo);
            return bo.toByteArray();
        }
    }

    static void deleteRec(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }

    // ================================================================== per-app actions
    void showActions(final Row r) {
        String[] items = {
                "Check driver in /proc/<pid>/maps",
                "Launch with root mount \u2014 Mode B (this app only)",
                "Force stop",
                "App info"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle(r.label)
                .setItems(items, (d, w) -> {
                    if (w == 0) checkMaps(r);
                    else if (w == 1) launchModeB(r);
                    else if (w == 2) forceStop(r);
                    else {
                        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + r.pkg));
                        try { startActivity(i); } catch (Throwable t) { toast("Cannot open app info"); }
                    }
                }).show();
    }

    void forceStop(final Row r) {
        if (!rootGranted) { toast("Root not granted"); return; }
        bg.execute(() -> { su("am force-stop " + r.pkg, 15); toast("Force-stopped " + r.label); });
    }

    Probe probe(String pkg) {
        String lib = prefs.getString("lib", "vulkan.adreno.so");
        String sc = "PID=$(pidof " + pkg + " | cut -d' ' -f1)\n"
                + "echo PID=$PID\n"
                + "echo CINO=$(stat -c %i " + DIR + "/" + lib + " 2>/dev/null)\n"
                + "echo INIT=$(grep -c -E " + MOD_GREP + " /proc/1/mountinfo)\n"
                + "if [ -n \"$PID\" ]; then\n"
                + "  echo MODS=$(grep -c -E " + MOD_GREP + " /proc/$PID/mountinfo)\n"
                + "  grep -iE 'vulkan|turnip|freedreno|adreno|kgsl' /proc/$PID/maps | awk '{print \"M \" $5 \" \" $6}' | sort -u\n"
                + "fi\n"
                + "true";
        Res r = su(sc, 30);
        Probe p = new Probe();
        for (String ln : r.out.split("\n")) {
            ln = ln.trim();
            if (ln.startsWith("PID=")) p.pid = Math.max(0, parseInt(ln.substring(4)));
            else if (ln.startsWith("CINO=")) p.customIno = ln.substring(5).trim();
            else if (ln.startsWith("INIT=")) p.init = parseInt(ln.substring(5));
            else if (ln.startsWith("MODS=")) p.mods = parseInt(ln.substring(5));
            else if (ln.startsWith("M ")) {
                String[] f = ln.split(" ", 3);
                if (f.length == 3) {
                    String ino = f[1], path = f[2];
                    p.lines.add(ino + "  " + path);
                    boolean isCustom = path.startsWith(DIR)
                            || (!p.customIno.isEmpty() && !ino.equals("0") && ino.equals(p.customIno));
                    if (isCustom) p.custom = true;
                    else if (path.contains("/hw/vulkan.")) p.stock = true;
                }
            }
        }
        return p;
    }

    static String verdict(Probe p) {
        if (p.pid <= 0) return "Not running \u2014 launch the app, open something that uses Vulkan, then check again.";
        if (p.custom) return "\u2714 CUSTOM Turnip driver is mapped in this process.";
        if (p.stock) return "\u2718 STOCK Qualcomm driver is loaded; the custom .so is NOT mapped.";
        return "No Vulkan driver mapped yet \u2014 the app has not initialised Vulkan. Open a Vulkan screen and re-check.";
    }

    void checkMaps(final Row r) {
        if (!rootGranted) { toast("Root not granted"); return; }
        bg.execute(() -> {
            Probe p = probe(r.pkg);
            StringBuilder sb = new StringBuilder();
            sb.append(verdict(p)).append("\n\n");
            sb.append("package : ").append(r.pkg).append('\n');
            sb.append("pid     : ").append(p.pid > 0 ? String.valueOf(p.pid) : "-").append('\n');
            sb.append("custom inode: ").append(p.customIno.isEmpty() ? "(driver not installed)" : p.customIno).append('\n');
            if (p.pid > 0) {
                sb.append("module mounts visible: ").append(p.mods).append(" (init: ").append(p.init).append(")  ->  ")
                        .append(p.init > 0 && p.mods == 0 ? "ISOLATED (KernelSU-Next umount / ns isolation active)" : "namespace open").append('\n');
            }
            sb.append("\nmapped Vulkan/GPU libraries (inode  path):\n");
            if (p.lines.isEmpty()) sb.append("  (none)\n");
            for (String l : p.lines) sb.append("  ").append(l).append('\n');
            showText("Driver check \u00B7 " + r.label, sb.toString());
            refreshRunning();
            ui.post(() -> adapter.notifyDataSetChanged());
        });
    }

    void checkAllSelected() {
        if (!rootGranted) { toast("Root not granted"); return; }
        if (selected.isEmpty()) { toast("No apps selected"); return; }
        bg.execute(() -> {
            StringBuilder sb = new StringBuilder();
            for (String pkg : new ArrayList<>(selected)) {
                Probe p = probe(pkg);
                String tag = p.pid <= 0 ? "not running" : p.custom ? "CUSTOM  \u2714" : p.stock ? "STOCK   \u2718" : "no Vulkan yet";
                sb.append(String.format(Locale.ROOT, "%-14s %s%s\n", tag, pkg,
                        p.pid > 0 ? "  (pid " + p.pid + (p.init > 0 && p.mods == 0 ? ", isolated" : "") + ")" : ""));
            }
            showText("Selected apps \u00B7 driver check", sb.toString());
            refreshRunning();
            ui.post(() -> adapter.notifyDataSetChanged());
        });
    }

    /**
     * Mode B (fallback): relaunch the app, freeze it the instant its process exists, bind-mount the custom
     * driver over the vendor lib INSIDE THAT PROCESS'S mount namespace only, then resume it.
     * Nothing global is touched; the mount disappears with the process.
     */
    void launchModeB(final Row r) {
        if (!requireDriver()) return;
        toast("Mode B: relaunching " + r.label + "\u2026");
        bg.execute(() -> {
            String lib = prefs.getString("lib", "vulkan.adreno.so");
            Intent li = getPackageManager().getLaunchIntentForPackage(r.pkg);
            String start = (li != null && li.getComponent() != null)
                    ? "am start -n " + li.getComponent().flattenToShortString() + " >/dev/null 2>&1"
                    : "monkey -p " + r.pkg + " -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1";
            String sc =
                    "SRC=" + DIR + "/" + lib + "\n"
                    + "DST=/vendor/lib64/hw/" + lib + "\n"
                    + "[ -e \"$DST\" ] || DST=$(ls /vendor/lib64/hw/vulkan.*.so 2>/dev/null | head -n1)\n"
                    + "[ -z \"$DST\" ] && { echo ERR=no vendor vulkan lib found; exit 3; }\n"
                    + "[ -f \"$SRC\" ] || { echo ERR=custom driver missing; exit 3; }\n"
                    + "am force-stop " + r.pkg + "\n"
                    + "sleep 0.4\n"
                    + start + "\n"
                    + "PID=\"\"; i=0\n"
                    + "while [ $i -lt 400 ]; do PID=$(pidof " + r.pkg + " | cut -d' ' -f1); [ -n \"$PID\" ] && break; i=$((i+1)); sleep 0.02; done\n"
                    + "[ -z \"$PID\" ] && { echo ERR=process did not start; exit 4; }\n"
                    + "kill -STOP $PID\n"
                    + "NS=nsenter; command -v nsenter >/dev/null 2>&1 || NS=\"/data/adb/ksu/bin/busybox nsenter\"\n"
                    + "$NS -t $PID -m -- mount -o bind \"$SRC\" \"$DST\"\n"
                    + "RC=$?\n"
                    + "kill -CONT $PID\n"
                    + "echo PID=$PID\necho DST=$DST\necho RC=$RC\n"
                    + "echo VISIBLE=$(grep -c -E " + MOD_GREP + " /proc/$PID/mountinfo)\n"
                    + "echo INIT=$(grep -c -E " + MOD_GREP + " /proc/1/mountinfo)\n";
            Res res = su(sc, 60);
            String pid = "", dst = "", rc = "", vis = "", init = "", err = "";
            for (String ln : res.out.split("\n")) {
                ln = ln.trim();
                if (ln.startsWith("PID=")) pid = ln.substring(4);
                else if (ln.startsWith("DST=")) dst = ln.substring(4);
                else if (ln.startsWith("RC=")) rc = ln.substring(3);
                else if (ln.startsWith("VISIBLE=")) vis = ln.substring(8);
                else if (ln.startsWith("INIT=")) init = ln.substring(5);
                else if (ln.startsWith("ERR=")) err = ln.substring(4);
            }
            StringBuilder sb = new StringBuilder();
            if (!err.isEmpty()) sb.append("FAILED: ").append(err).append('\n').append(res.err);
            else {
                sb.append(rc.equals("0") ? "\u2714 Bind-mounted inside pid " + pid + "'s mount namespace only.\n"
                        : "\u2718 mount failed (rc=" + rc + "). " + res.err + "\n");
                sb.append("custom : ").append(DIR).append('/').append(lib).append('\n');
                sb.append("target : ").append(dst).append('\n');
                int v = parseInt(vis), n = parseInt(init);
                sb.append("module mounts visible in app ns: ").append(vis).append(" (init: ").append(init).append(") -> ")
                        .append(n > 0 && v == 0 ? "app is ISOLATED (KernelSU-Next umount / ns isolation); only this per-process mount is applied"
                                : "namespace open").append('\n');
                sb.append("\nOpen a Vulkan screen in the app, then use 'Check driver in /proc/<pid>/maps'.\n");
                sb.append("(Mode B only works if the app has not touched Vulkan before the mount; relaunch via this button each time.)");
            }
            showText("Mode B \u00B7 " + r.label, sb.toString());
            refreshRunning();
            ui.post(() -> adapter.notifyDataSetChanged());
        });
    }
}
