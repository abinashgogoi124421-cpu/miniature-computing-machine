package com.custom.livepanel;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage, IXposedHookZygoteInit {

    static final String SELF_PKG = "com.custom.livepanel";
    static final String TAG_BTN = "MEM_BTN";
    static final String[] TYPES = {"Int32", "Int64", "Float", "Double"};
    static final int MAX_SHOW = 100;
    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    static final AtomicBoolean hooked = new AtomicBoolean(false);
    static final AtomicBoolean busy = new AtomicBoolean(false);
    static final ExecutorService worker = Executors.newSingleThreadExecutor();
    static WeakReference<Dialog> curDialog = new WeakReference<Dialog>(null);

    static volatile int resultType = 0;
    static volatile int lastTypeIdx = 0;
    static volatile String lastValue = "";
    static volatile float btnX = -1f;
    static volatile float btnY = -1f;

    @Override
    public void initZygote(IXposedHookZygoteInit.StartupParam startupParam) {
        NativeScanner.apkHint = startupParam.modulePath;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (SELF_PKG.equals(lpparam.packageName)) return;
        if (!hooked.compareAndSet(false, true)) return;
        XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    inject((Activity) param.thisObject);
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
            }
        });
    }

    // ---------- helpers ----------

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable round(Context c, int color, float rDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, rDp));
        return g;
    }

    static LinearLayout.LayoutParams lp(Context c, int w, int h, float wt, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h, wt);
        p.setMargins(dp(c, l), dp(c, t), dp(c, r), dp(c, b));
        return p;
    }

    static LinearLayout vbox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout hbox(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static TextView mkText(Context c, String s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    static Button mkButton(Context c, String text, int color) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setBackground(round(c, color, 8));
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(c, 10), dp(c, 8), dp(c, 10), dp(c, 8));
        return b;
    }

    static EditText mkEdit(Context c, String hint) {
        EditText e = new EditText(c);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        e.setTextColor(Color.WHITE);
        e.setHint(hint);
        e.setHintTextColor(0xFF888888);
        e.setBackground(round(c, 0xFF2B2B33, 8));
        e.setPadding(dp(c, 10), dp(c, 10), dp(c, 10), dp(c, 10));
        return e;
    }

    static String describe(int r, long ms) {
        if (r >= 0) {
            return r + " results (" + ms + " ms)" + (r >= 2000000 ? " - capped, refine more" : "");
        }
        switch (r) {
            case -1:
                return "Invalid value for this type.";
            case -2:
                return "A scan is already running.";
            case -3:
                return "Nothing to refine (or type changed). Run New scan.";
            case -5:
                return "Native lib failed: " + NativeScanner.getLastError();
            default:
                return "Scan failed.";
        }
    }

    // ---------- floating button ----------

    static void inject(final Activity act) {
        if (act.isFinishing()) return;
        Window w = act.getWindow();
        if (w == null) return;
        final ViewGroup decor = (ViewGroup) w.getDecorView();
        if (decor.findViewWithTag(TAG_BTN) != null) return;

        final Context app = act.getApplicationContext();
        worker.execute(new Runnable() {
            @Override
            public void run() {
                NativeScanner.loadNative(app);
            }
        });

        final TextView btn = new TextView(act);
        btn.setTag(TAG_BTN);
        btn.setText("MEM");
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xCC1E88E5);
        bg.setStroke(dp(act, 2), 0xFFFFFFFF);
        btn.setBackground(bg);
        btn.setElevation(dp(act, 6));

        int size = dp(act, 48);
        decor.addView(btn, new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.START));
        btn.setX(btnX >= 0 ? btnX : dp(act, 12));
        btn.setY(btnY >= 0 ? btnY : dp(act, 120));

        final int slop = ViewConfiguration.get(act).getScaledTouchSlop();
        btn.setOnTouchListener(new View.OnTouchListener() {
            float offX, offY, downX, downY;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        offX = v.getX() - e.getRawX();
                        offY = v.getY() - e.getRawY();
                        downX = e.getRawX();
                        downY = e.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!moved && Math.abs(e.getRawX() - downX) < slop
                                && Math.abs(e.getRawY() - downY) < slop) {
                            return true;
                        }
                        moved = true;
                        float nx = e.getRawX() + offX;
                        float ny = e.getRawY() + offY;
                        nx = Math.max(0f, Math.min(nx, decor.getWidth() - v.getWidth()));
                        ny = Math.max(0f, Math.min(ny, decor.getHeight() - v.getHeight()));
                        v.setX(nx);
                        v.setY(ny);
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            btnX = v.getX();
                            btnY = v.getY();
                        } else {
                            openPanel(act);
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    static void openPanel(Activity act) {
        try {
            Dialog cur = curDialog.get();
            if (cur != null && cur.isShowing()) return;
            new Panel(act).show();
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }

    // ---------- panel ----------

    static final class Panel {
        private final Activity act;
        private final Dialog dialog;
        private final TextView[] tabs = new TextView[3];
        private final View[] pages = new View[3];
        private EditText etValue;
        private EditText etNew;
        private Spinner spType;
        private Button btnNew;
        private Button btnRefine;
        private Button btnClear;
        private TextView tvStatus;
        private TextView tvResHeader;
        private TextView tvSel;
        private TextView tvFrzHeader;
        private LinearLayout resList;
        private LinearLayout frzList;
        private long selAddr = 0L;
        private int selType = 0;

        Panel(Activity a) {
            act = a;
            dialog = new Dialog(a);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            build();
        }

        void show() {
            curDialog = new WeakReference<Dialog>(dialog);
            dialog.show();
            Window win = dialog.getWindow();
            if (win != null) {
                win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                DisplayMetrics dm = act.getResources().getDisplayMetrics();
                win.setLayout((int) (dm.widthPixels * 0.94f), (int) (dm.heightPixels * 0.80f));
                win.setDimAmount(0.25f);
                win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
        }

        private void build() {
            LinearLayout root = vbox(act);
            root.setBackground(round(act, 0xF2191920, 14));
            root.setPadding(dp(act, 8), dp(act, 8), dp(act, 8), dp(act, 8));

            LinearLayout tabRow = hbox(act);
            String[] names = {"Search", "Results", "Freeze"};
            for (int i = 0; i < 3; i++) {
                final int idx = i;
                TextView t = mkText(act, names[i], 14, Color.WHITE);
                t.setGravity(Gravity.CENTER);
                t.setTypeface(Typeface.DEFAULT_BOLD);
                t.setPadding(0, dp(act, 10), 0, dp(act, 10));
                t.setOnClickListener(v -> select(idx));
                tabRow.addView(t, lp(act, 0, WRAP, 1f, 2, 0, 2, 0));
                tabs[i] = t;
            }
            root.addView(tabRow, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 6));

            FrameLayout body = new FrameLayout(act);
            root.addView(body, lp(act, MATCH, 0, 1f, 0, 0, 0, 0));
            pages[0] = buildSearchPage();
            pages[1] = buildResultsPage();
            pages[2] = buildFreezePage();
            for (int i = 0; i < 3; i++) {
                body.addView(pages[i], new FrameLayout.LayoutParams(MATCH, MATCH));
            }

            dialog.setContentView(root);
            dialog.setOnDismissListener(d -> {
                lastValue = etValue.getText().toString();
                lastTypeIdx = spType.getSelectedItemPosition();
            });
            select(0);
        }

        private void select(int idx) {
            for (int i = 0; i < 3; i++) {
                pages[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
                tabs[i].setBackground(round(act, i == idx ? 0xFF1E88E5 : 0xFF2B2B33, 8));
            }
            if (idx == 1) loadResults();
            if (idx == 2) loadFrozen();
        }

        // ----- Search tab -----

        private View buildSearchPage() {
            ScrollView sv = new ScrollView(act);
            LinearLayout col = vbox(act);
            col.setPadding(dp(act, 6), dp(act, 8), dp(act, 6), dp(act, 8));
            sv.addView(col);

            col.addView(mkText(act, "Value to search", 13, 0xFFCCCCCC));
            etValue = mkEdit(act, "e.g. 100 or 12.5");
            etValue.setText(lastValue);
            col.addView(etValue, lp(act, MATCH, WRAP, 0f, 0, 4, 0, 8));

            col.addView(mkText(act, "Type", 13, 0xFFCCCCCC));
            spType = new Spinner(act);
            ArrayAdapter<String> ad = new ArrayAdapter<String>(act,
                    android.R.layout.simple_spinner_item, TYPES) {
                @Override
                public View getView(int pos, View cv, ViewGroup parent) {
                    View v = super.getView(pos, cv, parent);
                    if (v instanceof TextView) ((TextView) v).setTextColor(Color.WHITE);
                    return v;
                }

                @Override
                public View getDropDownView(int pos, View cv, ViewGroup parent) {
                    View v = super.getDropDownView(pos, cv, parent);
                    if (v instanceof TextView) {
                        ((TextView) v).setTextColor(Color.WHITE);
                        ((TextView) v).setPadding(dp(act, 12), dp(act, 12), dp(act, 12), dp(act, 12));
                    }
                    v.setBackgroundColor(0xFF2B2B33);
                    return v;
                }
            };
            ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spType.setAdapter(ad);
            spType.setSelection(lastTypeIdx);
            spType.setBackgroundColor(0xFF2B2B33);
            col.addView(spType, lp(act, MATCH, WRAP, 0f, 0, 4, 0, 10));

            LinearLayout row = hbox(act);
            btnNew = mkButton(act, "New scan", 0xFF1E88E5);
            btnRefine = mkButton(act, "Refine", 0xFF43A047);
            btnClear = mkButton(act, "Clear", 0xFF757575);
            btnNew.setOnClickListener(v -> doScan(false));
            btnRefine.setOnClickListener(v -> doScan(true));
            btnClear.setOnClickListener(v -> clearAll());
            row.addView(btnNew, lp(act, 0, WRAP, 1f, 0, 0, 4, 0));
            row.addView(btnRefine, lp(act, 0, WRAP, 1f, 4, 0, 4, 0));
            row.addView(btnClear, lp(act, 0, WRAP, 1f, 4, 0, 0, 0));
            col.addView(row, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 10));

            tvStatus = mkText(act, "Ready.", 14, 0xFFFFD54F);
            col.addView(tvStatus, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 8));
            col.addView(mkText(act, "New scan finds every address holding the value. Change the value in the app, "
                    + "type the new value, then Refine until few results remain. Then open Results.",
                    12, 0xFF999999));
            return sv;
        }

        private void setBusyUi(boolean b) {
            btnNew.setEnabled(!b);
            btnRefine.setEnabled(!b);
            btnClear.setEnabled(!b);
        }

        private void doScan(final boolean refine) {
            final String raw = etValue.getText().toString().trim().replace(',', '.');
            if (raw.isEmpty()) {
                tvStatus.setText("Type a value first.");
                return;
            }
            final int type = spType.getSelectedItemPosition();
            lastValue = raw;
            lastTypeIdx = type;
            if (!busy.compareAndSet(false, true)) {
                tvStatus.setText("Busy, please wait...");
                return;
            }
            setBusyUi(true);
            tvStatus.setText(refine ? "Refining..." : "Scanning memory...");
            final long t0 = System.currentTimeMillis();
            worker.execute(() -> {
                int r = -4;
                try {
                    if (NativeScanner.loadNative(act.getApplicationContext())) {
                        r = NativeScanner.scanNumber(raw, type, refine);
                    } else {
                        r = -5;
                    }
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
                if (r >= 0) resultType = type;
                final int res = r;
                final long ms = System.currentTimeMillis() - t0;
                busy.set(false);
                act.runOnUiThread(() -> {
                    setBusyUi(false);
                    tvStatus.setText(describe(res, ms));
                });
            });
        }

        private void clearAll() {
            worker.execute(() -> {
                try {
                    if (NativeScanner.isLoaded()) NativeScanner.clearResults();
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
                act.runOnUiThread(() -> tvStatus.setText("Results cleared."));
            });
        }

        // ----- Results tab -----

        private View buildResultsPage() {
            LinearLayout col = vbox(act);
            col.setPadding(dp(act, 6), dp(act, 6), dp(act, 6), dp(act, 6));

            LinearLayout head = hbox(act);
            tvResHeader = mkText(act, "No results yet", 13, 0xFFCCCCCC);
            Button reload = mkButton(act, "Reload", 0xFF2B2B33);
            reload.setOnClickListener(v -> loadResults());
            head.addView(tvResHeader, lp(act, 0, WRAP, 1f, 0, 0, 4, 0));
            head.addView(reload, lp(act, WRAP, WRAP, 0f, 0, 0, 0, 0));
            col.addView(head, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 6));

            ScrollView sv = new ScrollView(act);
            resList = vbox(act);
            sv.addView(resList);
            col.addView(sv, lp(act, MATCH, 0, 1f, 0, 0, 0, 6));

            tvSel = mkText(act, "Tap a result to select it", 13, 0xFFFFD54F);
            col.addView(tvSel, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 4));
            etNew = mkEdit(act, "new value");
            col.addView(etNew, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 6));

            LinearLayout row = hbox(act);
            Button set = mkButton(act, "Set", 0xFF1E88E5);
            Button frz = mkButton(act, "Set + Freeze", 0xFFE53935);
            set.setOnClickListener(v -> applyEdit(false));
            frz.setOnClickListener(v -> applyEdit(true));
            row.addView(set, lp(act, 0, WRAP, 1f, 0, 0, 4, 0));
            row.addView(frz, lp(act, 0, WRAP, 1f, 4, 0, 0, 0));
            col.addView(row, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 0));
            return col;
        }

        private void loadResults() {
            tvResHeader.setText("Loading...");
            final int type = resultType;
            worker.execute(() -> {
                long[] a = new long[0];
                String[] v = new String[0];
                int c = 0;
                String err = null;
                try {
                    if (NativeScanner.loadNative(act.getApplicationContext())) {
                        c = NativeScanner.getResultCount();
                        long[] got = NativeScanner.getResults(MAX_SHOW);
                        a = got == null ? new long[0] : got;
                        v = new String[a.length];
                        for (int i = 0; i < a.length; i++) {
                            v[i] = NativeScanner.readValue(a[i], type);
                        }
                    } else {
                        err = "Native lib failed: " + NativeScanner.getLastError();
                    }
                } catch (Throwable t) {
                    XposedBridge.log(t);
                    err = "Error: " + t;
                }
                final long[] fa = a;
                final String[] fv = v;
                final int fc = c;
                final String ferr = err;
                act.runOnUiThread(() -> {
                    if (ferr != null) {
                        tvResHeader.setText(ferr);
                    } else {
                        populateResults(fc, fa, fv, type);
                    }
                });
            });
        }

        private void populateResults(int count, long[] addrs, String[] vals, int type) {
            resList.removeAllViews();
            tvResHeader.setText(count + " results [" + TYPES[type] + "]"
                    + (count > addrs.length ? " - first " + addrs.length : ""));
            for (int i = 0; i < addrs.length; i++) {
                final long a = addrs[i];
                final String val = vals[i];
                final int ty = type;
                final String hex = "0x" + Long.toHexString(a).toUpperCase(Locale.US);
                Button b = mkButton(act, hex + " = " + val, 0xFF2B2B33);
                b.setTypeface(Typeface.MONOSPACE);
                b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                b.setOnClickListener(v -> {
                    selAddr = a;
                    selType = ty;
                    tvSel.setText("Selected " + hex + " [" + TYPES[ty] + "]");
                    etNew.setText("??".equals(val) ? "" : val);
                });
                resList.addView(b, lp(act, MATCH, WRAP, 0f, 0, 2, 0, 2));
            }
        }

        private void applyEdit(final boolean freeze) {
            if (selAddr == 0L) {
                Toast.makeText(act, "Tap a result first", Toast.LENGTH_SHORT).show();
                return;
            }
            final String v = etNew.getText().toString().trim().replace(',', '.');
            if (v.isEmpty()) {
                Toast.makeText(act, "Enter a new value", Toast.LENGTH_SHORT).show();
                return;
            }
            final long a = selAddr;
            final int ty = selType;
            worker.execute(() -> {
                boolean ok = false;
                try {
                    ok = NativeScanner.loadNative(act.getApplicationContext())
                            && NativeScanner.writeAndFreeze(a, v, ty, freeze);
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
                final boolean fok = ok;
                act.runOnUiThread(() -> {
                    Toast.makeText(act, fok ? (freeze ? "Written + frozen" : "Written")
                            : "Failed: bad value or unwritable address", Toast.LENGTH_SHORT).show();
                    if (fok) loadResults();
                });
            });
        }

        // ----- Freeze tab -----

        private View buildFreezePage() {
            LinearLayout col = vbox(act);
            col.setPadding(dp(act, 6), dp(act, 6), dp(act, 6), dp(act, 6));

            LinearLayout head = hbox(act);
            tvFrzHeader = mkText(act, "0 frozen", 13, 0xFFCCCCCC);
            Button reload = mkButton(act, "Reload", 0xFF2B2B33);
            Button all = mkButton(act, "Unfreeze all", 0xFFE53935);
            reload.setOnClickListener(v -> loadFrozen());
            all.setOnClickListener(v -> worker.execute(() -> {
                try {
                    String[] f = NativeScanner.getFrozen();
                    if (f != null) {
                        for (String it : f) {
                            String[] p = it.split("\\|", 3);
                            try {
                                NativeScanner.unfreeze(Long.parseLong(p[0]));
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    }
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
                act.runOnUiThread(() -> loadFrozen());
            }));
            head.addView(tvFrzHeader, lp(act, 0, WRAP, 1f, 0, 0, 4, 0));
            head.addView(reload, lp(act, WRAP, WRAP, 0f, 0, 0, 4, 0));
            head.addView(all, lp(act, WRAP, WRAP, 0f, 0, 0, 0, 0));
            col.addView(head, lp(act, MATCH, WRAP, 0f, 0, 0, 0, 6));

            ScrollView sv = new ScrollView(act);
            frzList = vbox(act);
            sv.addView(frzList);
            col.addView(sv, lp(act, MATCH, 0, 1f, 0, 0, 0, 0));
            return col;
        }

        private void loadFrozen() {
            worker.execute(() -> {
                String[] f = new String[0];
                try {
                    if (NativeScanner.loadNative(act.getApplicationContext())) {
                        String[] got = NativeScanner.getFrozen();
                        if (got != null) f = got;
                    }
                } catch (Throwable t) {
                    XposedBridge.log(t);
                }
                final String[] ff = f;
                act.runOnUiThread(() -> populateFrozen(ff));
            });
        }

        private void populateFrozen(String[] items) {
            frzList.removeAllViews();
            tvFrzHeader.setText(items.length + " frozen");
            for (String it : items) {
                String[] p = it.split("\\|", 3);
                if (p.length < 3) continue;
                long av = 0L;
                int tv = 0;
                try {
                    av = Long.parseLong(p[0]);
                    tv = Integer.parseInt(p[1]);
                } catch (NumberFormatException e) {
                    continue;
                }
                final long a = av;
                final int ty = Math.max(0, Math.min(3, tv));
                LinearLayout row = hbox(act);
                row.setBackground(round(act, 0xFF2B2B33, 8));
                row.setPadding(dp(act, 8), dp(act, 4), dp(act, 4), dp(act, 4));
                TextView tx = mkText(act, "0x" + Long.toHexString(a).toUpperCase(Locale.US)
                        + " [" + TYPES[ty] + "] = " + p[2], 13, Color.WHITE);
                tx.setTypeface(Typeface.MONOSPACE);
                Button un = mkButton(act, "Unfreeze", 0xFFE53935);
                un.setOnClickListener(v -> worker.execute(() -> {
                    try {
                        NativeScanner.unfreeze(a);
                    } catch (Throwable t) {
                        XposedBridge.log(t);
                    }
                    act.runOnUiThread(() -> loadFrozen());
                }));
                row.addView(tx, lp(act, 0, WRAP, 1f, 0, 0, 4, 0));
                row.addView(un, lp(act, WRAP, WRAP, 0f, 0, 0, 0, 0));
                frzList.addView(row, lp(act, MATCH, WRAP, 0f, 0, 2, 0, 2));
            }
        }
    }
}
